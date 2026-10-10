# Java engine

The backup engine exists in two implementations that share one store format:

- **Java** (`core/`): the engine the mods use. It is compiled for Java 8, so it runs with
  the game's own Java on every supported Minecraft version.
- **Python** (`src/dragonbackup`): the original implementation. It stays as the reference
  engine and as test tooling.

Each can read, restore and verify stores written by the other.

## Command-line use

The command-line tool is described by itself (`help`, `help COMMAND`; the text is
`core/src/main/resources/dragonbackup/cli-help.txt`) and in the
[command-line guide](command-line.md), which also covers `import`. To build and run it
from this repository:

```bash
(cd core && ./gradlew cliJar)            # builds core/build/libs/dragonbackup-cli.jar
core/dragonbackup --store ./store list   # runs it
```

The Python engine (`python -m dragonbackup`) has the same commands except `import`. The
commands the mods run (`mod-backup` and others) are in [mod-interface.md](mod-interface.md).
`--threads N` sets the worker threads; the default is the core count, up to 8, and the
mods pass their `backupThreads` setting.

## How the mods run it

The CLI jar is embedded in each mod jar as `dragonbackup/dragonbackup-cli.jar`; the mod builds
produce it automatically.

1. On first use, `EmbeddedEngine` extracts the jar to `config/dragonbackup/cli/`. The file
   name includes a checksum, so a mod update extracts the new engine next to the old one.
2. The mod runs it with the game's Java: `java -jar dragonbackup-cli-<crc>.jar <command> ...`.

Running the engine in a separate process keeps its classes and its SQLite native library
out of the game, and a failing backup cannot affect the server. The mods' arguments,
progress files and notification files are unchanged from the Python engine.

`backupEngine` in `config/dragonbackup/dragonbackup.json` selects the engine:
- `"java"` (the default).
- `"python"`: uses the existing Python settings (`pythonExecutable`, `pythonPath`, ...).

## Compatibility with the Python engine

For the same input, both engines write:
- the same diffs, byte for byte (msgpack payloads);
- the same full versions;
- the same hashes;
- manifests that reference the same versions.

`tools/java_parity.py` checks all of this. The Java engine differs in four ways:

- **Region-file hash.** The whole-file hash used to skip unchanged region files is XXH3
  (`_file_xxh3`) rather than BLAKE3 (`_file_hash`). Each engine ignores the other's key.
  The only effect is that the first backup after switching engines re-reads every region.
- **LZ4 chunk compression.** The Java engine reproduces lz4-java's pure-Java compressor,
  which Minecraft servers use, so LZ4 chunks rebuilt from diffs get their original
  compressed bytes back. The Python engine uses the LZ4 C library, which makes different
  choices for some chunks. See [validation.md](validation.md#compressed-bytes).
- **Unknown chunk compression.** Chunks with compression types outside 1–4, such as 1.15+
  external `.mcc` chunks, are stored as-is. The Python engine records the whole region as
  an error.
- **Payload JSON.** Manifest payload JSON is written compactly, which saves a little space.
- **Chunk range backups** (below) are made by the Java engine only. The Python engine
  reads and restores them like any other snapshot.

Mixing engines on one store works, but there is no reason to do it.

## Speed

Measured on the LOTR series: 7 snapshots of a 5.5 GB modded 1.7.10 world with 1.18
million chunks, on a 12-core Apple M-series Mac with JDK 21, one run at a time (store
format 5, 2026-10-04). Every engine and thread count stores exactly the same data.

| | Python | Java, 1 thread | 2 | 4 | 8 |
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
- **Incremental backups** are 2.5× faster than Python on one thread. Only chunks in
  changed region files whose bytes changed are decompressed and diffed. Beyond about 4
  threads the fixed per-backup work dominates: reading and hashing every region file, and
  the single writer. That is why the mods default to half the CPU cores.
- **Restores** spend most of their time recompressing chunks rebuilt from diffs. That
  uses zlib level 6, as Minecraft does, so restored chunks get their original bytes back.
- **Deep verification** hashes full chunk versions as stored and rebuilds only diffs.

The work is split by region file. Each worker reads the store through its own SQLite
connection, and a single writer thread records results in a fixed order. Snapshots
therefore come out identical whatever the thread count.

## Store page size

New stores (from either engine) use 64 KiB SQLite pages instead of SQLite's default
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

Two changes, made in both engines. A format 2 store is upgraded in place the first time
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
diff. Both engines therefore compress diffs with one built-in 32 KiB dictionary,
`src/dragonbackup/data/diff-dictionary-1.bin`, which the Java build bundles into the jar.
It was trained on diffs from 18 series covering Alpha to 1.21.11, modded and vanilla, by
`tools/build_diff_dictionary.py`. About half of it is readable text, for example:
- op paths: `Level.LastUpdate`, `Level.Entities`, `sections[Y=-3].block_states.palette[5]`;
- entity data: `generic.maxHealth`, `generic.movementSpeed`, `UUIDMost`, `HurtByTimestamp`;
- block palettes: `minecraft:deepslate_redstone_ore`, `minecraft:lava`, `waterlogged`, `east`.

Diffs also name their base by version only (`:5`). Format 2 repeated the region and chunk
(`region/r.-1.0.mca:26,6:5`), which the row already records.

A diff is stored as `0x01`, the dictionary id (LEB128) and a raw deflate stream; format 2
diffs (zlib streams, which never start with `0x01`) stay readable. Shipped dictionaries
never change, and a test pins their hashes: a better dictionary would be added under the
next id, and both engines would keep reading the old one. Raw deflate has no checksum of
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
  than zlib with a dictionary, and it would need a native library in the mods and an extra
  Python package.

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

Two changes, made in both engines; a format 3 store is upgraded in place like format 2
was (older diffs and manifests stay readable).

### Compact diff layout and dictionary 2

The operations in a diff are unchanged; only their encoding is smaller. A diff is
`[base, ops]` (the base version as an integer), and each operation is
`[shared, code, piece, ..., value]`: the path is cut into pieces before each `.` and `[`,
an operation lists only the pieces after those it shares with the previous operation's
path, `[N]` pieces are integers, and the operation is a number instead of a name. Sparse
array patches (mostly light arrays) store index gaps and, for byte arrays, the new values
as one byte string. `dragonbackup.chunk_diff` and `DiffCodec` describe the layout exactly;
both engines write the same bytes, which the parity tests check. These diffs are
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

Two changes, made in both engines; format 4 stores are upgraded in place (older data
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
compound before 1.18 (`volatile_fields.py` and `VolatileFields.java` describe the
layout).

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

Files of 64 MiB or more are stored in parts, in both engines; format 5 stores are upgraded
in place. Before, such a file was read into memory whole, which needs as much memory as
the file per backup thread, and from 2 GiB (Java's array limit) or about 1 GB (SQLite's
default blob limit) it could not be backed up at all. Such files are rarely part of a
world, but environments often hold one, such as an old world archive left in the server
folder.

- A large file is read in 8 MiB parts (the last one shorter). Each part is stored once in
  table `file_parts` under a 16-byte key: its XXH3-64 then its XXH64, big-endian. The
  file's row in `files` has `parts = 1` and holds the parts' keys in order; its content
  hash is the XXH3-64 of those keys. A changed byte stores one new part, and an unchanged
  file stores nothing (`large_files.py`, `LargeFiles.java`).
- Restores, validation, `verify --deep` and the import restore check read the parts one
  at a time and check each against its key. NBT diffs are not made for these files.
- The Java engine hashes such a file in its worker thread to tell whether it changed and
  reads it again to store it, so no thread holds more than one part.
- Each large file backed up gets a warning with its size, since one in an environment is
  usually an archive that an ignore rule could leave out.

## Store format 7

A backslash in a file or folder name is kept as part of the name, in both engines; format 6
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
  (`PortableNames`, `windows_name_problem`). Without this, a ':' in a name would have
  written an NTFS alternate data stream of another file.

Environment backups also store region files with chunk-level storage now, as world
backups do (before, a world left in a server folder was stored as ordinary files, so each
changed region file was stored whole again). `restore-files` restores matching region
files too, rebuilt whole.

## Store format 8

Files other than region files used to be stored whole and uncompressed each time they
changed. Five changes, in both engines (`file_encoding.py`, `FileEncoding.java`,
`large_files.py`, `LargeFiles.java`); format 7 stores are upgraded in place (older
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
  too: the Java engine decides this in its single writer thread, in the snapshot's file
  order, as the Python engine does.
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

Every reader goes through one function that undoes this (`FileStoreV2.get`,
`BackupStore.getFile`), so restores, validation, `verify --deep`, NBT diff bases and
`restore-files` see the file's bytes. A reference whose target is missing counts as a
missing version, and a damaged deflate stream as damaged data.

### Effect

Format 7 against format 8, Java engine, `tools/bench.py` (the Python engine stores the same
amounts). The environment series replays 45 snapshots of a modded 1.7.10 server folder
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
15.6 MB (Java; Python 7.3 MB instead of 16.4 MB). Restoring and deep-verifying the last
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
CPU time did not change. The Python engine stores the same amounts.

Backup, validation and restore times did not change measurably. The two versions ran twice
in turn, once each first. Which version ran first mattered more than the format: in each
round the second one used 0–22% less engine CPU time on the worlds. Across both rounds:

- **Worlds:** no slowdown.
- **Server folder:** backups took 1–3% more CPU time in both rounds, from compressing
  changed text files.
- **Restores and validation:** the same, within 0.1 s.
- **Python engine:** the same, within ±10%.

Ten alternating restores of the vanilla 1.14.1 store also took the same CPU time (7.4 s)
with either version.

What this means for removing backups later: a stored version can be the target of
references from other paths and snapshots. Deleting one needs a lookup of the versions that
refer to it (by its content hash, which the same index answers) and either keeping it or
moving its data to one of them. That is a few index lookups per deleted version, not a scan
of the store.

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

## Restore paths

Every restore checks the paths a snapshot names before writing anything, and refuses one
that is absolute, names a drive or has a `..` part: a store copied from someone else must
not write outside the restore's target. `restore-chunks` checks its region folder the same
way. Both engines do this.

## Snapshot metadata kept for people

Besides what the engine needs, a snapshot's metadata records `source_size` (the bytes the
backup read), `initiated_by` (`{"kind": "player", "name": ..., "uuid": ...}`, or the kinds
`console`, `command` and `schedule`, from the mods) and `note` (set by `--note` or later by
the `note` command, which rewrites only the manifest's main file). `list --json` shows them
with `chunk_range`.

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

**Full mode (`--full-validate`):** rebuilds everything, as the Python engine does.

[validation.md](validation.md#how-the-checks-relate) explains how this relates to
verify-on-write and `verify --deep`.

## Tests

- `cd core && ./gradlew test` runs the unit tests:
  - XXH32/XXH64/XXH3 against vectors generated with Python's xxhash;
  - ignore patterns against pathspec;
  - NBT round trips, msgpack encodings and real LZ4 chunks;
  - the mods' shared code (`../mod-common`, compiled into the test sources), which needs
    no Minecraft classes: permission levels, `dragonbackup-ops.json`, `/dragonbackup op`
    and `deop`, chunk range limits and notification recipients (`DragonBackupPermissionsTest`),
    and the chunk range copy (`ChunkCopierTest`).
- `python3 tools/java_parity.py [versions...]` backs up every generated series with both
  engines, compares the stores row by row, and cross-restores. Presets for the large
  sample series: `--preset lotr-1710` and `--preset the-1710-pack`.
- `python3 tools/run_series.py --preset lotr-1710 --engine java` times a large series.
- The end-to-end tests (`tests/server`, `tests/singleplayer`) use the Java engine by
  default. Set `DRAGONBACKUP_TEST_ENGINE=python` to run them with the Python engine.
