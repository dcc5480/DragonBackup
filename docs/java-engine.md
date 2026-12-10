# The engine

The backup engine (`core/`) is Java, compiled for Java 8, so it runs with the game's own
Java on every supported Minecraft version; the mods embed it, and it is also the
command-line tool. Until 2026-10-10 a second implementation in Python shared its store
format; stores the Python engine wrote are read, restored and verified as any other (see
[Stores from the Python engine](#stores-from-the-python-engine)).

## Command-line use

The command-line tool is described by itself (`help`, `help COMMAND`; the text is
`core/src/main/resources/dragonbackup/cli-help.txt`) and in the
[command-line guide](command-line.md), which also covers `import`. To build and run it
from this repository:

```bash
(cd core && ./gradlew cliJar)            # builds core/build/libs/dragonbackup-cli.jar
core/dragonbackup --store ./store list   # runs it
```

The commands the mods run (`mod-backup` and others) are in [mod-interface.md](mod-interface.md).
`--threads N` sets the worker threads; the default is the core count, up to 8, and the
mods pass their `backupThreads` setting to backups and `restoreThreads` to restores.
`--priority below-normal` or `lowest` lowers the priority of the engine's threads (all of
them are started from the one that runs the command, and take its priority) where Java
thread priorities count, which is Windows; on Linux and macOS, start it under `nice`. The
mods run backups below normal and their background work lowest (mod-interface.md).

## How the mods run it

The CLI jar is embedded in each mod jar as `dragonbackup/dragonbackup-cli.jar`; the mod builds
produce it automatically.

1. On first use, `EmbeddedEngine` extracts the jar to `config/dragonbackup/cli/`. The file
   name includes a checksum, so a mod update extracts the new engine next to the old one.
2. The mod runs it with the game's Java: `java -jar dragonbackup-cli-<crc>.jar <command> ...`.

Running the engine in a separate process keeps its classes and its SQLite native library
out of the game, and a failing backup cannot affect the server.

## Stores from the Python engine

The Python engine (retired 2026-10-10) wrote the same diffs, full versions, hashes and
manifests as this one; the two were compared row by row on every generated series until
then. Its stores differ only in what this engine reads anyway:

- **Region-file hash.** Its manifests record the whole-file hash that skips unchanged
  region files as BLAKE3 (`_file_hash`); this engine records and reads XXH3 (`_file_xxh3`)
  and ignores the other key, so the first backup into such a store re-reads every region.
- **LZ4 chunks.** It used the Python lz4 package, whose bytes differ from lz4-java's for
  some chunks; a chunk is stored as it was read, and this engine rebuilds diffs with
  whichever of lz4-java's compressors wrote the chunk (see
  [validation.md](validation.md#compressed-bytes)).
- **Unknown chunk compression** (types outside 1–4): it recorded such a region as an
  error, which restores as before.

## Speed

Measured on the LOTR series: 7 snapshots of a 5.5 GB modded 1.7.10 world with 1.18
million chunks, on a 12-core Apple M-series Mac with JDK 21, one run at a time (store
format 5, 2026-10-04). Every engine and thread count stores exactly the same data.

| | Python (retired) | Java, 1 thread | 2 | 4 | 8 |
|---|---|---|---|---|---|
| First (full) backup | 23 s | 9–11 s | 10 s | 9 s | 9–10 s |
| 6 incremental backups (total) | 128 s | 51–53 s | 34 s | 33 s | 31–36 s |
| Slowest incremental | 44 s | 14–15 s | 9 s | 8 s | 7–9 s |
| Validation of an incremental (what the mods run) | — | 4–10 s | 3–6 s | 2–4 s | 2–4 s |
| `verify all --deep` | 96 s | 44–47 s | 24 s | 25 s | 17–18 s |
| Restore | 81 s | 58–60 s | 30 s | 22 s | 13 s |

Totals vary by up to 15% between identical runs on this machine (ranges are repeated
runs), so engine versions are compared back to back: against the format 3 engine of
2026-10-01, run alternately on the same day, the 6 incremental backups took the same time
(1 thread: 50.5–51.2 s before, 51.1 s now; 8 threads: 30.1 s before, 30.6 s now), the first
backup half as long, and verification and restores the same.

A second modded 1.7.10 series (the-1710-pack, a server, 7 snapshots of 4.1-9.2 GB), Java
engine with 8 threads:

| | the-1710-pack |
|---|---|
| First backup | 8 s |
| Incremental backups | 9–39 s each (141 s total) |
| Validation (quick / full, newest) | 4–20 s / 30 s |
| `verify all --deep` | 46 s |
| Restore newest | 83 s |
| Store / all snapshots | 7.1 GB / 50.6 GB |

Its restore takes longer per gigabyte than LOTR's because this long-played world has most
of its chunks stored as diffs, and each is rebuilt and recompressed.

### Six years of a modded server

The largest test: every copy of a modded 1.7.10 Forge server kept from April 2019 to
December 2025 (hourly, daily, weekly and monthly copies of the server folder, plus the zip
backups a backup mod made on the server), imported with
`import --skip-unreadable --restore-check` on a Linux machine, Java engine.

| | |
|---|---|
| Sources found | 543: 218 world folders and 325 zips |
| Unreadable (skipped) | 112 zips cut off while they were copied: 4 archives, each in many copies |
| Imported | 431 worlds of 3.1-8.6 GiB, 2,380 GiB in all; 315 identical to the one before |
| World store | 6.9 GiB (1.7 million stored chunk versions) |
| Hourly backups of the 8.5 GiB world (last day) | 13 s each, about 450 KiB added |
| Unchanged copies | 2.7 s each, 2-3 KiB of manifest |
| Total time | 6 h: extracting zips 1.9 h, backups 1.6 h, validation 0.5 h, restore checks 0.6 h, `verify all --deep` 1 h |

Every snapshot was validated against its source and restored in memory to be compared
byte for byte; the final `verify all --deep` passed with no errors.

Where the world store's bytes went (the snapshots' own statistics, 6.5 GiB stored in all):

| | Stored | Share |
|---|---|---|
| Chunks stored the first time they appear (the world grew from 377,000 to 1.16 million chunks) | 5.96 GiB | 92% |
| Diffs of changed chunks (543,000, 410 bytes on average) | 0.21 GiB | 3% |
| Changed chunks stored whole (16,000, 6.6 KiB on average, where a diff was not smaller) | 0.10 GiB | 1.5% |
| Other files (level.dat, data/, mod data) | 0.20 GiB | 3% |
| Snapshot lists (manifests and payloads) | 0.03 GiB | 0.5% |

So the store grew with the world, not with the number of backups: changes to chunks already
stored, across 431 copies, took 5% of it, and almost all the rest is terrain explored for
the first time, which any backup keeps once.

The 88 server folders (environments) went into a 5.4 GiB environment store. Most of that
is not what an environment store is for: 3.3 GiB are two large archives left in the server
folder (an old world zip, kept on purpose for the test, and a modpack download), 1.3 GiB
are the server's log files (`logs/fml-server-*.log`, which grow and rotate and are stored
whole whenever they change) and 0.33 GiB are mod jars kept twice, in `mods/` and in a dated
copy of it. [Store format 8](#store-format-8) stores logs as their added bytes, compresses
text and keeps identical files once.

- **The first backup** no longer decompresses anything (see
  [store format 3](#store-format-3)). It is bound by reading the world and writing
  3.5 GB into the store, so more threads do not help.
- **Incremental backups** are 2.5× faster than the retired Python engine on one thread. Only chunks in
  changed region files whose bytes changed are decompressed and diffed. Beyond about 4
  threads the fixed per-backup work dominates: reading and hashing every region file, and
  the single writer. The mods default to a quarter of the cores for backups, from 1 to 4:
  in singleplayer on a 12-core Mac, 6 threads made the game's longest ticks longer (62-94
  ms with 2; 145-187 ms, on a 6 GB world), while on a server there (a 5.6 GB world
  compressed whole: 21.8 s with 2, 18.9 s with 3, 16.3 s with 6) and on a 16-core Windows
  machine in play (6 threads: about half the time) ticks stayed as they were; restores,
  during which nobody plays, get half the cores, at most 8.
- **Restores** spend most of their time recompressing chunks rebuilt from diffs. That
  uses zlib level 6, as Minecraft does, so restored chunks get their original bytes back.
- **Deep verification** hashes full chunk versions as stored and rebuilds only diffs.

The work is split by region file. Each worker reads the store through its own SQLite
connection, and a single writer thread records results in a fixed order. Snapshots
therefore come out identical whatever the thread count.

### Five months of hourly backups of a modded world

A modded 1.7.10 singleplayer world, played on Windows and backed up every hour of play from
May to September 2026 by test versions from before the rename (which wrote every snapshot's
list of chunks whole), 279 snapshots in all. The world grew from 2.30 to 3.94 million chunks.

| | Stored | Share |
|---|---|---|
| Chunks stored the first time they appear | 15.14 GiB | 83% |
| Diffs of changed chunks (6.0 million, 267 bytes on average) | 1.49 GiB | 8% |
| Changed chunks stored whole (125,000, 4.6 KiB on average) | 0.55 GiB | 3% |
| Other files | 0.01 GiB | 0.1% |
| Snapshot lists (each written whole) | 1.07 GiB | 6% |

The store file itself is 20.6 GiB for those 17.2 GiB of chunks and files: the rest is the
database's records of each of the 10 million stored versions. Changes to chunks already
stored took 11% across 279 hourly backups, and new terrain again most of the rest. With
today's payload deltas the snapshot lists would take 230 MiB instead of 1.07 GiB (measured
by writing those 279 lists as today's engine does).

### Diff threshold

A changed chunk or file is stored as a diff only when the diff is smaller than
`diffThreshold` (0.5 by default) times the whole version. `tools/threshold_sweep.py` backed
up the same snapshots with diffs off and thresholds 0.3 to 1.0 (2026-10-27, macOS; Linux
gave the same sizes):

| Series | Diffs off | 0.3 | 0.5 | 1.0 | Diffs kept at 0.5 |
|---|---|---|---|---|---|
| LOTR (7 snapshots, modded 1.7.10) | 4,429.8 MB | 4,348.1 MB | 4,347.4 MB | 4,346.7 MB | 19,092 of 19,617 |
| Generated 1.21.11 (8 snapshots) | 4.7 MB | 3.1 MB | 3.1 MB | 3.1 MB | 375 of 379 |
| Generated 1.7.10 (8 snapshots) | 4.0 MB | 3.6 MB | 3.6 MB | 3.6 MB | 127 of 127 |

Between 0.3 and 1.0 the stores differ by 0.03% at most and the times only by noise; diffs
against none cost about 10% more backup time and 30% more restore time. Diffs saved just
1.8% on LOTR because its incrementals are mostly new terrain, but they matter for hourly
backups of a world being played: on a tester's 58 hourly 26.3 backups a typical snapshot
added 5.1 MB with diffs against about 20 MB without (whole sizes estimated from each
diff's base). The default stays 0.5, one threshold for chunks and files. The runner
(`tools/long_run.py`) no longer sweeps LOTR, which took 11 minutes a run for no new
information; the two generated sweeps take under a minute and stay.

## Store page size

New stores use 64 KiB SQLite pages instead of SQLite's default
4 KiB. Most stored chunks are a few KiB, and with 4 KiB pages many of them straddle pages
and leave them part-empty.

| Page size | LOTR series store (4.15 GB of stored data) |
|---|---|
| 4 KiB | 5.12 GB |
| 16 KiB | 4.86 GB |
| 64 KiB | 4.36 GB |

Backup speed was the same with every page size, and restores were a little faster with
larger pages.

Stores made mostly of small diffs gain too. The 12 generated series (small worlds, 7
incremental snapshots each, mostly diffs) grew 16% less with 64 KiB pages: 3.08 MB
against 3.67 MB in total, smaller in 11 of 12 series. Chunk rows are appended to the table
in rowid order, so large pages pack them densely. Only the small primary-key index takes
scattered inserts. The cost is about 0.5 MB once per store.

A store's page size is fixed when it is created, so existing stores keep theirs.
Override the page size with `-Ddragonbackup.pageSize=N`.

## Store format 3

Two changes. A format 2 store is upgraded in place the first time
a format 3 engine writes to it: older versions stay readable, and new versions are
written in format 3. An engine refuses to open a store written in a newer format than it
supports.

### Chunks are identified by their compressed bytes

Full chunk versions are stored exactly as the region file holds them, and each records
the hash of those bytes (`blob_hash`). A backup therefore never decompresses a new chunk,
and recognises a chunk whose bytes did not change without decompressing it either. Only
chunks whose bytes changed are decompressed. They count as unchanged if their NBT
matches the previous version (for example after a recompression), and otherwise are
stored as diffs. Diffs keep the hash of the NBT they rebuild (`content_hash`), because
they are decompressed anyway and a restore recompresses them.

On the LOTR world this took a single-threaded first backup from 46 s to 9 s. Previously
85% of the time went to inflating and hashing 68 GB of chunk NBT. On Java 17/21, whose
bundled zlib inflates about 3× more slowly than JDK 26, the saving is about 2 minutes.

### Diff dictionary

Diffs are small (often under 200 bytes of msgpack) and repeat the same keys, NBT paths,
tag names and block names from chunk to chunk. zlib cannot exploit that within a single
diff. The engine therefore compresses diffs with one built-in 32 KiB dictionary,
`core/src/main/resources/dragonbackup/diff-dictionary-1.bin`. It was trained on diffs
from 18 series covering Alpha to 1.21.11, modded and vanilla, by
`tools/build_diff_dictionary.py` (removed with the Python engine; see the git history). About half of it is readable text, for example:
- op paths: `Level.LastUpdate`, `Level.Entities`, `sections[Y=-3].block_states.palette[5]`;
- entity data: `generic.maxHealth`, `generic.movementSpeed`, `UUIDMost`, `HurtByTimestamp`;
- block palettes: `minecraft:deepslate_redstone_ore`, `minecraft:lava`, `waterlogged`, `east`.

Both shipped dictionaries were trained only on worlds made for this project: the generated
test series (`tools/harness/generate_series.py`) and the project authors' own vanilla and
modded worlds. A dictionary keeps verbatim pieces of what it was trained on and ships in
every jar, so a future dictionary must come from the same kind of data.

Diffs also name their base by version only (`:5`). Format 2 repeated the region and chunk
(`region/r.-1.0.mca:26,6:5`), which the row already records.

A diff is stored as `0x01`, the dictionary id (LEB128) and a raw deflate stream; format 2
diffs (zlib streams, which never start with `0x01`) stay readable. Shipped dictionaries
never change, and a test pins their hashes: a better dictionary would be added under the
next id, and the engine would keep reading the old one. Raw deflate has no checksum of
its own, so restores check every rebuilt diff against its recorded hash.

How well one dictionary generalises was measured leave-one-out: built from 17 of the 18
series, then used on the 18th.

| Series (dictionary built without it) | Diff bytes, share of format 2 |
|---|---|
| Generated, Alpha to 1.12 | 15–48% |
| Generated, 1.14 to 1.21.11 | 50–65% |
| LOTR (modded 1.7.10, singleplayer) | 50% |
| the-1710-pack (modded 1.7.10 server) | 68% |
| vanilla 1.14.1, normal and flat | 19–43% |
| vanilla 1.21.11, normal and flat | 23–24% |
| **Mean** | **about 43%** |

The worlds at the top of the range have diffs dominated by raw light and block arrays,
which no dictionary can predict. On the 12 generated series (which the shipped dictionary
was trained on), total stored incremental bytes fell 41% and diff bytes 47% against
format 2.

Alternatives measured on the same diffs:
- **A dictionary per store,** built from its own first diffs: similar results (diffs −49%
  on the generated series), but the first incremental and NBT file diffs gained nothing,
  and every store had to keep and look up its own dictionaries.
- **A dictionary per era** (numeric ids up to 1.12, palettes 1.13–1.17, 1.18+): no better
  than one dictionary for all versions.
- **zstd:** 90–100% without a dictionary, 26–51% with a 128 KiB dictionary. That is no better
  than zlib with a dictionary, and it would need a native library in the mods.

Dictionary 1 has visible flaws: the trainer kept many paths that differ only in an index
(`Level.TileTicks[54]` and `Level.TileTicks[35]`), and some very common block names such as
`minecraft:dirt` are missing while rarer ones such as `minecraft:deepslate_lapis_ore` are
present. A builder that fixes this was tried (October 2026, 20 worlds including 26.3 and two
modded 1.7.10 worlds, each measured with a dictionary built without it, relative to no
dictionary):

| Dictionary built by | Mean | Worst |
|---|---|---|
| zstd's trainer (how dictionary 1 was made) | 50.2% | 77.7% |
| Strings only: every string in the diffs, with indexes cut out (`Level.TileTicks[`), scored by the share of each world's diffs containing it, without substrings of chosen strings, most valuable last | 71.2% | 84.4% |
| 8 KiB of those strings after 24 KiB from the trainer | 50.1% | 77.6% |
| 16 KiB of those strings after 16 KiB from the trainer | 52.0% | 77.2% |

The strings are not where a dictionary helps most: the trainer's segments also hold the
binary framing around them (msgpack headers, operation codes, typed numbers and common
values), which a list of strings misses, and the duplicate paths cost little. Dictionary 1
also works on versions it never saw (26.3: 71.5%, against 72.2% for one trained with 26.3).
So dictionary 1 stayed as it was, and the next dictionary came with a change to the diff
encoding ([store format 4](#store-format-4)).

Full chunks stay in their original zlib form: zstd 19 or LZMA would make them only 15–18%
smaller, at 5–12 MB/s (hours of CPU for a large world), and every restore would have to
recompress them.

## Store format 4

Two changes; a format 3 store is upgraded in place like format 2
was (older diffs and manifests stay readable).

### Compact diff layout and dictionary 2

The operations in a diff are unchanged; only their encoding is smaller. A diff is
`[base, ops]` (the base version as an integer), and each operation is
`[shared, code, piece, ..., value]`: the path is cut into pieces before each `.` and `[`,
an operation lists only the pieces after those it shares with the previous operation's
path, `[N]` pieces are integers, and the operation is a number instead of a name. Sparse
array patches (mostly light arrays) store index gaps and, for byte arrays, the new values
as one byte string. `DiffCodec` describes the layout exactly. These diffs are
compressed with dictionary 2 (`diff-dictionary-2.bin`), trained on the new layout from
the same 20 worlds as the comparison above, and stored as `0x02`, the dictionary id and a
raw deflate stream.

Leave-one-out over those 20 worlds, stored diff bytes came to 82% of format 3 overall
(70–95% on most worlds). The exception is superflat worlds, where almost every diff only
sets `LastUpdate` and is a few bytes either way: there they grew by about 2 bytes each
(up to 142% of format 3), next to the roughly 45 bytes of database row every diff costs.

### Duplicate palette entries

Minecraft's upgrade of pre-1.18 chunks can write a palette that names the same biome or
block state twice, with cells using both entries. The diff engine compares sections as
hashes of each cell's block state or biome, which cannot say which of two equal entries a
cell used, so such a chunk's diff never rebuilt it exactly and the chunk was stored whole.
In format 4 chains a section
with a duplicate entry keeps its packed data instead, and its diffs verify. A chain that
contains a format 3 diff still replays the old way, exactly as its diffs were written and
verified.

### Delta manifest payloads

Each snapshot's payload (the reference for every chunk and file) used to be complete,
which on an idle server made it most of each hourly backup: 19 KB per snapshot on the
vanilla 1.14.1 series, 0.9 MB on LOTR. A payload may now be a delta against the most
recent full payload: only the entries that differ from it, with `null` for removed ones.
A delta always names a full payload, never another delta, so a lost payload file affects
only the snapshots that share its base. A delta is written while it stays under half
the size of the full payload; otherwise the payload is full and becomes the new base. A
snapshot identical to the previous one (an idle world, or duplicate copies imported in a
row) writes no payload at all: its `payload_file` names the previous snapshot's. The
main manifest JSON is also written without indentation.

### Effect on stored incrementals

Stored bytes of every incremental (chunk and file data plus manifests) against format 3,
same worlds and engine:

| Series | Diff and file data | Manifests | Total |
|---|---|---|---|
| Generated 1.16.5, 1.21.11, 26.3 (8 snapshots each) | 75–78% | 69–70% | 74–76% |
| vanilla 1.14.1 (3 snapshots, much new terrain) | 94% | 38% | 92% |
| LOTR (7 snapshots) | about 99.6% | | |

Worlds whose incrementals are mostly newly generated chunks (LOTR adds 4,000–69,000 new
chunks per snapshot) gain least, because new chunks are stored whole.

## Store format 5

Two changes; format 4 stores are upgraded in place (older data
stays readable).

### Chunks saved again without changes

Minecraft rewrites a chunk's `LastUpdate` (the game time of the save) every time it
saves it, and `InhabitedTime` grows while players are near, even if nothing else in the
chunk changed. Such a chunk used to cost a diff of a few bytes plus a database row of
about 45 bytes. Now it keeps referring to its stored version, and the two values go into
one row per region and snapshot (table `chunk_volatile`: varint-coded, about 6 bytes per
chunk, checksummed). The region's manifest entry maps each such chunk to its row,
`"_vol": {"x,z": snapshot}`; a chunk whose values did not change since keeps the previous
snapshot's row. A restore, `restore-chunks` and validation write the values back into the
rebuilt chunk; both fields are fixed-width longs, so it is byte-for-byte the chunk that
was saved. `verify` checks that every row a snapshot needs is present and intact.

A backup recognises these chunks without rebuilding the stored version: it takes the
stored version's two values from the diffs that set them (or from its full version),
writes them into the new chunk, and requires the result to hash exactly to the stored
version. The fields are read from the chunk's top-level compound, or its `Level`
compound before 1.18 (`VolatileFields.java` describes the layout).

### Oversized chunks stored as chunks

A chunk too large for its region file lives in `c.<x>.<z>.mcc` beside it, and its region
entry holds only its compression byte with the `0x80` bit. Backups now store such a chunk
like any other (the region entry's compression type with the `.mcc` file's contents), so
it is diffed when it changes instead of copied whole, and list it in the region's
`"_ext"` entry; restores write the region entry and the `.mcc` file back. A `.mcc` file
whose region entry does not point to it is still kept as an ordinary file.

### Effect on stored incrementals

Bytes added by every snapshot after the first (stored rows with their measured row
overhead, plus manifests), Java engine, format 5 against format 4:

| Series | Added by later snapshots | Chunks saved again without changes |
|---|---|---|
| Generated 1.7.10 (8 snapshots) | 69% | 353 |
| Generated 1.12.2 (8 snapshots) | 72% | 389 |
| vanilla 1.14.1 (3 snapshots) | 80% | 3,062 |
| Flat 1.21.11 (3 snapshots, mostly new terrain) | 98% | 4,420 |
| Generated 1.21.11 / 26.3 (8 snapshots, building) | 98% / 100% | 54 / 38 |

The gain is largest where chunks are saved while little happens in them (idle servers,
the old generated series where only time passes); where every saved chunk also changed,
nothing changes. Backups took the same time or less (no diff is computed for these
chunks); restoring the newest vanilla 1.14.1 snapshot took 2.4 s instead of 2.3 s, since
those chunks are recompressed.

## Store format 6

Files of 64 MiB or more are stored in parts; format 5 stores are upgraded
in place. Before, such a file was read into memory whole, which needs as much memory as
the file per backup thread, and from 2 GiB (Java's array limit) or about 1 GB (SQLite's
default blob limit) it could not be backed up at all. Such files are rarely part of a
world, but environments often hold one, such as an old world archive left in the server
folder.

- A large file is read in 8 MiB parts (the last one shorter). Each part is stored once in
  table `file_parts` under a 16-byte key: its XXH3-64 then its XXH64, big-endian. The
  file's row in `files` has `parts = 1` and holds the parts' keys in order; its content
  hash is the XXH3-64 of those keys. A changed byte stores one new part, and an unchanged
  file stores nothing (`LargeFiles.java`).
- Restores, validation, `verify --deep` and the import restore check read the parts one
  at a time and check each against its key. NBT diffs are not made for these files.
- The Java engine hashes such a file in its worker thread to tell whether it changed and
  reads it again to store it, so no thread holds more than one part.
- Each large file backed up gets a warning with its size, since one in an environment is
  usually an archive that an ignore rule could leave out.

## Store format 7

A backslash in a file or folder name is kept as part of the name; format 6
stores are upgraded in place. Before, every backslash in a path was read as a folder
separator, so a folder such as `world\Mod statistics\` (which some mods create on Linux
servers by building paths with backslashes) was stored as `world/Mod statistics/`. The
snapshot then restored the files into the wrong folder, and the import restore check
refused it.

- A backslash separates folders only on Windows, where it cannot be part of a name.
  Manifests written from format 7 on say `"keys_exact": true`; older ones are read as
  before, so stores from the earliest Windows versions (which kept backslashes as
  separators) still restore.
- Imported zips: a backslash separates folders only in a zip with no `/` in any name, as
  some old Windows tools wrote them. Tar archives always use `/`.
- A store carried between systems keeps working: on Windows, a name with a backslash
  from a Linux or macOS store is restored as folders (what the mod that wrote it meant),
  and later backups store it under that path.
- Names Windows cannot hold (a `<>:"|?*` or control character, a trailing dot or space,
  or a device name such as `aux.txt`) are refused by name when such a store is restored
  on Windows: the rest is restored and the restore reports the files it left out
  (`PortableNames`). Without this, a ':' in a name would have
  written an NTFS alternate data stream of another file.

Environment backups also store region files with chunk-level storage now, as world
backups do (before, a world left in a server folder was stored as ordinary files, so each
changed region file was stored whole again). `restore-files` restores matching region
files too, rebuilt whole.

## Store format 8

Files other than region files used to be stored whole and uncompressed each time they
changed. Five changes (`FileEncoding.java`, `LargeFiles.java`); format 7 stores are upgraded in place (older
versions stay readable):

- **Compressed full versions.** A full version of a file that is not in an already
  compressed format is kept as a raw deflate stream (level 6) when that keeps at most 90%
  of its size (`files.encoding` 1). Already compressed formats are recognised by their
  first bytes and stored as they are, without spending time on them: zip and jar, gzip and
  zlib (NBT files), PNG, JPEG, GIF, WebP, Ogg, FLAC, MP3, MP4, xz, 7z, bzip2, zstd, LZ4, RAR
  and web fonts.
- **Append diffs.** A file that is its previous version with bytes added at the end, such
  as a log, is stored as a diff of `0x03`, the base version (LEB128) and a raw deflate
  stream of the added bytes. They are based on the previous version, not on a jump-chain
  base as NBT diffs are: a restore reads the same bytes either way, and only joins them, so
  a long chain costs one small row read per step, while jump bases store the same lines
  again in several diffs. A version whose chain is 1,024 versions long gets no append diff
  (the next one is stored whole and starts a new chain). The check costs one hash of
  the file's first bytes: the base's length is recorded (`files.size`) and its hash already
  was, so the base is not read. For versions stored before format 8, which have no
  recorded length, the base is rebuilt and its bytes compared. Only files not in an
  already compressed format (and not NBT files, which get NBT diffs) are checked.
- **Shared content.** A full version of 4 KiB or more with the same content as a stored
  full version (a copied, moved or renamed file, or one changed back) is stored as a
  reference to it (`files.encoding` 2: LEB128 version, UTF-8 path). A version of the same
  path is matched by its 64-bit hash, as unchanged files always have been; a version of
  another path only if its bytes are equal too, so a hash collision cannot make a restore
  wrong. The lookup uses an index of the hashes of full versions of 4 KiB or more (a
  partial index, about 30 bytes per such version). Identical files in one snapshot share
  too: the engine decides this in its single writer thread, in the snapshot's file order.
- **Renamed logs.** A file of 1 MiB or more that is another file's version from the
  previous snapshot, in the same folder, with bytes added is stored as a diff of `0x04`,
  the base version, the length of the base's path (both LEB128), that path and a raw
  deflate stream of the added bytes. That is what a restart does to Forge's
  `fml-server-latest.log`: it is renamed with the lines written since the last backup, and
  the older numbered logs move along (a copy of an append diff becomes an empty one; a
  copy of a full version is shared content, which is looked up first). The candidates are
  the previous snapshot's files in the folder of 1 MiB or more and no longer than the
  file. The longest is tried first, and each costs one hash of the file's first bytes; a
  match must then have equal bytes, as for shared content. A base whose chain is 1,024
  versions or longer is not used.
- **Large files** (64 MiB or more, stored in 8 MiB parts and never held whole): parts are
  kept compressed (`file_parts.encoding`) unless the file's first bytes show an already
  compressed format, until a part does not compress by 10%. A part's key stays the hash of
  its raw bytes, so parts are shared as before, and the bytes the engines' different zlib
  builds produce do not matter. A large file that grew by at most 8 MiB since its previous
  version, itself a large file's, is stored as an append diff. The check compares
  the base's recorded hash (that of its parts' keys) with the keys of the file's first
  base-size bytes: only the part holding the base's end is hashed again. A file that grew
  more is stored in parts, which shares every unchanged part and starts a new chain. A
  file that crosses 64 MiB is stored in parts once. Restores, validation and `verify
  --deep` read such versions piece by piece: the parts, then each appended piece, checked
  against the recorded hash at the end.

Every reader goes through one function that undoes this (`BackupStore.getFile`), so restores, validation, `verify --deep`, NBT diff bases and
`restore-files` see the file's bytes. A reference whose target is missing counts as a
missing version, and a damaged deflate stream as damaged data.

### Effect

Format 7 against format 8, `tools/bench.py`. The environment series replays 45 snapshots of a modded 1.7.10 server folder
from the [six-year import](#six-years-of-a-modded-server): mods, configs, and logs that grow
and rotate.

| Series | Store, format 7 | Format 8 | Added by later snapshots, format 7 | Format 8 |
|---|---|---|---|---|
| Server folder (45 snapshots) | 1,737 MB | 383 MB | 1,346 MB | 19 MB |
| Generated 1.7.10-1.21.11 (8 snapshots each) | 2.98-5.41 MB | +1.2% to +2.2% | | unchanged |
| vanilla 1.14.1 (3 snapshots) | 54.6 MB | 52.5 MB | | unchanged |
| vanilla 1.21.11 (2 snapshots) | 56.6 MB | 56.7 MB | | unchanged |
| LOTR (5.5 GB world, 2 snapshots) | 3,779 MB | 3,779 MB | | unchanged |

Small stores grow by about 65 KB once: the content-hash index's first 64 KiB page. The
server folder's later snapshots add less with each change since:

| | Added by the 44 later snapshots |
|---|---|
| Format 8 as first written (append diffs on jump-chain bases) | 18.9 MB |
| Renamed logs stored as appends to the file they were | 15.2 MB |
| Append diffs based on the previous version | 8.0 MB |

Append diffs based on the previous version, against jump-chain bases, on one log appended
to 1,000 times without a restart (18 MB in the end): the store was 6.5 MB instead of
15.6 MB (the Python engine of the time: 7.3 MB instead of 16.4 MB). Restoring and deep-verifying the last
version, at the end of a 999-step chain, took 5–31 ms more CPU time (Java's restore 0.53 s
against 0.51 s, including the JVM's start), and each of the last backups, which measure
the chain, 6–36 ms more.

Large files, on a log over 64 MiB built from the same server's log: it starts at 82 MB and
grows by the bytes the real log gained between backups (41 steps, 47 MB, repeated four
times for 164). "Streaming" is simulated: one compressed copy, then append diffs in jump
chains with no size limit.

| | First snapshot | Added by 41 later | Added by 164 later |
|---|---|---|---|
| Raw parts (before) | 83.0 MB | 181 MB | 895 MB |
| Compressed parts, append diffs on jump-chain bases | 7.3 MB | 6.5 MB | 27.1 MB |
| Compressed parts, append diffs on the previous version | 7.3 MB | | 12.3 MB |
| Streaming, simulated | 5.9 MB, without the store's own overhead | 12.8 MB | 51.4 MB |

Splitting before compressing costs 0.04% (8 MiB parts restart deflate's 32 KiB window). A
log that grows by more than 8 MiB in one step starts a new chain in parts, which costs
only the changed part and the new ones, as the other parts are shared. Backup and restore
CPU time did not change.

Backup, validation and restore times did not change measurably. The two versions ran twice
in turn, once each first. Which version ran first mattered more than the format: in each
round the second one used 0–22% less engine CPU time on the worlds. Across both rounds:

- **Worlds:** no slowdown.
- **Server folder:** backups took 1–3% more CPU time in both rounds, from compressing
  changed text files.
- **Restores and validation:** the same, within 0.1 s.

Ten alternating restores of the vanilla 1.14.1 store also took the same CPU time (7.4 s)
with either version.

What this means for removing backups later: a stored version can be the target of
references from other paths and snapshots. Deleting one needs a lookup of the versions that
refer to it (by its content hash, which the same index answers) and either keeping it or
moving its data to one of them. That is a few index lookups per deleted version, not a scan
of the store.

## Store format 13: jars by entries

A game folder's size is mostly mod jars, and a modpack update changes a few files in most of
them, under new file names. Up to format 12 a changed jar was stored whole. In a large public
modpack followed over eight consecutive releases (about 450 jars), that took 3,660 MB; stored
by entries it takes 1,136 MB, and the seven updates add 165 MB instead of 2,386 MB. In the jars
that changed and had an older version, 95.5% of the entries and 89.8% of the compressed bytes
were the same as in that version.

| Stored as | First release | 7 updates | Total |
|---|---|---|---|
| Whole jars (format 12) | 1,274 MB | 2,386 MB | 3,660 MB |
| Each entry once, compressed as in the jar | 1,114 MB | 290 MB | 1,403 MB |
| + Deflate 9 in 4 MiB groups | 970 MB | 273 MB | 1,242 MB |
| + diffs against the older version (with headers as entries) | 971 MB | 165 MB | 1,136 MB |
| The engine: new entries kept as in the jar, until recompressed | 1,131 MB | 174 MB | 1,305 MB |
| The engine, recompressed (`recompress-jars`, in the background) | | | 1,131 MB |

The engine compresses groups at level 6, which takes 0.26% more than level 9 (the table's
level) for a third less compression time (see [What was measured](#what-was-measured-to-choose-this)).

### How a jar is stored

Files whose name ends in `.jar` and that read as a zip (`JarLayout`) have a row in `files`
with `encoding` 3 and a **recipe** as its data, and their entries in the table **`jar_groups`**
(`JarGroups`), the only table this format adds. Nothing else about the row changes: its
`content_hash` and `size` are the file's, so unchanged jars are found as before, and every
reader gets the file's bytes from `BackupStore.getFile` (a jar of 64 MiB or more through
`LargeFiles.openVersion`, one entry at a time).

- **The recipe** lists, for each entry in file order, how many bytes of the skeleton come
  before it, which central directory record it is, and where it is stored (group and index),
  then where the skeleton is stored.
- **The skeleton** is everything in the jar that is not an entry's bytes, as it was: local
  headers, the central directory, comments, a prefix before the zip, trailing bytes, signing
  blocks, and any entry not understood (encrypted, another method, overlapping another). So
  whatever a zip holds, the rebuilt file is the same bytes. A file that cannot be read as a
  zip, or uses zip64, is stored as any other file. The skeleton is itself stored as an entry,
  in groups of skeletons, so a new version keeps only a diff of its headers (17 MB less on
  the eight releases than a skeleton in each recipe).
- **An entry** is stored once, under the XXH3-64 of its bytes in the jar with their CRC and
  length, whichever jars or versions hold it. One the store has an older version of (the same
  path in the paired older jar) is decompressed and diffed; any other is kept as the jar has
  it (`FORM_PENDING`) until recompressed (below). Decompressed, it is held with the zlib level
  that writes its bytes again, or kept compressed as it is if no level does (`FORM_VERBATIM`).
- **A group** holds about 4 MiB of entries, in the order they were read, as one raw deflate
  stream (level 6), with a separate compressed list of its entries (`meta`), so a backup can
  learn what is stored without reading the data. A row records a hash of both columns.

### Kept as in the jar, recompressed later

Checking that standard zlib writes an entry's bytes again means deflating it, and a restore
deflates every entry it rebuilds: on the first release that made the first backup 60 s (4.6 s
storing whole jars) and a restore 18 s (2.2 s). So a backup keeps the entries the store has
no older version of (a first backup's, a new mod's) as the jar has them, in groups of their
own whose data is stored rather than deflated again (they are deflated already), filled to
about 4 MiB of what they decompress to. Restoring them copies them.

`recompress-jars` later stores their content instead: a group at a time, each such entry
decompressed and checked as a backup would, the group compressed at level 6 and put in place
of the old one in one transaction. Entries keep their group and index, hash and check, so no
recipe changes, and diffs against them stay valid: diffs are always made against content
(an entry kept as in the jar is decompressed to be a base). It can stop at any time, power cut
included, and the next run goes on with the groups still waiting. It takes the store's write
lock only to put a group in place, after checking that the row is still the one it read, and
stops if a backup or an edit holds the lock. The space the old groups took goes back to the
disk. The mods run it after each backup, in the same background thread as mirror syncs and
before them, with one thread at the lowest priority (`nice -n 19`; on Windows the lowest
thread priority, `--priority lowest`);
the game or server closing stops it, and the next backup's run goes on with what is left.
`recompressJars` false leaves entries as they are.

`recompress-jars --undo` goes back, for restore speed: every entry held whole with a level
(recompressed, or a changed entry a backup stored whole) is deflated at that level once, which
writes its bytes in the jar exactly, and kept as the jar has it again, in the same steps (a
group per transaction, resumable, stepping aside for backups). Diffs stay diffs: they hold
the most savings and are cheap to apply. A group left with nothing but bytes kept as in the
jar is stored without deflating it again. Entries kept this way are pending, so a later
recompression (the mods' unless `recompressJars` is false) stores their content again.

On the eight releases: the first backup 7.3 s (4.6 s storing whole jars) and updates 4 to 9 s; restores 2.5 to 5.6 s while entries are kept as in the jar, 18 to 24 s once
recompressed. Recompression took 125 s on one thread, 1,262 MB of groups down to 1,089 MB
(705,130 entries decompressed, 13,303 kept as they are), the same as storing them decompressed
at once.

### Diffs

A changed entry is diffed against the same path in the **older version of its jar**. File
names change with versions, so jars are paired by the paths they hold: the previous
snapshot's jar sharing at least half of the smaller jar's paths (leaving out `META-INF` and
`package-info`). On the four packs measured this paired as well as reading each mod's ID
(244.0 MB against 246.1 MB for the changed jars; file names alone: 366.0 MB, nothing saved),
needs no metadata in any loader's format, and the two agreed on all 336 jars both could pair.

`ByteDiff` is a separate diff from the NBT diffs chunks use, which only understand NBT. It
records runs of new bytes and copies from the older version (matches of at least 16 bytes,
found through a hash of every 8 bytes), is checked by rebuilding before it is kept, and is kept
if at most 90% of the entry's size; the group then compresses it. Diffs take the **jump chains**
chunks and NBT files use (`Chains.jumpBase`): diff number n is based on number n - lowbit(n),
so a restore applies at most log2(n) diffs. Each entry records its place in its chain and its
base. Over the seven updates, sequential diffs took 171.9 MB and jump diffs 173.5 MB (0.9%
more), with a longest chain of 3 instead of 7. Files in an already compressed format (PNG,
Ogg and so on) are not diffed, as of about 26,000 diffs only 46 were images; nested jars are.

### Exact rebuilds

A restored jar must be the same bytes on any machine, but Java's `Deflater` writes what the
zlib it was built with writes. So jars are recompressed by **`ExactDeflate`**, a pure-Java
deflate from JZlib, with the block-truncation heuristic zlib compiles out removed (JZlib
kept it, and differed from zlib on larger inputs). It adds about 28 KiB. On 3,318 jars
(3.8 million entries, 8 GB compressed) from eight versions of four packs:

| Deflate | Entries rebuilt exactly | Bytes |
|---|---|---|
| Java's zlib (Java 8, 17, 21 with their own; 26 with the system's) | 98.28% | 97.69% |
| JZlib as published | 97.94% | 87.95% (69.5% of entries of 32 KiB to 1 MiB) |
| `ExactDeflate` | 98.28% | 97.69% |

Its output was the same as Java's zlib on all 1,667,653 entries of 935 distinct jars and 273
chunks, at levels 1, 6 and 9. It takes about 1.18 times as long. A backup rebuilds each new
entry with it, stopping at the first byte that differs, and keeps the original bytes of any
entry none of the nine levels writes. Every rebuilt jar is checked against its recorded hash.

Chunks and NBT files recompressed by a restore keep Java's zlib, for speed, unless a check at
first use shows it does not write standard zlib's bytes (zlib-ng), when they use this port too
(`Compression.usesPortedDeflate`). On such a JVM a backup's sample check of changed zlib chunks
tries the JVM's own zlib first (the game on it most likely wrote them), then the port only
where that misses (a world from another machine); whichever last matched is tried first after
that and given to the chunks not checked, so a chunk is deflated twice only where the writer
changes. Chunks the JVM's zlib writes again are recorded as `Compression.ZLIB_JVM` (like LZ4's
compressor code) and restored with that zlib, which is faster too; a chunk neither writes
again gets ZLIB_JVM as well, and ends the checks. A re-saved chunk patched by a restore is
checked against the JVM's zlib first in the same way. Tests stand in for such a JVM with
`-Ddragonbackup.zlib=other` (its Deflater with another strategy).

### Reads and time

A jar unchanged in size and time is not read; one that changed is read once. Its entries are
hashed from those bytes, and **only entries not stored yet are decompressed**, checked and
diffed, so an update's work follows what changed rather than the size of its jars. On the
eight releases, on two threads, with every new entry decompressed by the backup: the first
backup 52 s, each update 4 to 8 s; a restore 13 to 19 s with a 1 GB heap and 21 to 28 s with 384
or 512 MB (for entries kept as in the jar, see above). Diffing took 1.5% of the CPU time of the updates.

The validation after a backup does not compress anything either, as inflating is about 11
times faster than deflating: a changed jar's skeleton must be the same, and each entry must
have the hash, CRC and length it was stored from and decompress to its stored content (the
backup checked, when it stored the entry, that its form writes those compressed bytes). On the
last update that took 3.6 s, against 8.7 s rebuilding the jars. If anything differs, the jar is
rebuilt and compared. `validate --full-validate` and `verify --deep` always rebuild.

On the servers of four modpacks (about 330 to 470 jars), where a backup also copies the world and
game folder and validates, with every new entry decompressed by the backup, the first backup
took 45 to 106 s (10 to 31 s before this format) and an update 23 to 41 s (about 20 to 30 s
before). The first backup's cost is paid once, in the
background, and the mod says so when it starts one (a world or game folder with no store yet).

When entries were all decompressed by the backup, most of a first backup's time was the check
that standard zlib writes each entry's bytes again, one deflate of everything (on the first
release, 53 s of CPU for 2,025 MB with the ported deflate; tries at levels that did not match,
8 s). Compressing groups ran beside it on its own threads (at level 9, about 43 s of CPU), so
level 6 left the first backup's time on two threads the same (58 s at 9, 60 s at 6) and saves
CPU rather than time. That check now runs in the background (above).

### Memory

Everything is bounded, within the engine's default 1 GB heap (`engineMemoryMB`), and the
eight releases also ran in 384 MB: a group being filled and at most threads + 1 being
compressed (4 MiB each, more only for a single larger entry); one jar of 8 MiB or more in
memory at a time, read and handled by the writer thread; a jar of 64 MiB or more (up to 2 GiB) is
not held at all but hashed, then split as it is read in order, holding its central directory, its
skeleton and one entry at a time (each at most 64 MiB, or an eighth of the heap; a jar with a
larger one, as one memory runs out for, is stored in parts as any large file); diffs only of
entries up to 16 MiB; recompression one group at a time, at most 64 MiB decompressed. Reading,
recently used groups are shared by all threads in at most an eighth of the heap (64 MiB), and
rebuilt jars of 1 MiB or more take a share of a third of the heap, one builder per 256 MB, so
threads wait for each other rather than run out of memory.

### Editing and upgrades

Deleting or rewriting versions removes groups no jar needs any more, and in a group some of
whose entries are still needed, overwrites the others' bytes with zeros (the rest keep their
place), so what was deleted does not stay in the store. A jar moved to the other part is
stored whole there. A backup writes a jar's row only after its groups, so one cut off leaves no
row naming a group that is not there; groups it did write are used by the next backup.

Format 12 stores are upgraded in place: rows already stored stay as they are and readable, so
the first change to each jar afterwards stores its entries whole (no diff against a jar stored
before format 13), and later changes share them. Engines before format 13 refuse the store.

### What was measured to choose this

On one large pack's two versions (1,584 MB as whole jars), total with headers:

| Compression, 16 MiB groups | Stored | Compress CPU | Decompress CPU | In the jar |
|---|---|---|---|---|
| Deflate 9 | 908 MB | 55 s | 2.0 s | nothing |
| zstd 9 | 842 MB | 24 s | 1.0 s | 6.2 MB, native |
| zstd 19 | 812 MB | 540 s | 1.4 s | 6.2 MB, native |
| xz 6 | 798 MB | 529 s | 32 s | 164 KiB |

Deflate keeps the mod's jar as it is and runs in Java on every platform, and most of what an
update adds is removed before compression. Other choices, each on the same data:

- **Group size:** Deflate looks back 32 KiB, so on the seven updates groups of 256 KiB, 1 MiB,
  4 MiB and 32 MiB took 437.8, 436.9, 436.6 and 436.6 MB. 4 MiB keeps single-file reads small.
- **Order in a group:** as read (each jar's entries together) took 1,126.5 MB, sorted by file
  type and name across jars 1,143.1 MB, and a group per file type 1,124.9 MB, not worth having.
- **Level:** Deflate 6 took 0.26% more (1,127.8 MB) and a third less compression CPU (39 s
  against 59 s), so it is used. Groups do not record their level (inflating needs none), so it
  could differ by backup; an update compresses so little that it was not worth a rule.
- **Preset dictionaries:** with zstd 9, one trained on the pack itself saved 2.3% at 64 KiB
  groups, 0.5% at 1 MiB and nothing from 16 MiB. Most of what is compressed is images and
  sound (504 of 652 MB), which no dictionary helps. None is used, and a shipped one could not be
  trained on mods' files anyway (see [Diff dictionary](#diff-dictionary)).
- **Entries with the same content but other compression:** 0.2 MB of 2,518 MB, so entries
  are identified by their compressed bytes alone.
- **Leaving images uncompressed in groups:** 14% larger (1,283.7 MB), so they are deflated too.

## Store format 12: modification times and attributes

A file's entry records its modification time in milliseconds (`{"ref": ..., "mtime":
time}`) and a region file's entry under `_mtime`, read before the file's bytes; restores set
them again. Java 8 on macOS (Minecraft 1.16 and older) reads times to the whole second. A chunk range backup leaves `_mtime` out of the region files it merges, as their
chunks come from two times. A file's entry may also hold `"attrs"`, `{name: hex value}`:
only extended attributes `FileAttrs` allows, each reduced to what it is kept for, and only
those are set on restore, so a store from someone else cannot set others. The list holds
`com.apple.FinderInfo` for macOS Finder aliases (found by their first bytes, bookmark data):
type, creator and the alias flag. They are read and set with `/usr/bin/xattr` (Java's
attribute view on macOS sees only names under `user.`), a call only aliases cost.

A macOS alias holds its target's full path (often with the account's name), so files
starting as bookmark data do are backed up in the private part, whatever the rules say:
on macOS, a backup reads the first bytes of each small file the rules keep in the main
part, except those as the previous snapshot listed them there (`SnapshotCreator.aliases`).

`empty_dirs` (top level) lists the folders with nothing backed up in them, empty or holding
only what the rules leave out, so a restore makes them again; each part lists its own (a
folder the rules mark private is in the private part's), and a chunk range backup keeps
the previous snapshot's list. A folder the rules leave out is never listed.

### Files not read again

A file whose size and modification time are those the previous snapshot recorded is not
read again: its entry is the previous one (`files_not_read_again` and
`bytes_not_read_again` in the stats). Safeguards:

- Only files modified more than 3 s before the previous snapshot read them (`read_at`: when
  the backup began, or the mods' `--copied-at`, when their temporary copy began; file times
  can be as coarse as 2 s), as a file changed after it was read has a later time.
- Files of 1 MiB or more must also have the same sample (`sample`, region files `_sample`):
  XXH3-64 of the first 8 KiB (a region file's header, which changes with any chunk saved),
  4 KiB from the middle and the last 4 KiB. On Windows, files from 1 MiB to 16 MiB are read
  again whole instead: a file written through a memory map changes there without a new
  modification time (Applied Energistics 2's 1 MiB compass files do), and its changes can
  fall outside the sample (macOS and Linux give such writes a new time). Files written
  whole, never in place, keep the sample check there too: archives (`.jar`, `.zip`, such as
  resource packs), images (`.png`, `.jpg`, such as screenshots) and native libraries
  (`.dll`, `.so`, `.dylib`, `.jnilib`). Region
  files are written with ordinary writes, and any chunk saved changes the header the sample
  reads.
- A file of any size that a backup reading it finds changed while its modification time
  stayed the same is marked (`read_always` in its entry, kept from snapshot to snapshot) and
  read by every backup from then on. Small files are not read again otherwise, as reading
  thousands of them takes a few milliseconds each on a hard disk or with Windows' scanning
  of each opened file; such a file is found by the rolling read below.
- The rolling read (since 2026-12-09; before, every file was read once a day, all in one
  backup, which made the first backup of a day's play three times as long and could stall
  the game). Each backup marks for the next one the files and region files it would not
  read again that were read longest ago, about 1/24 of their bytes (`reread` in a file's
  entry, `_reread` in a region file's), and the next backup reads those whole; the mods'
  copy takes them (they are left out of the copy index). Each entry records when the file
  was last read whole where that is not the snapshot it is stored from (`read_in`,
  `_read_in`). By bytes and by when each file was last read, so the share stays even as
  files are added (read as new, then in turn), grow or change (read because they changed,
  which puts them at the back); one larger than the share is read alone when its turn
  comes. So every file is read whole at least once in 24 backups (about a day of hourly
  backups); the stats count `files_reread`, `files_reread_next` and `bytes_reread_next`.
- Every file is read with `--read-all` (the mods' `readAllFiles`), for a chunk range
  backup, and for the first backup after a validation failed (`read_all_next` in
  `store_meta`); `full_read_at` records the last snapshot that read everything.
- The validation after a mod's backup does not read them either (`Validator.notReadAgain`),
  and reads everything when the backup did; a validation that fails makes the next backup
  read everything.

Measured (2026-11-15, Mac SSD, warm cache, 2 threads, backup and validation; this skip
against `--read-all`): a 1.7.10 modpack world of 6-9 GB, five snapshots into one store,
months apart then an hour apart: about the same where months passed (60 against 60 s, 43
against 46 s: diffs take the time), 13.1 against 17.9 s and 7.0 against 12.8 s an hour
apart (8.5-8.9 GB not read). A tester's 26.3 world of 1.4-2.1 GB, five snapshots one to
three hours apart: 4.6 against 4.7 s, 14.0 against 15.7, 6.5 against 7.0, 15.1 against
15.7 (70-85% not read: a world in active play spends its time on changed chunks). Disks
slower than this one, or Windows' scanning of each opened file, gain more.

### Copies of what did not change

The mods copy the world (with saving paused) and the game folder to a temporary folder
before each backup, and the copy, not the backup, read and wrote every file. Files a backup
would not read again now stay out of those copies too (`CopyIndex`):

- After each validated backup the mods run, `mod-backup` writes the store's copy index,
  `private/copy-index.json` (replaced each time): each file and region file the next
  backup may skip, with the size, modification time, sample and mode its snapshot
  recorded (but those the rolling read marked for it), and the next backup's `skipBefore`.
  A failed backup or a failed validation leaves none (`mod-backup` deletes it as it starts,
  and writes it again only at the end). A chunk range backup keeps the one before, but for
  the region files it merged: outside its range it is the snapshot before it, and it keeps
  that one's `read_at` and `full_read_at`, so the next backup applies the same rules.
- The copy applies the rules above to the live file: same size and time, modified before
  `skipBefore`, the same sample where one is needed (read from the file), the same mode.
  A file that matches stays out. The world's copy (in the game) writes those files to a
  carried file passed as `--carried`; the game folder's copy, made by the engine, keeps
  them in memory. Nothing stays out with `readAllFiles`, when the index is for another
  snapshot than the newest (a command-line backup since, a snapshot deleted).
- The backup lists the files left out with the rest (`SourceScan.addCarried`) and takes
  their entries from the snapshot before, checking each against it as it checks a file
  it does not read again. One that does not match, or a snapshot before that is not the
  one the carried file names, fails the backup; the next copy then takes every file.
  The validation after counts them as not read again (`Validator.copySkipped`).

No store format changes: snapshots are as they would be from a full copy. Files under
links a rule backs up through, `.mcc` files and region files with chunks stored outside them
are always copied.

### Stores on network drives

SQLite's write-ahead log keeps an index in memory shared through a file beside the database,
which a network filesystem cannot share (Linux's SMB client answers "database is locked"
when the store opens). A store whose folder is on SMB, NFS, sshfs or another network
filesystem (`FileOps.onNetworkFilesystem`: the filesystem's type; on Windows a `\\server`
path) uses the rollback journal instead (`journal_mode=DELETE`) with every commit flushed
(`synchronous=FULL`, which that journal needs to survive a power cut). Linux's SMB client
still refuses SQLite's locks (it passes them to the server as SMB locks, which do not behave
as SQLite's need): opening the store fails with "database is locked", which the error then
explains (keep the store local, or mount the share with `nobrl`, which keeps locks on that
computer). The store's write lock
(`write.lock`) is Java's byte-range lock, or where that is refused (macOS's SMB client) SQLite's
lock on the same file, which uses what the filesystem has.

### Files that cannot be read

A file a backup cannot read is named in a warning and left out of the snapshot (a file this
user may not read, say). A region file that reads but is not a valid region file is backed up
whole as an ordinary file, so its exact bytes come back. Reads that time out, or end before
the file's length while that length does not change, are tried again for up to 5 minutes
(`FileOps.readWithRetries`, 1 to 10 s apart): OneDrive's online-only files on macOS refuse
reads at once ("Operation timed out") in bursts, seen for most of a minute after many files
were made online-only, and once read short. A file still refused after that stops the
backup, naming it and the likely cause (a sync tool that does not download it), with nothing
backed up: a region file is not stored whole for it, and no file is left out. What the
backup had written is deleted by the next one, as for a cut-off backup. The mods' world copy
retries the same way.

### Region files Minecraft moved

Minecraft 26.1 moved each dimension's `region/`, `entities/` and `poi/` folders under
`dimensions/minecraft/<dimension>/` (the overworld's from the world's top, the nether's from
`DIM-1/`, the end's from `DIM1/`). 1.16 put dimensions added by mods under
`dimensions/<namespace>/<name>/`, where Forge 1.13-1.15 kept them at the world's top
(`<namespace>/<name>/`; before 1.13 they were `DIM<number>/`, which no name maps to).
Chunks are stored by region path, so before format 12 a world crossing such a move was
stored again whole.

A region file entry may hold `_rows`: the region its chunks, timestamp and re-saved rows
are stored under, when not its own path (`Manifests.rowsRegion`). A backup finds the moved
files before reading any (`SnapshotCreator.planRows`): a path `movedFrom` maps to an old one
that the previous snapshot holds chunks for, and the source no longer has, gets `_rows`
naming the old path's region and goes on from the old path's entry. Its unchanged chunks name
the old versions, changed ones are diffs of them, and later snapshots carry `_rows` on, so
chains and version numbers continue as if it had not moved, with nothing recorded per chunk
(one short value per moved region file, written once in a full payload, as payload deltas
carry only what changed). The old path's entry keeps its chunks marked removed, and the
moved one marks removed those it no longer has, so a chunk that comes back is compared
with its old version as for a file that never moved. Two region
files of a snapshot never share a region: an old path that comes back beside its moved copy
(an older game opening the world again) starts afresh as `<path>#<snapshot>`. Chunk range
backups move nothing. Measured on a 1.14.1 world upgraded step by step (85 MB): the step
from 1.21.11 to 26.3 stored 7.2 MB instead of 53 MB (6.2 instead of 43 MB with
`--forceUpgrade`); the rest is chunks the game rewrote.

Everything that reads stored chunks goes through `rowsRegion`. Store edits name a version by
the region it is stored under: `remove` and `delete` keep what an entry stored elsewhere
still names. `remove` of a moved path deletes its versions in the old path's region only
where it has seen every entry stored there: it reads snapshots newest first, so a moved path
comes before its old path's entries; otherwise those versions stay. `move-private` copies the
old path's region with a moved file, and `find` lists the snapshots a version is in under
either path. Other data 26.1 moved (players' files, `data/`) is stored again
([future work](future-work.md)).

### Block palettes 26.1 rewrote

Minecraft 26.1 writes each section's block palette (`block_states.palette`) in a new form: a
block state without properties as its name, a string (a list holding only those is a list
of strings; in a list that also holds compounds, each is wrapped as `{"": name}`), and one
with properties as `{id, properties}`. 1.13-1.21 wrote `{Name}` and `{Properties, Name}`
(in that order; the properties in the same order in both). Level2 already hashed both forms
alike, so cells diffed as unchanged, but the palette lists themselves differed entry by
entry, and a chunk crossing into 26.x was mostly stored whole.

Diffs now hold such palettes in the earlier form (`Level2.paletteForm`, `toNamed`,
`fromNamed`): a chunk whose block palettes are all exactly in 26.1's form (`FORM_26`) has
them put as `{Name}` and `{Properties, Name}` on both sides of a diff, and the diff records
which form its new version is written in; a restore puts its palettes back in that form
before packing the cells (`Level2.reencode(state, form)`). Nothing else in the chunk is
touched: no other `Name` or `id`, and biome palettes, which are names in every version,
stay as they are. A chunk with any palette not exactly in either form (a mod's, or a list
that 26.1 would not write, such as `{id}` alone) keeps its palettes as written
(`FORM_AS_IS`), as every chunk before 26.1 does, since the earlier form needs no change.
Which form to write back comes from the diff, not from the chunk's `DataVersion`, and every
diff is checked when it is made by rebuilding its version byte for byte, as before.

Such diffs start with `0x03` instead of `0x02` (`DiffDictionaries.NAMED_TAG`, same
dictionary and layout) and are `[base, ops, form]` (`Diff.namedPalettes`, `paletteForm`);
an engine before them fails on the first byte instead of replaying them as plain diffs. A
chain replays its diffs as they were made (`ChunkDiffs.applyAll`): `0x02` diffs on palettes
as written; at the first `0x03` diff the state's palettes are put in the earlier form if
the version before it is in 26.1's (`ChainState.namedState` does the same when a diff is
made), and every diff after it must be `0x03` too. So the chains of a store written before
this (still format 12) go on with `0x03` diffs, and their older diffs replay unchanged; a
store written by this engine is not readable by format 12 engines before it, which fail on
those diffs (and a restore checks every file's hash in any case). Measured on the 1.14.1
world above, upgraded with `--forceUpgrade`: the step from 1.21.11 to 26.3 stored 6.1 MB instead of 18.1 MB, every
chunk a diff (7,079 of 15,555 were stored whole before), every restore exact; the diffs
average about 350 bytes, the other changes 26.x makes to every chunk.

Format 11 stores need no change; a format 11
engine refuses a format 12 store, which it would restore without its times.

## Store format 11: symbolic links

Symbolic links (and Windows junctions) in a world or game folder are recorded as links, not
followed: `symlinks` in a snapshot's metadata maps each link's path to its target as
written, and like the folders a snapshot came from it goes to the snapshot's private file
(`private/snapshots/`), since targets are often absolute paths. Before format 11 a link to a
file was stored as a copy of that file and a link to a folder was left out without a word.
Each backup with links names them in a warning, and so does a backup with paths it could not
read.

A whole-snapshot restore makes a link again only when it cannot lead outside the restored
folder: a relative target whose `..` steps all come first and stay inside, in a folder that
is not itself a link, after every file is written. So that a store from someone else
cannot point the game at a file elsewhere, and none of your own links is lost unnoticed,
a snapshot with other links is refused before anything is written (`Restorer.OutsideLinks`):
`--outside-links ignore` (the mods' `restoreOutsideLinks`) restores it without them, named
in a warning, and `--outside-links on` makes them too, still only at a place inside the
folder that is not under another link. `validate` checks that
each recorded link is still the same link in the source. Format 10 stores need no change; a
format 10 engine refuses a format 11 store, which it would restore without its links.

A rule starting with `>` names links (and junctions) to back up through instead
(`ScanPolicy.Compiled.follows`; it leaves out or takes back nothing). Only the shared rule
files (`--policy-file`) count (command-line patterns refuse rule-file marks): in the folder's own rule files
(`dragonbackup/rules/backup.txt`, `.dragonbackupignore`) such rules are dropped and named in
a warning (`ScanPolicy.ignoredFollows`), as a world from someone else brings those files and
a link in it could lead anywhere. `SourceScan` walks what
such a link leads to through the link's own path (`FileOps.walkThrough`, as `walkFileTree`
visits a link as a file), so every path stays under the link's, and the snapshot holds folders
and files there, not a link: a restore makes them in the link's place. `FileOps.followable`
refuses a link that leads to a folder holding it or to one already walked (real paths), so
no loop is walked and nothing twice; such a link stays a link. The engine's filtered
environment copy (`copyFiltered`) and the mods' world copy (`ScanPolicy.worldCopyFollows`:
Java's copy on Windows, cp elsewhere, then what each such link leads to in its place) go
through the same links, so a backup of the copy holds what a backup of the folder would.

Windows marks some folders and files as reparse points: junctions and mounted drives, which
lead elsewhere, but also OneDrive's files and folders and deduplicated files, which do not.
Java reports all of them as "other", and walks into junctions as folders. A folder counts as
a link only when its real path is not where it sits (`FileOps.redirects`), and a Windows
"other" file is read as a file (`FileOps.isFile`); elsewhere "other" is a device, pipe or
socket, never read. Every delete, move and copy treats a junction as a single entry: before
2026-10-19 deleting a folder with a junction in it (a replaced world, a temp copy) deleted
what the junction led to.

## Store format 10: the private part

Paths a rule marks private (`?pattern`, `--private`; by default logs anywhere, a world's
player files, advancements and statistics, and the game folder's crash reports, lists of
players, server list and screenshots: `ScanPolicy.DEFAULT_*_PATTERNS`) are backed up in
`<store>/private/store`, a store of its own in the
same format. A backup scans the source once, splits what it found (`SourceScan.split`),
and takes the private part first, as a snapshot of the private store under the number the
snapshot itself then gets (`SnapshotCreator.backUpPrivateFiles`); the snapshot leaves those
paths out and names the private one in its metadata (`private_snapshot`). Private files
are diffed against their own earlier versions as usual. A private snapshot under that
number already (left by a backup that failed after taking it) is deleted first.

Restores (`Restorer`), verify (`Verifier`), the check after each backup (`Validator`),
`delete` (which also deletes private snapshots no snapshot names), `remove` and `rewrite`
(with the same replacement, so each random one is the same in both) cover both stores;
`find` marks what it finds in the private part. Without `private/store` a restore restores
the rest and warns, and `verify` notes that private files were not checked. The private
store uses 4 KiB pages instead of 64 KiB (`BackupStore.PRIVATE_PAGE_SIZE`): it holds files,
and with 64 KiB pages its empty tables alone took 1.2 MB. Measured against the version
without the new defaults: a 45-snapshot game folder series (logs private in both) 0.4%
smaller; vanilla 1.14.1 and 1.21.11 series 0.2% larger (the private database, about 80 KB)
with the main database the same size; a 5.4 GB modded 1.7.10 world 30 KB larger; backups,
validation and restores as fast.

A world snapshot of several folders (Bukkit's `<level>_nether` and so on) splits each
folder's paths by that folder's rules. Imports split like backups. A chunk range backup
keeps the previous snapshot's private part: it names that same private snapshot (they are
shared, and `delete` keeps one while any snapshot names it), unless the range touches a
private region file; then the private store takes a chunk range backup of its own, based
on that private snapshot. Each region file stays in the part that held it, and the rules
place only new ones, so a rule changed since the last whole backup cannot split a region
file's chunks between the parts. `restore-chunks` reads each region file from the part
that lists it (`ChunkRestorer.Parts`); with the private part missing, it refuses a region
folder the main part has no files in, instead of removing its chunks.

Rules: the last `?` or `!?` rule that matches decides which part a path goes to; ignore
rules leave that as it is, and a `?` rule also un-ignores, so `?p` then `p` then `!p`
backs `p` up privately. `?!` is refused. Restore rules ignore `?` rules
(`Compiled.withoutPrivate`). A scan skips a left-out folder without looking inside only
while no rule taking paths back (`!`, `?`, `!?`) comes after one leaving paths out
(`Compiled.canPrune`); the private defaults come first for that reason, and a rule given
again later (the mods' rule files list the defaults) replaces its earlier copy, which
decides nothing the later one does not. Format 9 stores need no change: format 10 only says a store
may have a private part, so that older versions, which would restore without it, refuse it.

## Store format 9

The oldest store format this engine reads: a store created before format 9 is refused
(`BackupStore.OLDEST_FORMAT`, by its `created_format_version`), with a message saying to
restore from it with the version that made it, or to rebuild it with
`tools/rebuild_store.py --source-cli <an earlier CLI jar>`. A database with no format and
no rows is not refused: it is one a command cut short had only begun to make (the tables
are made one by one and the format last), read as the empty store it is. Stores created at format 9 or
later are upgraded in place the first time a backup or an editing command writes to them.
Commands that only read a store (`BackupStore.openReadOnly`) never upgrade it: they open it
read-only, and temporary tables and views stand in for the tables and columns a store from
an older format lacks. (The sections on formats 2 to 8 above describe how the stored
layouts came to be; this engine no longer reads stores those engines created.)

### Private data out of the manifests

Manifests used to record absolute paths (the world and game folder a snapshot came from,
the stores it links to, the rule files it used), who asked for the backup, and for an
import where it came from, which may be a download link. A store shared with someone, or
attached to a bug report, gave all of that away, including the computer's account name in
every path. Now:

- Those values are in `<store>/private/snapshots/<manifest name>` (`PrivateData`). The
  engine reads them back with the manifest, so nothing changes for the store's owner;
  `list --json` still shows who asked for each backup.
- The store's log and the mods' status files are in `<store>/private/logs/`.
- A link to another store in the same backup folder (a world store's environment store,
  `_environments/<name>`) is also kept in the manifest, relative to that folder. When the
  recorded path holds no store (the backups were moved, or copied without `private/`), the
  relative link is used, and the next change to the manifest records the new path.
- Upgrading moves each manifest's private values and the old `logs/` folder into
  `private/`; a log both folders have keeps the old lines first.

So a store copied without its `private/` folder holds no paths, names or links of this
computer, and still restores, linked environment included. It still holds the world
itself: player files and UUIDs, and whatever players wrote (see the
[guide](what-is-backed-up.md#sharing-backups)).

### Compression type of chunk diffs

`chunks.compression` holds, for each diff row, the compression type (1 gzip, 2 zlib, 3
none, 4 LZ4) a restore writes that chunk version with, so a chunk saved with another
compression than its previous version (the server switched `region-file-compression`)
is still a diff. 260 (0x104) is LZ4 as lz4-java's native library writes it (type byte
4), where 4 is its Java compressor's. Diff rows from before have none and take their
full version's type, as every chain did then. A chunk restored with re-saved
`LastUpdate`/`InhabitedTime` is compressed again like the version it is patched onto.

### Edits

A manifest may list changes made to its snapshot after it was taken, by the store editing
tools: `"edits": [{"at": time, "action": ..., "note": text}]`. `"removed"` (the `remove`
command) adds `"paths_removed"`, how many files and region files the snapshot lost, but
not their names, which may be what was private. `"rewritten"` (the `rewrite` command)
adds `"files": [path, ...]` and `"chunks": {region: ["x,z", ...]}`, the changed versions
the snapshot names (renamed files under their new names); validating such a snapshot
against the world it came from leaves those out and counts them as edited.

### Removing files and deleting snapshots

`remove` (`StoreEditor`) and `delete` (`SnapshotDeleter`) work in an order that leaves a
consistent store at every step, so an interrupted run is finished by running it again:

1. They read every snapshot that stays, as it will be: what each names of the paths in
   question (for `delete`, everything), including the removed-chunk markers of chunk
   range backups, the region files' timestamp tables and re-saved values. `Collector`
   holds this compactly: per region a set of longs (chunk and version), per file a set of
   versions.
2. The manifests change first. `remove` writes new payloads for the changed snapshots and
   for every snapshot whose payload is, or is based on, a changed one's, under new names,
   rewrites each manifest to name its new payload (with the edit note), and only then
   deletes the old payloads (`PayloadEdits`). `delete` deletes the snapshots' manifests and
   private files, then does the same for the snapshots that named their payloads. From
   here on no snapshot names a version about to go.
3. `Collector` goes through every stored file and region file in question, one at a time.
   For each chunk (and each file, with the rows of other files built on it), in one
   transaction: every version no snapshot names is deleted, except one that a kept
   version is built on (a diff or append diff of it, a version with the same content,
   another file's append diff of it). That one becomes a placeholder: an empty diff (for a
   file, an empty append diff) of its nearest kept ancestor (following bases down the
   diff tree), holding no data, and each kept version built on it is computed again
   against it, verified as on backup (a chunk diff, an NBT diff, an append diff if it
   still only grew), and kept if smaller than the whole version, else stored whole. Its
   row keeps its place in the tree, at no greater depth, so neither what is built on it
   nor later backups' versions get longer chains (the jump bases of `Chains.jumpBase`
   number a chunk's or file's rows since its last full version). Where a chain starts at
   a deleted full version (no kept ancestor), that version stays a full version holding
   the first version built on it (or on its deleted descendants), which becomes an empty
   diff of it, and the others are computed against it. That costs what storing that
   version whole would, and little more than diffs against the nearest earlier kept
   version (a version is stored full when its diff was too large, so such diffs are
   large too), and keeps the place. A deleted version nothing is
   built on becomes a placeholder too when it lies in that latest run with a row left
   after it, so no row there loses its place (a gap would shift later backups' bases,
   and over many deletions lengthen their chains: by up to 15 versions in a simulation of
   200). A chunk placeholder records no content hash: nothing names it, and each version
   built on it records its own and is verified against it as rebuilt (here, or by the
   backup that builds on it), so hashing it would mean rebuilding it for no check a
   restore relies on. Only when a chain is broken, cannot be rebuilt exactly, or a
   placeholder's base already has 40 versions to read, is the first version built on it
   stored whole and the others computed against that one; versions with the same content
   name one of them, which holds the content. A large version built on a deleted one is
   stored whole in parts. Deleted rows are overwritten (`secure_delete`), then the parts no large file
   names and the region entries with nothing left are deleted.
4. Free pages are given back (stores made with incremental auto-vacuum) and the
   write-ahead log is truncated. Then the store is compacted unless `--no-compact`: `VACUUM
   INTO` a new file beside it, which replaces it (the old file stays intact until then);
   that needs free space about the size of what the store holds, and is skipped with a
   warning without it. The old file's write-ahead log is deleted before the swap, and only
   when empty (a log left beside the new file would be replayed onto it); one still in use
   by another connection skips the compaction with a warning.

`delete` records the next snapshot number in `store_meta` (`next_version`) when it
deletes the latest snapshots, so numbers are not used again; a backup's previous snapshot
is the latest one there is.

Keys are compared as stored.

### Rewriting

`rewrite` (`StoreRewriter`) finds the versions holding OLD with `find`'s search (which
refuses to go on if a version cannot be read: it could not be sure to find them all).
For each chunk and file that holds it, it goes through the versions from the first one
holding it, oldest first, and stores again, under the same numbers, each one that changed
and each diff whose base was stored again: as a diff of the same base where an exact one
is found (chunk diffs verified against the base's new chain, as on backup; NBT file diffs;
append diffs if the file still only grew), else whole. A version's old content is rebuilt
through its chain as it was: a row that a later version is built on is kept in memory, as
stored, just before it is replaced, so memory holds those rows (mostly small diffs), not
every version. NBT must write back exactly as read, or the rewrite stops before
changing that chunk or file. Files over 64 MiB are rewritten whole, in parts, as they
stream, newest version first so each is read through its old chain; the parts they no
longer use are deleted. `SAME_AS` rows follow
the version they name. Then renamed files: the rows naming them (`SAME_AS`, another file's
append diff) get the new name, then their rows. Last, the payloads: renamed keys, and the
whole-file hashes dropped from region entries with rewritten chunks (so the next backup
reads them again rather than taking the entry over), with the edit notes. Deleted and
replaced bytes are overwritten as with `remove`.

`find` and `rewrite` look into files: NBT (also inside gzip), gzip files that are not NBT
(old logs), region files stored as files (each chunk's NBT), and zip files (not jars), each
entry as a file of its own. A zip over 64 MiB (a zipped world) is read as it streams: its
entries up to 64 MiB are held one at a time, larger ones are searched, and rewritten, as
they stream (byte for byte; a stored entry rewritten that way becomes deflated, since a
stored entry needs its checksum before its bytes). A rewritten zip or region file keeps
its entries, their order, times and methods (a region file gets fresh sectors).

### Moving between the parts

`move-private` and `move-main` (`PartMover`) move paths between the store itself and its
private part in every snapshot. Both parts number a version by the snapshot that stored it
(a private snapshot takes its snapshot's number), and a snapshot keeps a path in one part
only, so a path's versions in the two parts never share a number: its rows move as they
are (`BackupStore.copyRowsFrom`: files with the large-file parts they name, region files
with their chunks, timestamp tables and re-saved values), diffs and chains unchanged, and
nothing is computed or verified again. Where a path's history alternates between the parts
(the rules changed), its versions from both end up side by side in one, each still built on
its own base, and later backups' jump bases work on that sequence like any other. The one
exception is a moved version stored as a reference to another path that stays behind (the
same content, `SAME_AS`; a renamed log's append diff): it is stored whole where it goes.
Versions that stay and refer to a moved one are the source part's to settle, as `remove`
does.

The order keeps the store consistent at every step: the rows are copied (one transaction
per path; a row already there must be the same, as an interrupted move leaves it); the
target part's snapshots name them (a main snapshot that had no private part, or shared an
earlier one's, gets a private snapshot under its own number, starting as a copy of the
shared one; payload rewrites as for `remove`, merging each entry: a live entry wins over a
removal marker, and the same entry in both parts is fine); the moved entries are checked
deep where they now are (`Verifier.verifyPaths`); a main snapshot with a new private
snapshot is made to name it; and only then does the source part lose the paths, through
`StoreEditor` and `Collector` with the edit note `"moved"` (`"to"`; the target part's note
says `"from"`). Interrupted anywhere, a path is at worst in both parts with the same
content, which restores the same, and moving again finishes.

A snapshot sharing an earlier one's private part (a chunk range backup names its base's)
goes on sharing it when the entries it moves are exactly those the earlier snapshot moves
into it (`sameAsShared`): a range backup lists its base's files and untouched region files
as they were. Otherwise (a region file the range changed) it gets a private snapshot of its
own, starting as a copy of the shared one's listing.

`move-private` is refused before anything is written when versions of paths that stay in
the store itself hold what moves (`copiesLeftBehind`): stored references either way
(`SAME_AS`, a renamed log's append diff: `BackupStore.crossFileReferences`), and versions
with the same content hash as a moving version (also small files, stored on their own), in
one pass over the files table. Empty files do not count; region files are not compared.
`--leave-copies` moves anyway; a moved version stored on a path that stays is then stored
as a reference to the same content in the target part where there is one
(`findSameContent`), else whole. `move-main` runs the same check the other way (versions
staying private that hold what moves out) and only reports them: `Result.copiesLeft`, a
warning per version in the log and one listing on the terminal.

`apply-private-rules` decides each path by `Compiled.isPrivate` of the rules
`PartMover.privateRules` assembles: the latest snapshot's recorded rules
(`Manifests.POLICY_RULES_KEY`: every backup records `ScanPolicy.rules`, the deduplicated
list it compiled, in its private data, per folder for a snapshot of several folders) or
this version's defaults, then rule files, then `--private` patterns as `?` rules. It runs
the move into the private part first, then the one out of it.

Each main store records a random identity in `store_meta` (`store_id`) when made or first
written to, and a private part takes its store's when first opened through
`PrivateData.open`/`openReadOnly`, which every reader and writer uses; one with another
identity is refused. Without it, a store made again beside an old `private/` folder took
the old private snapshots for ones a failed backup left (`deleteOrphan`) and numbered its
own over them.

A backup and an edit never run at once: both take the store's write lock (`write.lock` in
the store folder, an OS file lock). A backup waits for an edit to finish; an edit refuses
to start while a backup runs, since it may delete a version the backup is diffing against.

## Chunk range backups

A chunk range backup (`backup --from X,Z --to X,Z [--blocks] [--dimension D]`, or
`mod-backup` with the same options, which the mods use for `/dragonbackup start chunks` and
for the pre-restore backup of a chunk restore) stores only a rectangle of chunks of one
region folder, and of the `entities/` and `poi/` folders beside a `region` folder. Its
source may hold just those chunks (the mods copy only them while saving is paused); from a
whole world it reads only the range's chunks. Everything else is taken from the previous
snapshot: the manifest is the previous one with
the range's chunks replaced, those missing from the source marked removed, and the
timestamp table, re-saved values and oversized-chunk markers merged the same way. Merged
region entries have no whole-file hash, since no file holds exactly those chunks. Files
other than region files are those of the previous snapshot. The manifest says

```json
"chunk_range": {"region_dir": "region", "from": [30, 0], "to": [35, 1], "base_snapshot": 0}
```

with chunk coordinates. Because the manifest lists the whole world in the usual format,
every reader, `verify` and the next backup's diffs work unchanged; the next full backup is
based on it, so it diffs the range's chunks against their latest versions. `mod-backup`
validates only the range, against its source (which may hold only the range); `validate`
checks the whole world the snapshot lists. Restoring one whole gives the base snapshot's
world with the range's chunks from this one, so someone can back up what they care about
often and still restore everything at once. Range backups stack like full ones: the base
snapshot may itself be a range backup, so restoring the second of two range backups made
after a full one gives its range from itself, the first's range (outside the second's) from
the first, and the rest from the full backup. `restore-chunks` puts back its chunks, and
warns when asked for chunks outside its range.

## Partial snapshots (cut-off zips)

A zip copied while it was still being written (by rsync while a backup mod wrote it, say)
ends early: it has no central directory, and `import` could not read it before store
format 12. Its members are written one after another, each with its own header and
checksum, so every member before the cut is whole, the one the cut falls in is not, and
those after it are gone, with their names. `import` reads such a zip member by member
(`ImportSources.recoverZip`, Java's ZipInputStream: each member's checksum checked; ordering
by save time reads it the same way, `SourceTimes`), unless `--no-partial`.

The snapshot is partial, built as a chunk range backup is: what the source has is backed
up, and what it lacks (region files, files, the empty folders the previous snapshot had)
is listed as in the previous snapshot (`SnapshotCreator.Options.partial`, `carryMissing*`).
Nothing in the zip tells a file it lost from one deleted since, so the snapshot does not
try. A region file the cut falls in keeps the chunks wholly before the cut that decompress
(each zlib chunk has its own checksum; `keepWholeChunks`), with the header's other entries
cleared and its timestamp table kept; its other chunks, which the header says were there,
are listed as before, with their re-saved values and oversized-chunk markers, and the entry
has no whole-file hash, size, time or sample. Cut in its header (its first 8 KiB), the file
is left out and listed as before. Any other file the cut falls in is listed as before, and
what was read of it is kept beside it as `.dragonbackup-partial/<path>`, which no restore
writes unless a `restore-files` pattern names that folder: a file cut short (a `level.dat`)
could break the world in its place, while its start may still help someone recover it.

The metadata says so, and so does the name (`Partial: cut-off zip (<the source's label>)`,
which `list` and the mods show):

```json
"partial": {"reason": "cut-off zip", "archive": "world-b.zip", "members_whole": 4,
  "member_cut": "region/r.1.0.mca", "member_cut_bytes_read": 51200, "member_cut_chunks_lost": 10,
  "listed_as_before_from": 0, "region_files_as_before": 0, "chunks_as_before": 10, "files_as_before": 2}
```

and the store's log (private, `private/logs/`) lists every member read whole and the one
cut. `restore` and `restore-chunks` refuse a partial snapshot unless `--allow-partial`,
which the mods never pass, so it cannot be restored in game; `restore-files` restores its
files one by one (those listed as before come from the snapshot before). Validation and the
import's restore check compare only what the source has. The next backup goes on from it
as from any snapshot, so a whole copy of the world after a partial one is stored as after
the snapshot before (chunks the partial one listed as before are diffed against their
versions, not stored again whole).

## Cut-off backups

A backup cut off before its snapshot was written (a crash, a kill, a power cut) leaves rows
that no snapshot names, under the number it took. It records that number with its first rows
(store_meta `writing_snapshot`: its manifest without the listing, in the same commit as
those rows, so no extra write; a backup that writes nothing records nothing), and nothing
clears it: the next backup finds it, and if no snapshot has that number
(`CutOffBackups.settle`):

- by default, deletes those rows (each table read once: there is no index by version), and
  then takes the number itself; before store format 12 they stayed until a `delete` or
  `remove` collected them;
- with `--keep-cut-off` (the mods' `keepCutOffBackups`, off by default), makes them a
  partial snapshot under that number, "Partial: cut-off backup": the snapshot before it,
  with each chunk, file, timestamp table and re-saved row the backup wrote in place (a
  region file it wrote anything of loses its whole-file hash, size, time and sample), as a
  chunk range backup is built. What it had not reached is listed as before, and what it
  would have marked removed is not known, so nothing is. Its private part is the one taken
  under its number if the cut came after it (backups take the private part first), else the
  one before's. The metadata says `"partial": {"reason": "cut-off backup", "name",
  "chunks_written", "files_written", "listed_as_before_from"}`; restores refuse it unless
  `--allow-partial`, as any partial snapshot.

## Restore paths

Every restore checks the paths a snapshot names before writing anything, and refuses one
that is absolute, names a drive or has a `..` part: a store copied from someone else must
not write outside the restore's target. `restore-chunks` checks its region folder the same
way.

## Mirrors

`backup --mirror DIR` (the mods' `mirrorFolders`, through `mod-mirror` in the background
after each backup: mod-interface.md) brings a mirror of each store up to date (`MirrorSync`): `DIR/<store folder name>`, and the environment store's at
`DIR/_environments/<name>`, as in the backup folder, so the world manifest's link to its
environment store (relative to the backup folder) leads to the mirrored one. A mirror is a
store: its tables, rows and snapshot files are the store's, its `store_meta` too (the same
`store_id`) with `mirror_of` (whose mirror it is) and `mirror_state` (what the last sync to
finish reached). The private part (`private/store`) is
synced as a store of its own, with `private/snapshots`; the logs stay local.

**What a sync copies.** A store records a new `change_mark` in `store_meta` before it first
deletes or changes a row in place, or compacts (`VACUUM INTO` may number rows anew), in the
same transaction (`BackupStore.markChanged`; `recover` sets one too). A backup only adds
rows, and SQLite numbers each new row, and each row written again by `INSERT OR REPLACE`,
after the highest: while the store's mark is the one the mirror last synced at (and its
format the same), the rows numbered above the highest then are all that is new, and only
those are read and copied. Otherwise (after an edit, a compaction, a cut-off backup's rows
deleted, or a sync cut short before it recorded its state) every table is compared row by
row in key order, data included, in both: what the mirror lacks or holds otherwise is copied,
what the store no longer has deleted. That reads the whole mirror, once after each edit.

**Without the store's write lock.** The store is opened read-only: its snapshot files are
listed first, then its rows read in one read transaction (SQLite's snapshot; a new mirror is
the store copied whole by `VACUUM INTO`, which reads one too). A snapshot's rows are
committed before its files are written, so every snapshot listed has its rows in what is
read; a backup or edit meanwhile is seen by the next sync (an edit's change mark makes it
whole). A store on a network drive, which keeps the rollback journal, cannot commit while
a sync reads it: there a backup waits for a running sync.

**Order.** A folder that is not this store's mirror is refused before anything is
written. The private part first (a main snapshot names its private one), then the store:
rows copied (committed in batches), then new and changed snapshot files, payloads and
private values before the manifests that list the snapshots (each written beside its place
and moved into it; a file is the same if its size and modification time are, as a copy
takes its source's), then snapshot files the store no longer has removed (manifests first),
then rows it no longer has: cut short anywhere (a process killed), the
mirror still restores every snapshot it lists. Nothing is forced onto the disk (no fsync
beyond SQLite's own commits): after a power cut the newest copies may be lost, and the next
sync, which compares files by size and time and copies rows from what the last finished
sync recorded, puts them back. A new mirror's database is written beside its place, records
`mirror_of` and its state, and only then takes its place.

**Refused.** A mirror inside the store or the store inside it; a folder that holds other
files; a store that is not a mirror; another store's mirror. A failed sync is a warning
(the mods: a chat line, also when scheduled backups are quiet; the notification's
`mirrors` list), never a failed backup. A backup into a mirror makes it a store of its own
(`mirror_of` removed, with a warning), which its store's syncs then refuse.

**Damage on either side: the sound copy wins.** A sync only adds what the store added,
except in a whole comparison, where a row changed in place (an edit's, or damage on either
side) is copied over the mirror's only if the store's passes its check (`RowCheck`, given by
the cli layer: a chunk or file version checked as `verify --deep` checks it, by the hash
recorded when it was backed up); one that fails is reported (`storeDamaged` in the result),
and the mirror keeps its own. Rows the store lacks are deleted from the mirror, except at the
first sync after a `recover`, whose change mark is also its `recovered_mark`: then they are
rows the store lost, and the mirror keeps them.

**The daily check** (`mod-mirror --verify-every-hours`, `mirrorVerifyHours`) deep-verifies the
mirror holding its lock, then compares its snapshot files with the store's
(`MirrorSync.compareFiles`): a file both have and a sync takes as the same (size and time)
but whose bytes differ was damaged on one side. Payloads are gzip (their CRC checked to the
end) and top-level manifests JSON (parsed): if only the store's reads, it replaces the
mirror's; if only the mirror's, the store's damage is reported and the mirror keeps its copy;
if both read (a damaged note or time in a manifest, which no hash covers) or neither does,
both are left as they are and it is reported. A mirror that fails the check has its sync
state cleared, so the next sync compares it whole (with the row checks above), and the first
failing snapshot is checked in the store to say whether the store's copy is sound. Nothing
here writes the store: a store damaged where its mirror is sound is reported, and is
restored from the mirror, or replaced by it, by hand (future-work.md "Mirrors"). Comparing
every row of both by hash each day would read the whole store as well; the deep check already
shows that every snapshot the mirror lists rebuilds to what was backed up. Tests:
test_mirrors.py.

## Damaged and crafted stores

A few MB of deflate can inflate to many GB, so every stream the engine inflates has a bound,
and a stream that goes past it fails at once ("inflates to more than ... (damaged, or made to
fill the memory)") instead of when the engine runs out of memory. Where the store records a
length, that length is the bound: a file's full version its size (`files.size`, format 8 on),
a large file's part 8 MiB (`LargeFiles.PART_SIZE`), a region's timestamp table 4 KiB, an
LZ4 block 32 MiB (lz4-java's largest). Elsewhere (chunks, diffs, older rows, gzip members
together) it is `Compression.MAX_INFLATED`: a quarter of the engine's memory, at least
64 MiB, as anything larger could not be worked with anyway. Manifest payloads are read as a
stream; the engine's memory stays their bound. A manifest whose sections, or a region's
chunk keys, are not what a backup writes is refused as damaged, by snapshot number.

`tools/fuzz_store.py` makes damaged and crafted copies of a small store and runs verify
--deep, a restore and an edit on each (testing.md). Two changes it cannot catch, as nothing
records a checksum of them: a region's timestamp table, and a chunk diff's compression code
(`chunks.compression`, which says how the restore compresses the rebuilt chunk). Either
restores as changed: the same chunks, with other save times, or compressed another valid
way. A rebuilt region file is not the backed-up file byte for byte, so its whole-file hash
(`_file_xxh3`) cannot stand in.

## Restore swaps that are cut short

`complete-restore-swap` (which the mods run as a world closes, or as a helper once the
game has exited) records each step in the restore's state file before taking it, the file
flushed to disk first (`ModCommands.SwapJournal`): status `swapping`, the folders swapped
(`swap_entries`), which one (`swap_entry`) and the step (`swap_step`): delete a rollback
copy left from before, move the live folder to the rollback place, move the restored
folder into place, then carry over what persists; a world of several folders (Bukkit's)
moves every folder before carrying any over (`swap_order`: `moves_first`; a state without it
was journaled folder by folder). A world folder that is a link or junction to a folder
elsewhere is swapped where it leads, the link staying, only if the state says
`swap_through_link` (the mods' `linkedWorlds` `"on"`, which they also check before a
restore starts). Without it nothing is moved and the swap fails (`LinkedWorld`, never
waited out as a world in use): the folder the link leads to is outside the game folder,
moving it aside means deleting it once the rollback copy goes, and a link that came with a
world or pack from someone else could have chosen it. `requireStatePath` gives a path's real
place, so the check looks at the path as recorded. With `restore_through_links` (the mods'
`restoreThroughLinks`), a link or junction inside the folder restored that a `>` rule in the
shared rule file names (`world_backup_policy_file`, `environment_backup_policy_file`; never the
folder's own rules, which a world or pack from someone else brings) and that leads out of
it is restored through (`throughLinks`), as is a link inside what it leads to that a rule
names, its path being the one through the outer link (`findThroughLinks`; a rule names
everything under its path, as the backup went through): before the first step, the restored part is moved
into a session folder beside what the link leads to (`.dragonbackup-restore-sessions/dragonbackup_through_links_*`,
a rename on the same drive, a copy across drives) and a link like the live one is put in its
place in the restored folder, innermost first (`through_links_staged`), so a link's part
is prepared while the part holding it is still in the restored folder; what the link leads to then swaps as one more entry, after
the folder's own, with nothing carried over into it. These are recorded as `through_links`
(path, what it leads to, the restored part, its rollback place, the session folder) before
anything moves, so a swap run again finds them; the mods queue the session folders for
deletion like other rollback copies. A game folder swaps entry by entry (the
folder itself stays, as Windows cannot rename a folder a program works in), and an entry
may exist on one side only (`swap_entry_sides`: `both`, `live`, `restored`); what stays in
place is `swap_kept_in_place`. A state recorded before these two fields is a swap of the
whole folder, and resumes as one. At startup, before any world opens, the
mods run it again on a state still `swapping` (`BackupProcess.resumeInterruptedSwap`).
Cut short while moving folders, the swap is undone (`undoable`, `undoCutShortSwap`): the
move cut short is first settled (a copy across drives not yet renamed into place is dropped,
as its source is whole; one in place has what is left of its source deleted), then each
folder goes back (`putBack`), and the state says `swap_failed` with `swap_interrupted`, for
the mods to ask for the restore to be run again. If putting a folder back fails too (on
Windows, the game's own files in a game folder being restored cannot be moved while it
runs), the state stays `swapping`, with why in `swap_undo_failure`, and exits 1: each step
looks before it moves, so running it again finishes the undo. A mod that cannot settle it
before any world opens starts a helper that runs it once the game has exited, from a copy
of the engine beside the state file (`<state file>.helper`), and stops the game
(`BackupProcess.settleAfterExit`); the next start logs the helper's output and removes the
folder. Nothing was carried over yet, so moving
back gives exactly what was there (a folder-by-folder journal undoes only its first
folder's moves). Cut short while carrying over, every folder is in place, and the swap
goes on from that step: carrying over runs in two recorded halves (`Preserve.movePreserved`): removing restored
copies of what persists but is gone from the old folder must not run again once moving has
begun, or it would remove what was just moved. A chunk restore simply runs again: each
region file is replaced whole, and the copies of the originals already made are kept
(`ChunkRestorer.keepCopy`). If a step fails before every folder is in place, each folder
goes back (`putBack`), and the state says `swap_failed` with why; with `--defer-if-busy` on
Windows, a world swap that failed before carrying over goes back and stays `prepared`
instead (exit code 3), for the mod to try once the game lets go of the world.

## Power cuts

A store must come through a power cut whole, and keep every snapshot the engine said it
made. SQLite commits are not flushed one by one (`synchronous=NORMAL` in write-ahead-log
mode: a cut keeps the database consistent, possibly without its last commits);
`BackupStore.durable` flushes everything committed so far (a commit with `synchronous=FULL`
that counts `user_version` up, as a commit that changes nothing writes nothing and is not
flushed) before a manifest or payload is written, and again after a main manifest. Manifests, payloads and private data are written to a temporary file, flushed, renamed
over the old one, and the folder flushed (`FileOps.replaceDurably`); a new store's folders are
flushed as it is created; deleting snapshots flushes their manifests' removal before their
data goes. On macOS a flush goes through the drive's cache: SQLite's `fullfsync` and
`checkpoint_fullfsync`, and `FileChannel.force` (with Java 8 a plain fsync, which the
database flush after it carries to the disk for good, as F_FULLFSYNC empties the drive's
whole cache). A
power cut thus leaves each snapshot listed with all its data, or not listed. An edit cut
short (remove, delete) may have finished some snapshots and not others, as with a kill;
running it again finishes it. Flushing only before the files that rely on the database keeps
the cost out of a backup's many commits: a first backup of a 5.5 GB world took as long as
before (2026-11-07, 9.8 s against 8.5-10.2 s), and incremental ones 3.3-4.2 s against
3.0-3.4 s. `tools/kill_loop.py engine --power` checks it on a disk image whose power is cut.

Restores the mods swap in follow the same rule, with the cost moved to where nobody waits.
Writing a file only hands its data to the operating system, which keeps it in memory (the
page cache) and writes it to the disk in the background, usually within 5 to 30 seconds;
every program reads through that same cache, so the game sees a file just written exactly
as if it were on the disk, and a power cut is the only thing that tells the two apart. A
rename may reach the disk before the data it names. So `restore --swap-into` (a restore
made for a swap) flushes everything it wrote before it returns (`FileOps.forceTree`), while
the game still runs the world being replaced (on macOS a plain sync per file and one drive
flush at the end, which empties the drive's whole cache: a 3,370-file world took 0.16 s
instead of 19 s with a drive flush per file); the swap's moves are renames of data already
on the disk, each flushed with its folders before the next step is recorded
(`ModCommands.move`), and a swap cut short is undone or finished as above, from either side
whole. A move across drives copies, flushes the copy and renames it into place before it
deletes the source (`FileOps.copyThenDelete`): that wait falls inside the swap.

## Snapshot metadata kept for people

Besides what the engine needs, a snapshot's metadata records `source_size` (the bytes the
backup read), `initiated_by` (`{"kind": "player", "name": ..., "uuid": ...}`, or the kinds
`console`, `command` and `schedule`, from the mods; kept in the private file) and `note` (set
by `--note` or later by the `note` command, which rewrites only the manifest's main file).
`list --json` shows them with `chunk_range`.

Every manifest also says what wrote it: `dragonbackup_version` (the engine's version, from
its jar's manifest; left out when it is not run from a built jar, as in unit tests) and
`store_format`, the format it was written in, which the store's own may later be upgraded
past. Backups made by the mods also record the mod's loader, version and Minecraft version
(`dragonbackup_mod_loader`, `dragonbackup_mod_version`, `dragonbackup_mod_minecraft_version`
in the metadata). A private snapshot made by `move-private` records the version that made it.

## Validation after mod backups

`mod-backup` validates each snapshot against its source (the temporary world copy).

**Quick mode (the default):**
- Every chunk and file version written by the snapshot is read back and compared with the
  source: stored chunks and files byte for byte, diff chains through their rebuilt
  uncompressed NBT.
- Content carried over from earlier snapshots is compared through its recorded 64-bit
  hash: full chunk versions by the hash of their compressed bytes (no decompression),
  diffs by the hash of their uncompressed NBT. It was validated when it was first
  written, and `verify --deep` re-checks stored data.

**Full mode (`--full-validate`):** rebuilds everything.

[validation.md](validation.md#how-the-checks-relate) explains how this relates to
verify-on-write and `verify --deep`.

## Tests

- `cd core && ./gradlew test` runs the unit tests:
  - XXH32/XXH64/XXH3 against vectors generated with Python's xxhash;
  - ignore patterns against pathspec;
  - NBT round trips, msgpack encodings and real LZ4 chunks;
  - diffs of every chunk pair, chunk and NBT file in `tests/fixtures/corpus` and of
    hand-built cases, the palette codec, and the stored layouts (`DiffTest`,
    `StoreFormatsTest`);
  - the mods' shared code (`../mod-common`, compiled into the test sources), which needs
    no Minecraft classes: permission levels, `dragonbackup-ops.json`, `/dragonbackup op`
    and `deop`, chunk range limits and notification recipients (`DragonBackupPermissionsTest`),
    and the chunk range copy (`ChunkCopierTest`).
- `tests/ci` runs the command-line tool on worlds built from the corpus (see
  [testing.md](testing.md)).
- `python3 tools/run_series.py --preset lotr-1710` times a large series.
