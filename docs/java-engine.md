# The engine

The backup engine (`core/`) does every backup, restore, check and edit. It is the
command-line tool, and every mod and the Bukkit plugin embed it and run it as a separate
process. This page is for developers: how the engine stores worlds and game folders and
why, as it works now. The commands themselves are in [command-line.md](command-line.md),
how the mods call it in [mod-interface.md](mod-interface.md), and how backups are checked in
[validation.md](validation.md).

The engine is Java compiled for Java 8, so it runs on the game's own Java on every
supported Minecraft version. Its only library is SQLite's JDBC driver.

## Building and running

```bash
(cd core && ./gradlew cliJar)            # builds core/build/libs/dragonbackup-cli.jar
core/dragonbackup --store ./store list   # runs it
(cd core && ./gradlew test)              # unit tests (see Tests below)
```

`--threads N` sets the worker threads (default: the core count, at most 8). The mods pass
their `backupThreads` setting to backups and `restoreThreads` to restores.
`--priority below-normal` or `lowest` lowers the priority of the engine's threads, which
all take the priority of the thread that starts them. Java thread priorities count only on
Windows; on Linux and macOS the mods start the engine under `nice` instead
([mod-interface.md](mod-interface.md#starting-the-engine)).

## Code map

Each class in one line, by package (`core/src/main/java/io/github/dcc5480/dragonbackup/core/`).
The sections below describe what they do together.

| Package | Classes |
|---|---|
| `cli` | `Main` parses the command line and runs each command; `Help` prints the help pages (`cli-help.txt`); `ModCommands` holds the commands the mods run (`mod-backup`, `restore` for a swap, `complete-restore-swap`, ...); `AddedSize` adds up how much a snapshot added to both sections of its store; `ImportCommand`, `ImportSources` and `SourceTimes` are `import` (sources, downloads and archives, ordering by save time); `Orphans` is the queue of temporary copies to delete (`orphaned-data.json`); `ProgressReporter` writes the progress file the mods read; `TerminalProgress` draws the progress line in a terminal. |
| `snapshot` | `SnapshotCreator` makes a snapshot; `SourceScan` lists what a backup reads; `ScanPolicy` compiles the rules, each line an `IgnorePattern`; `CopyIndex` is the copy index; `Chains` rebuilds versions through their diffs; `ChunkFinisher` turns stored chunks back into region-file entries; `VolatileFields` handles re-saved chunks; `LargeFiles` stores files of 64 MiB or more in parts; `JarWriter` stores jars by entries; `ChunkRange` is a chunk range; `CutOffBackups` settles backups cut off; `Manifests` reads and writes snapshot manifests; `Validator` checks a snapshot against its source; `Verifier` checks a store on its own; `Restorer` restores a snapshot; `KeptFiles` finds what a world restore need not write and moves it at the swap; `ChunkRestorer` restores chunks into a live world; `Preserve` carries what persists into a restored folder. |
| `store` | `BackupStore` is the database; `FileEncoding` the ways a file version is kept; `ByteDiff`, `JarLayout` and `JarGroups` are jars by entries; `PrivateData` is the private section; `PortableNames` checks names for Windows; `MirrorSync` syncs mirrors; `StoreRecovery` is `recover`; `StoreSize` measures a store. |
| `diff` | `DiffEngine` computes NBT diffs and `DiffApply` applies them; `ChunkDiffs` makes chunk and NBT file diffs and checks each by replaying it; `Diff` and `Op` are a diff and one operation; `Level2` is the block palette canonicalization; `DiffCodec`, `DiffDictionaries` and `MsgPack` encode diffs; `PyRepr` gives a float the text form the diff engine matches values by (see [chunk_diff.md](chunk_diff.md)). |
| `edit` | `StoreEditor` is `remove`; `SnapshotDeleter` is `delete`; `StoreRewriter` is `rewrite`; `StoreSearch` and `ZipEntries` are `find` (and `rewrite`'s search); `Replacement` is what `rewrite` replaces a UUID with; `SectionMover` moves paths between the sections; `PayloadEdits` rewrites payloads in a safe order; `Collector` deletes versions no snapshot names; `LongSet` is its compact set; `EditFinish` erases and compacts at the end of an edit; `EditProgress` is an edit's progress. |
| `io` | `RegionFile` reads region files and `RegionWriter` writes them; `Compression` reproduces Minecraft's compressed bytes; `Lz4Block` is lz4-java's LZ4 stream format; `zlib/` holds `ExactDeflate`, a pure-Java deflate that writes standard zlib's bytes (`Deflate`, `Tree`, `StaticTree` and `ZStream` are from JZlib), and `DeflateSpeed`, which measures it. |
| `nbt` | `Nbt` reads and writes NBT byte for byte; `NbtList`, `RawString` and `UntypedInt` are the values that need more than a Java type to write back exactly; `NbtCopy` copies trees. |
| `hash` | `XXHash`: XXH32, XXH64 and XXH3-64 in pure Java. |
| `util` | `FileOps` (reads with retries, durable writes, links, copies, moves); `FileAttrs` (the extended attributes kept); `Json` (manifests); `ChunkMap` (a region's manifest entry, held compactly); `Log` (the store's log); `SpaceGuard` (the space a backup leaves free); `DiskFull` (says when an error means the disk is full); `Version`. |

## Threads

Every pool is the size `--threads` gives unless said otherwise, and its threads are daemon
threads, so a command that ends ends them.

| Thread | What it does |
|---|---|
| the command's own | Runs the command. In a backup it is the **single writer**: it takes the workers' results in a fixed order (region files, then files, as listed) and writes them to the database, so a snapshot comes out the same whatever the thread count. |
| `dragonbackup-worker` | A backup's workers: each reads one region file or file, hashes it, and where it changed decompresses and diffs it, with its own read connection to the store. |
| `DragonBackup-JarGroups` | Compresses groups of jar entries while the workers go on; at most threads + 1 groups wait ([Jars](#jars)). |
| `dragonbackup-validate` | The check after a backup, and `validate`. |
| `dragonbackup-restore` | A restore: each region file or file is rebuilt and written by one thread. |
| `dragonbackup-verify` | `verify --deep`. |
| `dragonbackup-find` | `find` and `rewrite`'s search: as many as `--threads` allows and the heap holds (24 MiB each after 32 MiB). |
| `dragonbackup-download` | `import`: one thread downloads the next source while the current one is backed up. |
| `DragonBackup-CompactWatcher` | Reports the new file's size every 250 ms while an edit compacts the store. |

The mods' own threads are in [mod-architecture.md](mod-architecture.md#threads); both, and
how each command's work passes between them, are drawn in [code flows](code-flows.md).

## The store

A store is a folder: the database `store.db`, the snapshots' manifests in `snapshots/`, and
`private/` (layout: [files.md](files.md#inside-a-store)). The database holds every stored
version:

| Table | Holds |
|---|---|
| `regions` | Each region file path, by number. |
| `chunks` | Chunk versions: region, coordinates, version, whether it is a diff, the data, `content_hash` (of a diff's rebuilt NBT), `blob_hash` (of a full version's compressed bytes) and `compression` (how a restore compresses a diff's chunk). |
| `files` | File versions: path, version, whether it is a diff, the data, `content_hash`, `parts`, `encoding` (how the data is kept) and `size`. |
| `file_parts` | Parts of files of 64 MiB or more, each once, by hash. |
| `jar_groups` | Jar entries, in groups of about 4 MiB. |
| `region_timestamps` | Each region file's timestamp table, per version. |
| `chunk_volatile` | The save time and inhabited time of re-saved chunks, per region and snapshot. |
| `store_meta` | Settings and state: the format, the store's identity, the next snapshot number, a backup being written, mirror state. |

A version is numbered by the snapshot that stored it. A snapshot names, for each chunk and
file, the version it holds; an unchanged chunk names the version an earlier snapshot
stored.

Each column, the format it came with and every store_meta key: [the store layout](store-layout.md).

### Page size

New stores use 64 KiB SQLite pages instead of SQLite's default 4 KiB. Most stored chunks
are a few KiB, and with 4 KiB pages many of them straddle pages and leave them part
empty. Chunk rows are appended in rowid order, so large pages pack them densely; only the
small primary-key index takes scattered inserts. The cost is about 0.5 MB once per store.
A store's page size is fixed when it is created. The private section uses 4 KiB pages
(`BackupStore.PRIVATE_PAGE_SIZE`): it holds files, and with 64 KiB pages its empty tables
alone took 1.2 MB. Measurements: [Page size](#page-size-measured).

### Format and upgrades

The store format is 13 (`BackupStore.STORE_FORMAT_VERSION`); `--version` prints it.

- A store written in a newer format is refused, with a message to update Dragon Backup.
- A store created before format 9 is refused (`BackupStore.OLDEST_FORMAT`, by its
  `created_format_version`): restore from it with the version that made it, or rebuild it
  with `tools/rebuild_store.py --source-cli <an earlier CLI jar>`.
- A database with no format and no rows is read as the empty store it is: a command cut
  short had only begun to make it (the tables are made one by one, the format last).
- Stores created at format 9 or later are upgraded in place the first time a backup or an
  edit writes to them. What they already hold stays as it is and readable.
- Commands that only read (`BackupStore.openReadOnly`) never upgrade a store: they open it
  read-only, and temporary tables and views stand in for the tables and columns an older
  format lacks.

A new format number makes older engines refuse a store they would restore wrongly
(without its private section, its links, its times or its jars).

### Identity and the write lock

Each store records a random identity in `store_meta` (`store_id`) when it is made or first
written to. A private section takes its store's when first opened through
`PrivateData.open` or `openReadOnly`, which every reader and writer uses, and one with
another identity is refused: otherwise a store made again beside an old `private/` folder
would take the old private snapshots for ones a failed backup left.

A backup and an edit never run at once: both take the store's write lock (`write.lock` in the
store folder). A backup waits for an edit to finish; an edit refuses to start while a backup
runs, as it may delete a version the backup is diffing against. `note` takes the lock as an
edit does, as an edit may be writing the same manifest or deleting its snapshot. A backup has
the store open before it takes the lock, so once it has the lock it opens the database again
and reads the list of regions anew (`BackupStore.openAfresh`): the edit it waited for may have
put a compacted database in the old one's place, or removed regions. The lock is Java's
byte-range lock, or where that is refused (macOS's SMB client) SQLite's lock on the same file.
A backup that has to wait says so.

Restores take no lock on the store, which they only read. Run while a delete erases their
snapshot, they fail on what is missing, as a restore of an incomplete snapshot does, and set
aside what they wrote.

### Worlds that are open

Commands that people run on a world folder look whether the game has it open (`OpenWorld`).
Restores (`restore`, `restore-files`, `restore-chunks` except with `--dry-run`) refuse the
folder of an open world, or one that holds an open world (a server folder, or `saves/` in a
game folder); `backup` prints a note, or a warning if the world was opened meanwhile. Two locks
tell:

- `session.lock` in the world, which Minecraft keeps locked from 1.16 on;
- `session.lock` in the mod's settings folder (`config/dragonbackup/`, or `plugins/DragonBackup/`),
  which the mod keeps locked while a world is open and which lists that world's folders
  (`WorldOpenLock` in mod-common). It is for Minecraft before 1.16, whose own `session.lock`
  holds only a time. The locked byte is far past the end of the file, as Windows lets nobody
  read a locked one. No backup or copy takes a file of this name.

The system releases both when the process ends, so a crash leaves nothing behind. A file that
cannot be locked (a drive without locks) counts as not locked. While it writes, a restore holds
the world's own `session.lock`, so that Minecraft 1.16 and later do not open the world, and a
lock in the system's temporary folder named after the output folder, so that a second restore
into that folder is refused. The restores the mods run (`--swap-into`) write into a folder of
their own and wait for the world to close before the swap, so none of this applies to them.

### Stores on network drives

SQLite's write-ahead log keeps an index in memory shared through a file beside the
database, which a network filesystem cannot share. A store whose folder is on SMB, NFS,
sshfs or another network filesystem (`FileOps.onNetworkFilesystem`: the filesystem's type;
on Windows a `\\server` path) uses the rollback journal instead (`journal_mode=DELETE`)
with every commit flushed (`synchronous=FULL`, which that journal needs to survive a power
cut). Linux's SMB client still refuses SQLite's locks (it passes them to the server as SMB
locks, which do not behave as SQLite needs): opening the store fails with "database is
locked", and the error says what to do (keep the store local, or mount the share with
`nobrl`, which keeps locks on that computer).

### Power cuts

A store must come through a power cut whole, and keep every snapshot the engine said it
made.

- SQLite commits are not flushed one by one (`synchronous=NORMAL` in write-ahead-log mode:
  a cut keeps the database consistent, possibly without its last commits).
  `BackupStore.durable` flushes everything committed so far before a manifest or payload
  is written, and again after a main manifest. It commits with `synchronous=FULL` and
  counts `user_version` up, as a commit that changes nothing writes nothing and is not
  flushed.
- Manifests, payloads and private data are written to a temporary file, flushed, renamed
  over the old one, and the folder flushed (`FileOps.replaceDurably`). A new store's
  folders are flushed as it is created. Deleting snapshots flushes the record that the store
  no longer holds them before their manifests go, and their manifests' removal before their
  data goes.
- On macOS a flush goes through the drive's cache: SQLite's `fullfsync` and
  `checkpoint_fullfsync`, and `FileChannel.force` (with Java 8 a plain fsync, which the
  database flush after it carries to the disk for good, as F_FULLFSYNC empties the
  drive's whole cache).

A power cut thus leaves each snapshot listed with all its data, or not listed. An edit cut
short (`remove`, `delete`) may have finished some snapshots and not others, as with a kill;
running it again finishes it. Flushing only before the files that rely on the database
keeps the cost out of a backup's many commits: a first backup of a 5.5 GB world took as
long as without it (9.8 s against 8.5-10.2 s), and incremental ones 3.3-4.2 s against
3.0-3.4 s. `tools/kill_loop.py engine --power` checks it on a disk image whose power is
cut.

Restores the mods swap in follow the same rule, with the cost moved to where nobody waits.
Writing a file only hands its data to the operating system, which writes it to the disk in
the background, usually within 5 to 30 seconds; every program reads through the same
cache, so only a power cut tells the two apart. A rename may reach the disk before the data
it names. So `restore --swap-into` (a restore made for a swap) flushes everything it wrote
before it returns (`FileOps.forceTree`), while the game still runs the world being
replaced. On macOS that is a plain sync per file and one drive flush at the end: a
3,370-file world took 0.16 s instead of 19 s with a drive flush per file. The swap's moves
are renames of data already on the disk, each flushed with its folders before the next
step is recorded (`ModCommands.move`). A move across drives copies, flushes the copy and
renames it into place before it deletes the source (`FileOps.copyThenDelete`).

## Snapshots

A snapshot is a manifest in `snapshots/`: `<time>_<number>.json`, the snapshot's metadata
and statistics, and a payload, `payloads/<...>.payload.json.gz`, which lists every region
file (each chunk's version) and file (its version) the snapshot holds (`Manifests`).

- **Payload deltas.** A payload may be a delta against the most recent full payload: only
  the entries that differ from it, with `null` for removed ones. A delta always names a
  full payload, never another delta, so a lost payload file affects only the snapshots
  that share its base. A delta is written while it stays under half the size of the full
  payload; otherwise the payload is full and becomes the new base. A snapshot identical to
  the previous one (an idle world, or duplicate copies imported in a row) writes no payload
  at all: its `payload_file` names the previous snapshot's.
- **Keys.** Paths are stored with `/` between folders. A backslash separates folders only
  on Windows, where it cannot be part of a name (`BackupStore.normalizeKey`); elsewhere it
  is part of the name, as in a folder `world\Mod statistics\` that some mods create on
  Linux servers. Manifests say `"keys_exact": true`. On Windows, a name with a backslash
  from a Linux or macOS store is restored as folders (what the mod that wrote it meant),
  and later backups store it under that path.
- **Region entries.** A region file's entry maps `"x,z"` to each chunk's version and holds
  the whole-file hash (`_file_xxh3`), size, modification time (`_mtime`) and sample
  (`_sample`) that let the next backup skip it, and the markers described below (`_vol`,
  `_ext`, `_rows`, `_reread`, `_read_in`). In memory an entry is a `ChunkMap`: a manifest
  has one value per chunk of the world, and as ordinary maps of strings they took about
  150 bytes each, here 10.
- **File entries.** `{"ref": version, "mtime": time}`, plus `"attrs"`, `"sample"`,
  `"reread"`, `"read_in"`, `"read_always"` where they apply.
- **`empty_dirs`** lists the folders with nothing backed up in them (empty, or holding
  only what the rules leave out), so a restore makes them again. Each section lists its own,
  and a chunk range backup keeps the previous snapshot's list. A folder the rules leave
  out is never listed.

### Private data out of the manifests

A manifest holds no absolute path. The folders a snapshot came from, the stores it links
to, the rule files it used, who asked for the backup, its symbolic links and, for an
import, where it came from (perhaps a download link) are in
`<store>/private/snapshots/<manifest name>` (`PrivateData`). The engine reads them back
with the manifest, so nothing changes for the store's owner. The store's log and the mods'
status files are in `<store>/private/logs/`.

A link to another store in the same backup folder (a world store's game folder store,
`_gamefolders/<name>`) is also kept in the manifest, relative to that folder. When the
recorded path holds no store (the backups were moved, or copied without `private/`), the
relative link is used, and the next change to the manifest records the new path. So a
store copied without `private/` holds no paths, names or links of this computer, and still
restores, linked game folder included. It still holds the world itself
([what-is-backed-up.md](what-is-backed-up.md#sharing-backups)).

### Metadata kept for people

Besides what the engine needs, a snapshot's metadata records `source_size` (the bytes the
backup read), `initiated_by` (`{"kind": "player", "name": ..., "uuid": ...}`, or the kinds
`console`, `command` and `schedule`, from the mods; kept in the private file) and `note`
(set by `--note`, or later by the `note` command, which rewrites only the manifest's main
file). `list --json` shows them with `chunk_range`.

Every manifest also says what wrote it: `dragonbackup_version` (the engine's version, from
its jar's manifest; left out when not run from a built jar, as in unit tests) and
`store_format`, the format it was written in, which the store's own may later pass.
Backups made by the mods also record the mod's loader, version and Minecraft version
(`dragonbackup_mod_loader`, `dragonbackup_mod_version`,
`dragonbackup_mod_minecraft_version`). A private snapshot made by `move-private` records
the version that made it.

### Edits

A manifest may list changes made to its snapshot after it was taken, by the store editing
commands: `"edits": [{"at": time, "action": ..., "note": text}]`. `"removed"` (`remove`)
adds `"paths_removed"`, how many files and region files the snapshot lost, but not their
names, which may be what was private. `"rewritten"` (`rewrite`) adds `"files": [path, ...]`
and `"chunks": {region: ["x,z", ...]}`, the changed versions the snapshot names (renamed
files under their new names); validating such a snapshot against the world it came from
leaves those out and counts them as edited. `"moved"` records a move between the sections
(`"to"`, and `"from"` on the other section).

## Backing up

A backup (`SnapshotCreator`) scans the source once (`SourceScan`), applying the rules
(`ScanPolicy`, [what-is-backed-up.md](what-is-backed-up.md)), and splits what it found into
the private section and the rest (`SourceScan.split`). It takes the private section first, then
the rest. Workers handle each region file and file; the writer stores the results and the
payload, then the manifest.

### Region files and chunks

A region file (`.mca` Anvil, `.mcr` McRegion: `RegionFile`) is a 4 KiB table of chunk
locations, a 4 KiB table of save times, then the chunks, each a length, a compression type
(1 gzip, 2 zlib, 3 none, 4 LZ4) and the compressed NBT.

- **Chunks are identified by their compressed bytes.** Full chunk versions are stored
  exactly as the region file holds them, with the hash of those bytes (`blob_hash`). A
  backup therefore never decompresses a new chunk, and recognizes a chunk whose bytes did
  not change without decompressing it either. Only chunks whose bytes changed are
  decompressed: they count as unchanged if their NBT matches the previous version (after a
  recompression, say), and otherwise are stored as diffs, when a diff is small enough
  ([Diff threshold](#diff-threshold)). Diffs keep the hash of the NBT they rebuild
  (`content_hash`), as they are decompressed anyway and a restore recompresses them.
- **The whole-file hash** (XXH3-64 of the region file, `_file_xxh3`) skips a region file
  that did not change, and [Files not read again](#files-not-read-again) skips reading it
  at all.
- **Compression of diffs.** `chunks.compression` holds, for each diff row, what a restore
  compresses the rebuilt chunk with: the type (1 to 4), `Compression.LZ4_NATIVE` (260) for
  LZ4 as lz4-java's native library writes it, where 4 is its Java compressor's, or
  `Compression.ZLIB_JVM` ([Exact rebuilds](#exact-rebuilds)). So a chunk saved with
  another compression than its previous version (the server switched
  `region-file-compression`) is still a diff. Full versions keep their bytes, so need none.
- **Oversized chunks.** A chunk too large for its region file lives in `c.<x>.<z>.mcc`
  beside it, and its region entry holds only its compression byte with the `0x80` bit.
  Backups store such a chunk like any other (the entry's compression type with the `.mcc`
  file's contents), so it is diffed when it changes, and list it in the region's `"_ext"`
  entry; restores write the region entry and the `.mcc` file back (`ChunkFinisher`). A
  `.mcc` file whose region entry does not point to it is kept as an ordinary file.
  Forge for 1.7.10-1.12.2 has another way: a chunk over 255 sectors (about 1 MB) stays in the
  region file, whose table can only say 255, and its size is read from the chunk's own header.
  Such a chunk is read by that size and written back the same way (`RegionWriter`).
- **A region file that reads but is not valid** (a chunk that runs past the end of the file, or
  has no length, as zeros left by a crash) is backed up whole as an ordinary file, with a
  warning, so its exact bytes come back. Chat names it too, unless the snapshot before had it
  damaged already. `restore-chunks` cannot take single chunks from such a
  file: it says so and changes nothing.
- **Timestamps.** Each region file's timestamp table is stored per version in
  `region_timestamps`, so a restored region file has its save times back.

### Chunks saved again without changes

Minecraft rewrites a chunk's `LastUpdate` (the game time of the save) every time it saves
it, and `InhabitedTime` grows while players are near, even if nothing else in the chunk
changed. Such a chunk keeps referring to its stored version, and the two values go into one
row per region and snapshot (table `chunk_volatile`: varint-coded, about 6 bytes per chunk,
checksummed). The region's entry maps each such chunk to its row, `"_vol": {"x,z":
snapshot}`; a chunk whose values did not change since keeps the previous snapshot's row. A
restore, `restore-chunks` and validation write the values back into the rebuilt chunk; both
fields are fixed-width longs, so it is byte for byte the chunk that was saved, compressed
again like the version it is patched onto. `verify` checks that every row a snapshot needs
is present and intact.

A backup recognizes these chunks without rebuilding the stored version: it takes the
stored version's two values from the diffs that set them (or from its full version),
writes them into the new chunk, and requires the result to hash exactly to the stored
version. The fields are read from the chunk's top-level compound, or its `Level` compound
before 1.18 (`VolatileFields`). Without this, each such chunk cost a diff of a few bytes
plus a database row of about 45 bytes.

### Chunk diffs

A changed chunk is diffed as NBT after `Level2` canonicalizes its block and biome palettes
([chunk_diff.md](chunk_diff.md)). Every diff is checked when it is made: `ChunkDiffs`
replays it exactly as a restore will and keeps it only if it rebuilds the new version byte
for byte. Otherwise the chunk is stored whole.

**Chains.** A diff's base is chosen so a restore applies few diffs: diff number n, counted
from the last full version, is based on diff number n - lowbit(n) (`Chains.jumpBase`), so
rebuilding version n applies at most log2(n) diffs. Chunks, NBT files and jar entries use
these jump chains.

**Encoding.** A diff is `[base, ops]` (the base version as an integer), and each operation
is `[shared, code, piece, ..., value]`: the path is cut into pieces before each `.` and
`[`, an operation lists only the pieces after those it shares with the previous
operation's path, `[N]` pieces are integers, and the operation is a number. Sparse array
patches (mostly light arrays) store index gaps and, for byte arrays, the new values as one
byte string (`DiffCodec` describes the layout exactly). The msgpack (`MsgPack`) is stored
as `0x02`, the dictionary id (LEB128) and a raw deflate stream.

### Diff dictionary

Diffs are small (often under 200 bytes of msgpack) and repeat the same keys, NBT paths, tag
names and block names from chunk to chunk, which zlib cannot exploit within one diff. So
diffs are compressed with a built-in 32 KiB dictionary,
`core/src/main/resources/dragonbackup/diff-dictionary-2.bin`, trained on diffs in this
layout from 20 worlds, vanilla and modded, Alpha to 26.3. It was trained only on worlds
made for this project: the generated test series (`tools/harness/generate_series.py`) and
the project authors' own worlds. A dictionary keeps verbatim pieces of what it was trained
on and ships in every jar, so a future dictionary must come from the same kind of data.

A shipped dictionary never changes, and a test pins its hash: a better one would be added
under the next id, and the engine would keep reading the old one. Raw deflate has no
checksum of its own, so restores check every rebuilt diff against its recorded hash. Full
chunks stay in their original compressed form: zstd 19 or LZMA would make them only 15-18%
smaller, at 5-12 MB/s (hours of CPU for a large world), and every restore would have to
recompress them. What was measured: [Diff dictionary, measured](#diff-dictionary-measured).

### Duplicate palette entries

Minecraft's upgrade of pre-1.18 chunks can write a palette that names the same biome or
block state twice, with cells using both entries. The diff compares sections as hashes of
each cell's block state or biome, which cannot say which of two equal entries a cell used,
so a section with a duplicate entry keeps its packed data in the diff instead, and its
diffs rebuild exactly.

### Block palettes 26.1 rewrote

Minecraft 26.1 writes each section's block palette (`block_states.palette`) in a new form:
a block state without properties as its name, a string (a list holding only those is a list
of strings; in a list that also holds compounds, each is wrapped as `{"": name}`), and one
with properties as `{id, properties}`. 1.13-1.21 wrote `{Name}` and `{Properties, Name}`
(in that order; the properties in the same order in both). `Level2` hashes both forms
alike, so cells diff as unchanged, but the palette lists themselves differ entry by entry,
and a chunk crossing into 26.x would be mostly stored whole.

So diffs hold such palettes in the earlier form (`Level2.paletteForm`, `toNamed`,
`fromNamed`): a chunk whose block palettes are all exactly in 26.1's form (`FORM_26`) has
them put as `{Name}` and `{Properties, Name}` on both sides of a diff, and the diff records
which form its new version is written in; a restore puts its palettes back in that form
before packing the cells (`Level2.reencode(state, form)`). Nothing else in the chunk is
touched: no other `Name` or `id`, and biome palettes, which are names in every version,
stay as they are. A chunk with any palette not exactly in either form (a mod's, or a list
26.1 would not write, such as `{id}` alone) keeps its palettes as written (`FORM_AS_IS`),
as every chunk before 26.1 does. Which form to write back comes from the diff, not from
the chunk's `DataVersion`, and every diff is checked when it is made, as above.

Such diffs start with `0x03` instead of `0x02` (`DiffDictionaries.NAMED_TAG`, same
dictionary and layout) and are `[base, ops, form]` (`Diff.namedPalettes`, `paletteForm`),
so an engine from before them fails on the first byte instead of replaying them as plain
diffs. A chain replays its diffs as they were made (`ChunkDiffs.applyAll`): `0x02` diffs on
palettes as written; at the first `0x03` diff the state's palettes are put in the earlier
form if the version before it is in 26.1's (`ChainState.namedState` does the same when a
diff is made), and every diff after it must be `0x03` too. On a 1.14.1 world upgraded step
by step with `--forceUpgrade`, the step from 1.21.11 to 26.3 stored 6.1 MB instead of
18.1 MB, every chunk a diff (7,079 of 15,555 were stored whole before); the diffs average
about 350 bytes, the other changes 26.x makes to every chunk.

### Region files Minecraft moved

Minecraft 26.1 moved each dimension's `region/`, `entities/` and `poi/` folders under
`dimensions/minecraft/<dimension>/` (the overworld's from the world's top, the nether's
from `DIM-1/`, the end's from `DIM1/`). 1.16 put dimensions added by mods under
`dimensions/<namespace>/<name>/`, where Forge 1.13-1.15 kept them at the world's top
(`<namespace>/<name>/`; before 1.13 they were `DIM<number>/`, which no name maps to).
Chunks are stored by region path, so without help a world crossing such a move would be
stored again whole.

A region file entry may hold `_rows`: the region its chunks, timestamp table and re-saved
rows are stored under, when not its own path (`Manifests.rowsRegion`). A backup finds the
moved files before reading any (`SnapshotCreator.planRows`): a path `movedFrom` maps to an
old one that the previous snapshot holds chunks for, and the source no longer has, gets
`_rows` naming the old path's region and goes on from the old path's entry. Its unchanged
chunks name the old versions, changed ones are diffs of them, and later snapshots carry
`_rows` on, so chains and version numbers continue as if it had not moved, with nothing
recorded per chunk (one short value per moved region file, written once in a full payload).
The old path's entry keeps its chunks marked removed, and the moved one marks removed those
it no longer has, so a chunk that comes back is compared with its old version. Two region
files of a snapshot never share a region: an old path that comes back beside its moved copy
(an older game opening the world again) starts afresh as `<path>#<snapshot>`. Chunk range
backups move nothing. On a 1.14.1 world upgraded step by step (85 MB), the step from
1.21.11 to 26.3 stored 7.2 MB instead of 53 MB (6.2 instead of 43 MB with
`--forceUpgrade`); the rest is chunks the game rewrote.

Everything that reads stored chunks goes through `rowsRegion`. Store edits name a version
by the region it is stored under: `remove` and `delete` keep what an entry stored elsewhere
still names. `remove` of a moved path deletes its versions in the old path's region only
where it has seen every entry stored there: it reads snapshots newest first, so a moved
path comes before its old path's entries; otherwise those versions stay. `move-private`
copies the old path's region with a moved file, and `find` lists the snapshots a version is
in under either path. Other data 26.1 moved (players' files, `data/`) is stored again
([future work](future-work.md)).

### Files

Files other than region files are kept in one of several ways (`FileEncoding`,
`files.encoding`). Every reader goes through one function that undoes them
(`BackupStore.getFile`), so restores, validation, `verify --deep`, diff bases and
`restore-files` see the file's bytes. A reference whose target is missing counts as a
missing version, and a damaged deflate stream as damaged data.

- **Compressed full versions.** A full version of a file not in an already compressed
  format is kept as a raw deflate stream (level 6) when that keeps at most 90% of its size
  (encoding 1). Already compressed formats are recognized by their first bytes and stored
  as they are: zip and jar, gzip and zlib (NBT files), PNG, JPEG, GIF, WebP, Ogg, FLAC,
  MP3, MP4, xz, 7z, bzip2, zstd, LZ4, RAR and web fonts.
- **NBT diffs.** An NBT file (`level.dat`, player files, `data/`), gzip or zlib, is
  diffed as NBT like a chunk, in the same jump chains.
- **Append diffs.** A file that is its previous version with bytes added at the end, such
  as a log, is stored as `0x03`, the base version (LEB128) and a raw deflate stream of the
  added bytes. They are based on the previous version, not a jump base: a restore only
  joins the pieces, so a long chain costs one small row read per step, while jump bases
  would store the same lines again in several diffs. A version whose chain is 1,024
  versions long gets none (the next one is stored whole and starts a new chain). The check
  costs one hash of the file's first bytes: the base's length (`files.size`) and hash are
  recorded, so the base is not read. Only files not in an already compressed format, and
  not NBT files, are checked.
- **Shared content.** A full version of 4 KiB or more with the same content as a stored
  full version (a copied, moved or renamed file, or one changed back) is stored as a
  reference to it (encoding 2, `SAME_AS`: LEB128 version, UTF-8 path). A version of the
  same path is matched by its 64-bit hash, as unchanged files always are; a version of
  another path only if its bytes are equal too, so a hash collision cannot make a restore
  wrong. The lookup uses a partial index of the hashes of full versions of 4 KiB or more
  (about 30 bytes per such version). Identical files in one snapshot share too: the writer
  decides this in the snapshot's file order.
- **Renamed logs.** A file of 1 MiB or more that is another file's version from the
  previous snapshot, in the same folder, with bytes added is stored as `0x04`, the base
  version, the length of the base's path (both LEB128), that path and a raw deflate stream
  of the added bytes. That is what a server restart does to Forge's
  `fml-server-latest.log`: it is renamed with the lines written since the last backup, and
  the older numbered logs move along. The candidates are the previous snapshot's files in
  the folder of 1 MiB or more and no longer than the file, longest first, each costing one
  hash of the file's first bytes; a match must then have equal bytes. A base whose chain is
  1,024 versions or longer is not used.
- **Large files** (64 MiB or more) are stored in 8 MiB parts and never held whole
  (`LargeFiles`). Each part is stored once in `file_parts` under a 16-byte key, its XXH3-64
  then its XXH64; the file's row has `parts = 1` and holds the parts' keys in order, and its
  content hash is the XXH3-64 of those keys. A changed byte stores one new part. Parts are
  kept compressed unless the file's first bytes show an already compressed format, until a
  part does not compress by 10%; a part's key stays the hash of its raw bytes, so parts are
  shared whatever zlib compressed them. A large file that grew by at most 8 MiB since its
  previous version is stored as an append diff (only the part holding the base's end is
  hashed again to check); one that grew more is stored in parts, sharing every unchanged
  part. Readers read the parts one at a time and check each against its key. The worker
  hashes such a file to tell whether it changed and reads it again to store it, so no
  thread holds more than one part. Each large file backed up gets a warning with its size,
  as one in a game folder is usually an archive that a rule could leave out.

A stored version may be the target of references from other paths and snapshots, which is
what deleting one has to settle ([Removing files and deleting
snapshots](#removing-files-and-deleting-snapshots)).

### Jars

A game folder's size is mostly mod jars, and a modpack update changes a few files in most
of them, under new file names. So jars are stored by their entries: in a large public
modpack followed over eight releases (about 450 jars), whole jars took 3,660 MB and entries
1,136 MB, and the seven updates added 165 MB instead of 2,386 MB ([Jars,
measured](#jars-measured)).

Files whose name ends in `.jar` and that read as a zip (`JarLayout`) have a row in `files`
with `encoding` 3 and a **recipe** as its data, and their entries in `jar_groups`
(`JarGroups`). The row's `content_hash` and `size` are the file's, so unchanged jars are
found as any file is, and every reader gets the file's bytes from `BackupStore.getFile` (a
jar of 64 MiB or more through `LargeFiles.openVersion`, one entry at a time).

- **The recipe** lists, for each entry in file order, how many bytes of the skeleton come
  before it, which central directory record it is, and where it is stored (group and
  index), then where the skeleton is stored.
- **The skeleton** is everything in the jar that is not an entry's bytes, as it was: local
  headers, the central directory, comments, a prefix before the zip, trailing bytes,
  signing blocks, and any entry not understood (encrypted, another method, overlapping
  another). So whatever a zip holds, the rebuilt file is the same bytes. A file that cannot
  be read as a zip, or uses zip64, is stored as any other file. The skeleton is itself
  stored as an entry, so a new version keeps only a diff of its headers.
- **An entry** is stored once, under the XXH3-64 of its bytes in the jar with their CRC and
  length, whichever jars or versions hold it. One the store has an older version of (the
  same path in the paired older jar) is decompressed and diffed; any other is kept as the
  jar has it (`FORM_PENDING`) until recompressed (below). Decompressed, it is held with the
  zlib level that writes its bytes again, or kept compressed as it is if no level does
  (`FORM_VERBATIM`).
- **A group** holds about 4 MiB of entries, in the order they were read, as one raw deflate
  stream (level 6), with a separate compressed list of its entries (`meta`), so a backup
  can learn what is stored without reading the data. A row records a hash of both columns.

**Diffs.** A changed entry is diffed against the same path in the older version of its
jar. File names change with versions, so jars are paired by the paths they hold: the
previous snapshot's jar sharing at least half of the smaller jar's paths (leaving out
`META-INF` and `package-info`). On the four packs measured this paired as well as reading
each mod's ID, needs no metadata in any loader's format, and the two agreed on all 336 jars
both could pair. `ByteDiff` records runs of new bytes and copies from the older version
(matches of at least 16 bytes, found through a hash of every 8 bytes); it is checked by
rebuilding before it is kept, and kept if at most 90% of the entry's size, and its group
then compresses it. Diffs take the jump chains; each entry records its place in its chain
and its base. Files in an already compressed format (PNG, Ogg and so on) are not diffed;
nested jars are.

**Kept as in the jar, recompressed later.** Checking that standard zlib writes an entry's
bytes again means deflating it, which on the first release made the first backup 60 s
instead of 4.6 s. So a backup keeps the entries the store has no older version of (a first
backup's, a new mod's) as the jar has them, in groups of their own whose data is stored
rather than deflated again, filled to about 4 MiB of what they decompress to. Restoring
them copies them. `recompress-jars` later stores their content instead: a group at a time,
each such entry decompressed and checked as a backup would, the group compressed at level
6 and put in place of the old one in one transaction. Entries keep their group, index,
hash and check, so no recipe changes, and diffs against them stay valid (diffs are always
made against content). It can stop at any time, power cut included, and the next run goes
on with the groups still waiting. It takes the store's write lock only to put a group in
place, after checking that the row is still the one it read, and stops if a backup or an
edit holds the lock. The mods run it after each backup, in the background
([mod-interface.md](mod-interface.md#mod-mirror)); `recompressJars` false leaves entries as
they are.

`recompress-jars --undo` goes back, for restore speed: every entry held whole with a level
is deflated at that level once, which writes its bytes in the jar exactly, and kept as the
jar has it again, in the same steps. Diffs stay diffs: they hold most of the savings and
are cheap to apply. Entries kept this way are pending, so a later recompression stores
their content again.

**Reads.** A jar unchanged in size and time is not read; one that changed is read once.
Its entries are hashed from those bytes, and only entries not stored yet are decompressed,
checked and diffed, so an update's work follows what changed rather than the size of its
jars. The check after a backup compresses nothing either, as inflating is about 11 times
faster than deflating: a changed jar's skeleton must be the same, and each entry must have
the hash, CRC and length it was stored from and decompress to its stored content (the
backup checked, when it stored the entry, that its form writes those compressed bytes). If
anything differs, the jar is rebuilt and compared. `validate --full-validate` and
`verify --deep` always rebuild.

**Memory.** Everything is bounded within the engine's default 1 GB heap (`engineMemoryMB`;
the eight releases also ran in 384 MB): a group being filled and at most threads + 1 being
compressed (4 MiB each, more only for a single larger entry, and as much again for what it
compresses to; no more threads than fit a quarter of the heap, 16 MiB each); one jar of
8 MiB or more in memory at a time, read and handled by the writer; a jar of 64 MiB or more
(up to 2 GiB) not held at all but hashed, then split as it is read in order, holding its central directory,
its skeleton and one entry at a time (each at most 64 MiB, or an eighth of the heap; a jar
with a larger one is stored in parts as any large file); diffs only of entries up to
16 MiB; recompression one group at a time, at most 64 MiB decompressed. Reading, recently
used groups are shared by all threads in at most an eighth of the heap, and rebuilt jars of
1 MiB or more take a share of a third of the heap, one builder per 256 MB, so threads wait
for each other rather than run out of memory. A group is compressed entry by entry
(`Compression.deflatePieces`), each let go once read, into 64 KiB segments: in one piece it
took four to five times its size for a moment. Whether Java's zlib is standard
(`Compression.jvmIsStandard`) is found out when first needed, not in a class's initializer,
which running out of memory would leave failed for good. Measured with a 60 MB jar that does
not compress, 12 threads and a 192 MB heap: memory ran out in 5 of 16 backups before these
(Java 21), in none of 48 since (Java 17, 21 and 25), nor of 48 with 128 or 160 MB. At the
default 1 GB it did not in 16 with the first of these alone. An array can still fail for a
moment while other threads work, more so on Java before 22, which collects no garbage while a
thread is inside zlib, so reading, splitting and compressing are tried again (a group's arrays
5 times, over 3 seconds). A group that still cannot be stored, for this or any other reason,
fails the backup (`JarWriter.GroupLost`), as jars stored before may name its entries. If no
compression thread can be started, the backup's own thread compresses.

**Editing.** Deleting or rewriting versions removes groups no jar needs any more, and in a
group some of whose entries are still needed, overwrites the others' bytes with zeros, so
what was deleted does not stay in the store. A jar moved to the other section is stored whole
there. A backup writes a jar's row only after its groups, so one cut off leaves no row
naming a group that is not there; groups it did write are used by the next backup.

### Files not read again

A file whose size and modification time are those the previous snapshot recorded is not
read again: its entry is the previous one (`files_not_read_again` and
`bytes_not_read_again` in the stats). Safeguards:

- Only files modified more than 3 s before the previous snapshot read them (`read_at`:
  when the backup began, or the mods' `--copied-at`, when their temporary copy began; file
  times can be as coarse as 2 s), as a file changed after it was read has a later time.
- Files of 1 MiB or more must also have the same sample (`sample`, region files
  `_sample`): XXH3-64 of the first 8 KiB (a region file's header, which changes with any
  chunk saved), 4 KiB from the middle and the last 4 KiB.
- A file can still change with the same size, time and sample: on Windows, a file written
  through a memory map keeps its modification time (Applied Energistics 2's 1 MiB compass
  files are written so; macOS and Linux give such writes a new time). The rolling read
  finds such a change when the file's turn comes, within 24 backups; the snapshots before
  hold the file as it was last read. A file of any size found changed while its
  modification time stayed the same is marked (`read_always`, kept from snapshot to
  snapshot) and read by every backup from then on, so its later changes are not missed.
- **The rolling read.** Each backup marks for the next one the files and region files it
  would not read again that were read longest ago, about 1/24 of their bytes (`reread` in
  a file's entry, `_reread` in a region file's), and the next backup reads those whole; the
  mods' copy takes them (they are left out of the copy index). Each entry records when the
  file was last read whole where that is not the snapshot it is stored from (`read_in`,
  `_read_in`). The share is by bytes and by when each file was last read, so it stays even
  as files are added (read as new, then in turn), grow or change (read because they
  changed, which puts them at the back); a file larger than the share is read alone when
  its turn comes. So every file is read whole at least once in 24 backups, about a day of
  hourly backups, a little at each backup instead of all in one. The stats count
  `files_reread`, `files_reread_next` and `bytes_reread_next`.
- Every file is read with `--read-all` (the mods' `readAllFiles`), by `import` unless
  given `--trust-times` (its copies can be months apart, so a file's turn could come long
  after it changed), for a chunk range backup, and for the first backup after a validation
  failed (`read_all_next` in `store_meta`); `full_read_at` records the last snapshot that read everything.
- The check after a backup does not read them either (`Validator.notReadAgain`), nor the
  files and region files the backup read whole and found unchanged by their hash, which is
  all the check would compare again. So the check reads a second time only what the snapshot
  stored. `--full-validate` reads everything.

Measured: [Files not read again, measured](#files-not-read-again-measured).

### Copies of what did not change

The mods copy the world (with saving paused) and the game folder to a temporary folder
before each backup ([mod-interface.md](mod-interface.md#backups)). Files a backup would not
read again stay out of those copies too (`CopyIndex`):

- After each validated backup the mods run, `mod-backup` writes the store's copy index,
  `private/copy-index.json` (replaced each time): each file and region file the next
  backup may skip, with the size, modification time, sample and mode its snapshot recorded
  (but not those the rolling read marked), and the next backup's `skipBefore`. Files in
  the snapshot's private section are listed too, marked as its (a sixth element, `1`):
  before, a game folder's logs, screenshots and multiplayer map data, which can run to
  thousands of files, were copied again at every backup. A failed
  backup or a failed validation leaves none (`mod-backup` deletes it as it starts and
  writes it again only at the end). A chunk range backup keeps the one before, but for the
  region files it merged.
- The copy applies the rules above to the live file: same size and time, modified before
  `skipBefore`, the same sample where one is needed (read from the file), the same mode. A
  file that matches stays out. The world's copy (in the game) lists those files in a
  carried file passed as `--carried`; the game folder's copy, made by the engine, keeps
  them in memory. Nothing stays out with `readAllFiles`, or when the index is for another
  snapshot than the newest (a command-line backup since, a snapshot deleted). An edit that
  changes what snapshots list (`remove`, `rewrite`, a move between the sections) deletes it.
- The backup lists the files left out with the rest (`SourceScan.addCarried`) and takes
  their entries from the snapshot before, checking each against it as it checks a file it
  does not read again; those of the private section go to the private snapshot, which
  takes them from the private snapshot before. One that does not match, or a snapshot
  before that is not the one the carried file names, fails the backup; the next copy then
  takes every file. A file whose section the rules have changed since (a `?` rule added, or a
  new default) is copied, as it has to be read into the other section. The check after counts
  those left out as not read again (`Validator.copySkipped`), and its log line says how many
  files and bytes it did read (`validation PASSED: chunks a/b, files c/d; read N file(s), X`).

After a world restore the index is of the snapshot restored
([Restores that write only what differs](#restores-that-write-only-what-differs)).

Snapshots are as they would be from a full copy. Files under links a rule backs up
through, `.mcc` files and region files with chunks stored outside them are always copied.

### Files that cannot be read

A file a backup cannot read (one this user may not read, say) is named in a warning, with
the reason, and listed in the snapshot without content: its entry gives why (`_error`, see
[the store layout](store-layout.md)), and restores leave it out. The payload goes with
copies of a store shared without `private/`, so the reason is put in words a player can act
on ("permission denied: this account may not read it", "gone while the backup read it", or
the system's own reason, such as a file another program has open on Windows), any path in
it given as the file's path in the snapshot, never the absolute path an error message
often holds (`SnapshotCreator.errorEntry`); the warning and the store's log name the file
in full. Reads that time out, or end before the file's length while that
length does not change, are tried again for up to 5 minutes (`FileOps.readWithRetries`, 1
to 10 s apart): OneDrive's online-only files on macOS refuse reads at once ("Operation
timed out") in bursts, seen for most of a minute after many files were made online-only,
and once read short. A file still refused after that stops the backup, naming it and the
likely cause (a sync tool that does not download it), with nothing backed up: a region file
is not stored whole for it, and no file is left out. What the backup had written is
deleted by the next one, as for a cut-off backup. The mods' world copy retries the same
way.

### Times and attributes

A file's entry records its modification time in milliseconds, and a region file's under
`_mtime`, read before the file's bytes; restores set them again. Java 8 on macOS (Minecraft
1.16 and older) reads times to the whole second. A chunk range backup leaves `_mtime` out
of the region files it merges, as their chunks come from two times.

A file's entry may also hold `"attrs"`, `{name: hex value}`: only extended attributes
`FileAttrs` allows, each reduced to what it is kept for, and only those are set on
restore, so a store from someone else cannot set others. The list holds
`com.apple.FinderInfo` for macOS Finder aliases (found by their first bytes, bookmark
data): type, creator and the alias flag. They are read and set with `/usr/bin/xattr`
(Java's attribute view on macOS sees only names under `user.`), a call only aliases cost.
A macOS alias holds its target's full path (often with the account's name), so files
starting as bookmark data do are backed up in the private section, whatever the rules say: on
macOS, a backup reads the first bytes of each small file the rules keep in the main section,
except those the previous snapshot listed there as they are (`SnapshotCreator.aliases`).

### Symbolic links

Symbolic links (and Windows junctions) in a world or game folder are recorded as links, not
followed: `symlinks` in a snapshot's metadata maps each link's path to its target as
written, and it goes to the snapshot's private file, as targets are often absolute paths.
Each backup with links names them in a warning, and so does a backup with paths it could
not read.

A rule starting with `>` names links (and junctions) to back up through instead
(`ScanPolicy.Compiled.follows`; it leaves out or takes back nothing). Only the shared rule
files (`--policy-file`) count: in a folder's own rule file (`dragonbackup/rules/backup.txt`)
such rules are dropped and named in a warning (`ScanPolicy.ignoredFollows`), as a world
from someone else brings that file and a link in it could lead anywhere; command-line
patterns refuse rule-file marks. `SourceScan` walks what such a link leads to through the
link's own path (`FileOps.walkThrough`, as `walkFileTree` visits a link as a file), so
every path stays under the link's, and the snapshot holds folders and files there, not a
link: a restore makes them in the link's place. `FileOps.followable` refuses a link that
leads to a folder holding it or to one already walked (real paths), so no loop is walked
and nothing twice; such a link stays a link. The engine's filtered game folder copy
(`copyFiltered`) and the mods' world copy (`ScanPolicy.worldCopyFollows`: Java's copy on
Windows, `cp` elsewhere, then what each such link leads to in its place) go through the
same links, so a backup of the copy holds what a backup of the folder would.

Windows marks some folders and files as reparse points: junctions and mounted drives,
which lead elsewhere, but also OneDrive's files and folders and deduplicated files, which
do not. Java reports all of them as "other", and walks into junctions as folders. A folder
counts as a link only when its real path is not where it sits (`FileOps.redirects`), and a
Windows "other" file is read as a file (`FileOps.isFile`); elsewhere "other" is a device,
pipe or socket, never read. Every delete, move and copy treats a junction as a single
entry, so deleting a folder never deletes what a junction in it leads to.

Restoring links: [Links on restore](#links-on-restore).

**The game folder's copy.** `copyFiltered` copies what the rules leave in to
`<game folder store>/.temp-gamefolder-copies/` before a backup in the game, keeping the same
space free as the backup. A file it cannot read is left out of the snapshot and named in a
warning, as a backup straight from the folder does. Copies left there by a backup that was
killed are deleted when the next one starts.

### The private section

Paths a rule marks private (`?pattern`, `--private`; by default logs anywhere, a world's
player files, advancements and statistics, and the game folder's crash reports, lists of
players, server list and screenshots: `ScanPolicy.DEFAULT_*_PATTERNS`) are backed up in
`<store>/private/store`, a store of its own in the same format
([what-is-backed-up.md](what-is-backed-up.md#the-private-section)). The backup takes the
private section first, as a snapshot of the private store under the number the snapshot
itself then gets (`SnapshotCreator.backUpPrivateFiles`); the snapshot leaves those paths
out and names the private one in its metadata (`private_snapshot`). Private files are
diffed against their own earlier versions as usual. A private snapshot under that number
already (left by a backup that failed after taking it) is deleted first.

Restores (`Restorer`), `verify` (`Verifier`), the check after each backup (`Validator`),
`delete` (which also deletes private snapshots no snapshot names), `remove` and `rewrite`
(with the same replacement in both, so each random one is the same) cover both stores;
`find` marks what it finds in the private section. `verify all` checks each stored version once:
for every later snapshot it looks only at what differs from the snapshot before, and a damaged
version is named in every snapshot that has it. `verify` and the check after a backup look
chunk versions up one by one instead of reading each region's whole list, which grows with
every backup. Without `private/store` a restore restores
the rest and warns, and `verify` notes that private files were not checked.

A world snapshot of several folders (Bukkit's `<level>_nether` and so on) splits each
folder's paths by that folder's rules. Imports split like backups. A chunk range backup
keeps the previous snapshot's private section: it names that same private snapshot (they are
shared, and `delete` keeps one while any snapshot names it), unless the range touches a
private region file; then the private store takes a chunk range backup of its own, based on
that private snapshot. Each region file stays in the section that held it, and the rules place
only new ones, so a rule changed since the last whole backup cannot split a region file's
chunks between the sections. `restore-chunks` reads each region file from the section that lists
it (`ChunkRestorer.Parts`); with the private section missing, it refuses a region folder the
main section has no files in, instead of removing its chunks.

Rules: the last `?` or `!?` rule that matches decides which section a path goes to; ignore
rules leave that as it is, and a `?` rule also takes a path back, so `?p` then `p` then
`!p` backs `p` up privately. `?!` is refused. Restore rules ignore `?` rules
(`Compiled.withoutPrivate`). A scan skips a left-out folder without looking inside only
while no rule taking paths back (`!`, `?`, `!?`) comes after one leaving paths out
(`Compiled.canPrune`); the private defaults come first for that reason, and a rule given
again later (the mods' rule files list the defaults) replaces its earlier copy.

### Space

A backup keeps space free on the disk it writes to (`SpaceGuard`: 1 GB or a tenth of what
is backed up, whichever is more), checking before it starts and as it writes, and stops
once less is left, with no snapshot made; restores keep the same reserve on the disk they
write to. `DiskFull` turns SQLite's and the system's errors into "the disk is full" where
that is what they mean. What users see: [storage.md](storage.md#when-the-disk-is-nearly-full).

## Chunk range backups

A chunk range backup (`backup --from X,Z --to X,Z [--blocks] [--dimension D]`, or
`mod-backup` with the same options, which the mods use for `/dragonbackup start chunks` and
for the backup before a chunk restore) stores only a rectangle of chunks of one region
folder, and of the `entities/` and `poi/` folders beside a `region` folder (`ChunkRange`).
Its source may hold just those chunks (the mods copy only them while saving is paused); from
a whole world it reads only the range's chunks. Everything else is taken from the previous
snapshot: the manifest is the previous one with the range's chunks replaced, those missing
from the source marked removed, and the timestamp table, re-saved values and oversized-chunk
markers merged the same way. Merged region entries have no whole-file hash, since no file
holds exactly those chunks. Files other than region files are those of the previous
snapshot. The manifest says

```json
"chunk_range": {"region_dir": "region", "from": [30, 0], "to": [35, 1], "base_snapshot": 0}
```

with chunk coordinates. As the manifest lists the whole world in the usual form, every
reader, `verify` and the next backup's diffs work unchanged; the next full backup is based
on it, so it diffs the range's chunks against their latest versions. `mod-backup` validates
only the range, against its source; `validate` checks the whole world the snapshot lists.
Restoring one whole gives the base snapshot's world with the range's chunks from this one,
so someone can back up what they care about often and still restore everything at once.
Range backups stack: restoring the second of two range backups made after a full one gives
its range from itself, the first's range (outside the second's) from the first, and the
rest from the full backup. `restore-chunks` puts back its chunks, and warns when asked for
chunks outside its range.

## Partial snapshots

A zip copied while it was still being written (by rsync while another backup tool wrote
it, say) ends early: it has no central directory. Its members are written one after
another, each with its own header and checksum, so every member before the cut is whole,
the one the cut falls in is not, and those after it are gone, with their names. `import`
reads such a zip member by member (`ImportSources.recoverZip`, Java's `ZipInputStream`:
each member's checksum checked; ordering by save time reads it the same way,
`SourceTimes`), unless `--no-partial`.

The snapshot is partial, built as a chunk range backup is: what the source has is backed
up, and what it lacks (region files, files, the empty folders the previous snapshot had) is
listed as in the previous snapshot (`SnapshotCreator.Options.partial`, `carryMissing*`).
Nothing in the zip tells a file it lost from one deleted since, so the snapshot does not
try. A region file the cut falls in keeps the chunks wholly before the cut that decompress
(each zlib chunk has its own checksum; `keepWholeChunks`), with the header's other entries
cleared and its timestamp table kept; its other chunks, which the header says were there,
are listed as before, and the entry has no whole-file hash, size, time or sample. Cut in its
header (its first 8 KiB), the file is left out and listed as before. Any other file the cut
falls in is listed as before, and what was read of it is kept beside it as
`.dragonbackup-partial/<path>`, which no restore writes unless a `restore-files` pattern
names that folder: a file cut short (a `level.dat`) could break the world in its place,
while its start may still help someone recover it.

The metadata says so, and so does the name (`Partial: cut-off zip (<the source's label>)`,
which `list` and the mods show):

```json
"partial": {"reason": "cut-off zip", "archive": "world-b.zip", "members_whole": 4,
  "member_cut": "region/r.1.0.mca", "member_cut_bytes_read": 51200, "member_cut_chunks_lost": 10,
  "listed_as_before_from": 0, "region_files_as_before": 0, "chunks_as_before": 10, "files_as_before": 2}
```

and the store's log lists every member read whole and the one cut. `restore` and
`restore-chunks` refuse a partial snapshot unless `--allow-partial`, which the mods never
pass; `restore-files` restores its files one by one (those listed as before come from the
snapshot before). Validation and the import's restore check compare only what the source
has. The next backup goes on from it as from any snapshot.

**Incremental backups.** Some backup mods zip only the files changed since the last backup, or
since the last full one. `import` makes such a source a partial snapshot the same way
(`ImportCommand.joinChanged`, reason `"incremental backup"`): every file in it is whole, and the
rest is listed as before. `ChangedFilesOnly` finds them. Two layouts are known by their files: a
`metadata.json` that lists the source among a full backup's `children`, and names ending in
`-partial` beside ones ending in `-full` (in a folder named `differential`, only the full one is
needed before it). Otherwise it compares the source with the last snapshot of a whole world:

- nothing is missing: a whole world;
- region files or files are missing, and a region file that is there has the recorded size and
  XXH3 of that snapshot's: a whole world that lost files. An incremental zip never holds an
  unchanged region file, since the game changes the timestamps in its header whenever it writes to
  it. If over half of the region files are missing, a warning says so;
- region files are missing and none that is there is unchanged: incremental;
- every region file is there and changed (a small world): incremental if more of the other files
  are missing than are there unchanged. Mods write some files again at each save as they were, so
  a few unchanged ones do not decide it.

Region files that Minecraft moved (26.1's `dimensions/`) count as neither missing nor unchanged.
A missing chunk never counts: worlds have region files with few chunks or none. For a
differential zip, the files listed as before come from the snapshot before it, not from the full
backup. The two differ only for a file that changed and then went back to exactly what it was in
the full backup.

## Cut-off backups

A backup cut off before its snapshot was written (a crash, a kill, a power cut) leaves rows
that no snapshot names, under the number it took. It records that number with its first
rows (`store_meta` `writing_snapshot`: its manifest without the listing, in the same commit
as those rows; a backup that writes nothing records nothing), and nothing clears it: the
next backup finds it, and if no snapshot has that number (`CutOffBackups.settle`):

- by default, deletes those rows (each table read once: there is no index by version), and
  then takes the number itself;
- with `--keep-cut-off` (the mods' `keepCutOffBackups`, off by default), makes them a
  partial snapshot under that number, "Partial: cut-off backup": the snapshot before it,
  with each chunk, file, timestamp table and re-saved row the backup wrote in place (a
  region file it wrote anything of loses its whole-file hash, size, time and sample), as a
  chunk range backup is built. What it had not reached is listed as before, and what it
  would have marked removed is not known, so nothing is. Its private section is the one taken
  under its number if the cut came after it, else the one before's. The metadata says
  `"partial": {"reason": "cut-off backup", "name", "chunks_written", "files_written",
  "listed_as_before_from"}`; restores refuse it unless `--allow-partial`.

A snapshot the store holds (below) is never taken for a cut-off one: if its manifest is
missing, its rows stay.

## Missing manifests

A store records the snapshots it holds (`store_meta` `snapshots`, as ranges such as
`0-5,7`, `BackupStore.heldSnapshots`): a backup adds its snapshot once its manifest is
written (with every manifest there is, so one a run cut short wrote is held too), and a
delete takes its snapshots out, after its record (`UnfinishedEdit`) and before their
manifests go, flushed to the disk for good in between. Snapshots that a recorded delete was
deleting never count as missing (`EditGuard.beingDeleted`), so the next backup or edit
finishes that delete even in a store from a test build, which did not flush them there and
could come out of a power cut still holding them. A store from an earlier version starts with the manifests it has. A held
snapshot without a manifest (`missingSnapshots`) was not deleted by Dragon Backup: deleted
by hand, lost, or left behind in a copy. Its rows are still there, and only it may name
some of them, so:

- every editing command refuses to begin (`EditGuard`, in both sections), as each erases what
  no snapshot names, and `PayloadEdits.dropUnnamed` deletes no payload (its payload is
  unnamed too);
- a backup goes on, with a warning (in chat too), finishes no edit cut short meanwhile, never
  takes its number (`nextVersion` is above every held one), and `CutOffBackups.settle`
  leaves its rows; a private snapshot left by a failed backup is removed without its rows
  being erased;
- a mirror sync removes no snapshot file from the mirror (`MirrorSync`, `missingKept`), and
  says so (`storeMissing`);
- every command on the store warns (`Main.noteMissingSnapshots`).

`delete` given its number (or `all`) gives it up: it is released and what only it named
erased, with the private section's missing one of that number (`SnapshotDeleter.forget`).
`recover --missing-snapshots` (`SnapshotRebuild`) rebuilds them instead, the private section's
first, oldest first: around its payload if that is still there and reads (the newest of
those named for its number: `<time>_<n>.payload.json.gz`, or an edit's `.edited-` one),
which lists everything it held, so it restores exactly, with what does not change between
snapshots from the snapshot before (or after), its time from the payload's name, and
`"rebuilt": {"reason": "manifest lost", "from": "payload"}` in its metadata ("Rebuilt:
manifest lost"); else from its rows as a cut-off backup is kept (`CutOffBackups.fromRows`),
a partial snapshot, "Partial: manifest lost", `"from": "rows"`, its time the snapshot
before's (`created_at_estimated`).

## The check after a backup

`mod-backup` validates each snapshot against its source (the temporary copy), and
`backup --validate` does the same (`Validator`). Quick mode, the default, reads back every
chunk and file version the snapshot wrote and compares it with the source (stored chunks
and files byte for byte, diff chains through their rebuilt NBT), and compares what earlier
snapshots stored through its recorded 64-bit hash (full chunk versions by the hash of their
compressed bytes, diffs by the hash of their NBT). `--full-validate` rebuilds everything.
A failed check makes the next backup read every file. How this fits with `verify --deep`
and checks on write: [validation.md](validation.md#how-the-checks-relate).

## Restores

`Restorer` rebuilds a snapshot into a new folder, one region file or file per thread, and
checks each chunk and file, stored whole or rebuilt, against its recorded hash. One that does
not match is an error that names it, and the restore fails. The mods then swap it in
([mod-interface.md](mod-interface.md#restores)).

- **Paths.** Every restore checks the paths a snapshot names before writing anything, and
  refuses one that is absolute, names a drive or has a `..` part: a store copied from
  someone else must not write outside the restore's target. `restore-chunks` checks its
  region folder the same way.
- **Windows names.** Names Windows cannot hold (a `<>:"|?*` or control character, a
  trailing dot or space, or a device name such as `aux.txt`) are refused by name when a
  store is restored on Windows: the rest is restored and the restore reports the files it
  left out (`PortableNames`). Without this, a `:` in a name would write an NTFS alternate
  data stream of another file. On a folder that ignores case, of paths that differ only in
  case the first in path order is restored and the others are left out by name.
- **Chunks.** `ChunkFinisher` turns each stored chunk back into its region-file entry
  (re-saved values written back, oversized chunks split into the entry and the `.mcc`
  file), and `RegionWriter` lays the chunks out in 4 KiB sectors after the location and
  timestamp tables.

### Restores that write only what differs

Most of a world or game folder is the same in the snapshot restored and in the one before the
restore (the mods back it up first), so a restore for a swap writes only the rest
(`KeptFiles`, with `restore --swap-into LIVE --keep-unchanged RECORD`):

- **What stays.** The copy index names the snapshot the folder on the disk is as, and each
  file's size and time there. A file still so stays if its entry in that snapshot and in the
  one restored name the same version: for a region file, the same version of every chunk,
  the same re-saved values and the same timestamps. No other list is needed, as each
  snapshot's payload lists every file and chunk with the version that holds it. Reading two
  payloads takes about 0.1 s however far apart the snapshots are. The files the rolling read
  marked for the next backup are not in the copy index; their size and time are taken from the
  snapshot it names (`KeptFiles.marked`), so they stay too.
- **Checked by its hash.** Each file that would stay is read whole and compared with its
  recorded hash, so a file damaged (or changed keeping its size and time) is restored. A
  restore is often run because something is damaged.
- **Not through links.** A file that a link in the folder leads to (backed up because of a `>`
  rule) is always written, never moved: it is elsewhere, and another game folder may use it too.
- **Chunks.** In a region file with other chunks, those both snapshots name alike are copied
  from the file on the disk, compressed as they are. Compressing chunks again takes about
  70% of the time of a restore, so this saves most where few chunks changed.
- **The record.** The restore writes the kept files (size, time, sample) and the next copy
  index to RECORD, which the state file names (`kept_files` for a world,
  `kept_environment_files` for a game folder). `level.dat` is always written, as it tells a
  world's folder from others.
- **The swap.** With the world closed (or the game, for a game folder), the kept files are
  looked at again. Those that changed are restored after all: the game saves loaded chunks as
  it closes, though saving is off. Then the folders are renamed as in any swap, and the step
  `keep` moves the kept files from the old folder into the restored one. A file is in one folder or the other, so
  a swap cut short in this step is finished by running it again. If a file cannot be moved,
  the kept files go back and so do the folders. The prepared copy is then not a whole
  world or game folder, so chat asks for the restore to be run again and does not suggest using the copy.
- **After it** the old folder holds only what the restore replaced or removed.
- **A world with its game folder.** Each has its own record, and the swap moves the kept files
  of both. A world that a link in the game folder leads to is restored whole after all, as the
  swap moves only the link.

Everything is written when there is no copy index or it is not of the newest snapshot, or
when the folder is on another drive than the restore is prepared on; RECORD then only holds
the next copy index.

**On the command line** there is no swap: `restore` and `restore-files` write into the folder
they are given. If it has files already (`Restorer.compare`), one with the size and hash the
snapshot records stays, and only its time, permissions and attributes are set. This needs no
copy index, so it also works for a folder restored earlier or copied from elsewhere. A region
file laid out another way than the original (a restore leaves out its gaps) is rebuilt and
compared, and written only if it differs. A new folder gets every file.

**The next backup.** The swap writes the copy index of the snapshot restored (`version`),
beside the newest one (`newest`). The next backup goes on from the snapshot restored
(`SnapshotCreator.Options.restoredFrom`), so what the restore wrote or left stays out of its
copy too. A restored region file has no gaps between its chunks, so its size, sample and
hash on the disk are often not the recorded ones: its index entry has both. What only the newest
snapshot has is listed as removed (`alsoKnow`), so a chunk that comes back is stored as a
change to its last version, not whole, and a chunk that is again as in the newest snapshot
is named, not stored.

Measured on a world of 9.1 GB (3,426 files, 1.15 million chunks, 178 hourly backups; 6
threads, other programs running): one backup back, 13 s and 177 MB written instead of 155 s;
24 back, 31 s and 1.3 GB instead of 147 s; 47 back, 42 s instead of 80 s. The time follows the
number of chunks that differ, not the number of snapshots between. The backup after the
first of these copied 47 MB instead of 9.1 GB. After going 24 back, backing up, then having
the newer world again, the store grew by 95 MB; it was 107 MB with a full restore, and
1,143 MB when what only the newest snapshot has was not listed.

On a large modpack's game folder (1.4 GB, 2,218 files, 470 jars), with five jars deleted and 40
settings files changed since: 1.5 s and 72 MB written instead of 4.3 s and 1.4 GB. From the
command line, a restore into a folder restored before took 0.9 s instead of 3.5 s.

### Exact rebuilds

A restored chunk or jar must be the same bytes on any machine, but Java's `Deflater`
writes what the zlib it was built with writes. Jars are recompressed by `ExactDeflate`, a
pure-Java deflate from JZlib with the block-truncation heuristic zlib compiles out removed
(JZlib kept it, and differed from zlib on larger inputs). It adds about 28 KiB to the jar.
Its output was the same as Java's zlib on all 1,667,653 entries of 935 distinct jars and
273 chunks, at levels 1, 6 and 9, and it takes about 1.18 times as long. A backup rebuilds
each new jar entry with it, stopping at the first byte that differs, and keeps the original
bytes of any entry none of the nine levels writes. Every rebuilt jar is checked against its
recorded hash.

Chunks and NBT files recompressed by a restore keep Java's zlib, for speed, unless a check
at first use shows it does not write standard zlib's bytes (zlib-ng), when they use the
port too (`Compression.usesPortedDeflate`). On such a JVM a backup's sample check of
changed zlib chunks tries the JVM's own zlib first (the game on it most likely wrote them),
then the port only where that misses (a world from another machine); whichever last
matched is tried first after that and given to the chunks not checked, so a chunk is
deflated twice only where the writer changes. Chunks the JVM's zlib writes again are
recorded as `Compression.ZLIB_JVM` (like LZ4's compressor code) and restored with that
zlib, which is faster too; a chunk neither writes again gets `ZLIB_JVM` as well, and ends
the checks. Tests stand in for such a JVM with `-Ddragonbackup.zlib=other`. How compressed
bytes are compared: [validation.md](validation.md#compressed-bytes).

### Links on restore

A whole-snapshot restore makes a link again only when it cannot lead outside the restored
folder: a relative target whose `..` steps all come first and stay inside, in a folder that
is not itself a link, after every file is written. So that a store from someone else cannot
point the game at a file elsewhere, and none of your own links is lost unnoticed, a
snapshot with other links is refused before anything is written (`Restorer.OutsideLinks`):
`--outside-links ignore` (the mods' `restoreOutsideLinks`) restores it without them, named
in a warning, and `--outside-links on` makes them too, still only at a place inside the
folder that is not under another link. `validate` checks that each recorded link is still
the same link in the source.

### Restore swaps that are cut short

`complete-restore-swap` (which the mods run as a world closes, or as a helper once the
game has exited) records each step in the restore's state file before taking it, the file
flushed to disk first (`ModCommands.SwapJournal`): status `swapping`, the folders swapped
(`swap_entries`), which one (`swap_entry`) and the step (`swap_step`): delete a rollback
copy left from before, move the live folder to the rollback place, move the restored
folder into place, then carry over what persists. A world of several folders (Bukkit's)
moves every folder before carrying any over (`swap_order`: `moves_first`). Between the two,
the step `keep` moves in the files the restore left in the old folder
([Restores that write only what differs](#restores-that-write-only-what-differs)).

- **Linked worlds.** A world folder that is a link or junction to a folder elsewhere is
  swapped where it leads, the link staying, only if the state says `swap_through_link`
  (the mods' `linkedWorlds` `"on"`, which they also check before a restore starts).
  Without it nothing is moved and the swap fails (`LinkedWorld`, never waited out as a
  world in use): the folder the link leads to is outside the game folder, moving it aside
  means deleting it once the rollback copy goes, and a link that came with a world or pack
  from someone else could have chosen it. `requireStatePath` gives a path's real place, so
  the check looks at the path as recorded.
- **Links inside.** With `restore_through_links` (the mods' `restoreThroughLinks`), a link
  or junction inside the restored folder that a `>` rule in the shared rule file names
  (`world_backup_policy_file`, `environment_backup_policy_file`; never the folder's own
  rules) and that leads out of it is restored through (`throughLinks`), as is a link inside
  what it leads to that a rule names (`findThroughLinks`). Before the first step, the
  restored part is moved into a session folder beside what the link leads to
  (`.dragonbackup-restore-sessions/dragonbackup_through_links_*`, a rename on the same
  drive, a copy across drives) and a link like the live one is put in its place in the
  restored folder, innermost first (`through_links_staged`). What the link leads to then
  swaps as one more entry, after the folder's own, with nothing carried over into it. These
  are recorded as `through_links` before anything moves, so a swap run again finds them;
  the mods queue the session folders for deletion like other rollback copies.
- **Game folders** swap entry by entry (the folder itself stays, as Windows cannot rename a
  folder a program works in), and an entry may exist on one side only
  (`swap_entry_sides`: `both`, `live`, `restored`); what stays in place is
  `swap_kept_in_place`. A state recorded without these two fields is a swap of the whole
  folder, and resumes as one. Entries a launcher removed as the game closed
  (`removed_on_close`, [mod-interface.md](mod-interface.md)) are not put back; the snapshot's
  copies stay in the restore's session folder until that is deleted.
  Names that differ only in case (`Mods` and `mods`) are one entry on a disk that ignores
  case, so the current one is moved aside and not written over. A link among the entries that
  leads to a folder is matched by the rules as a folder is, so a linked `saves` stays.

At startup, before any world opens, the mods run it again on a state still `swapping`
(`BackupProcess.resumeInterruptedSwap`). Cut short while moving folders, the swap is undone
(`undoable`, `undoCutShortSwap`): the move cut short is first settled (a copy across drives
not yet renamed into place is dropped, as its source is whole; one in place has what is
left of its source deleted), then each folder goes back (`putBack`), and the state says
`swap_failed` with `swap_interrupted`, for the mods to ask for the restore to be run again.
If putting a folder back fails too (on Windows, the game's own files in a game folder being
restored cannot be moved while it runs), the state stays `swapping`, with why in
`swap_undo_failure`, and the command exits 1: each step looks before it moves, so running
it again finishes the undo. A mod that cannot settle it before any world opens starts a
helper that runs it once the game has exited, from a copy of the engine beside the state
file (`<state file>.helper`), and stops the game (`BackupProcess.settleAfterExit`); the
next start logs the helper's output and removes the folder. Nothing was carried over yet,
so moving back gives exactly what was there.

Cut short while carrying over, every folder is in place, and the swap goes on from that
step: carrying over runs in two recorded halves (`Preserve.movePreserved`), as removing
restored copies of what persists but is gone from the old folder must not run again once
moving has begun, or it would remove what was just moved. A chunk restore simply runs
again: each region file is replaced whole, and the copies of the originals already made are
kept (`ChunkRestorer.keepCopy`). If a step fails before every folder is in place, each
folder goes back (`putBack`), and the state says `swap_failed` with why; with
`--defer-if-busy` on Windows, a world swap that failed before carrying over goes back and
stays `prepared` instead (exit status 3), for the mod to try once the game lets go of the
world.

## Editing a store

What each editing command does for its user is in
[command-line.md](command-line.md#editing-a-store). They share the write lock, the order
below, and their end (`EditFinish`): the payload files no manifest names and the temporary
files a run cut short left are deleted (`PayloadEdits.dropUnnamed`), deleted rows are
overwritten (`secure_delete`), free pages given back, and the store compacted unless
`--no-compact`. Every connection that writes sets `secure_delete=FAST`, also a backup's and a
mirror sync's: SQLite moves rows between pages as it works, and would otherwise leave copies of
them in the space it frees, which an edit later could not find.

### Removing files and deleting snapshots

`remove` (`StoreEditor`) and `delete` (`SnapshotDeleter`) work in an order that leaves a
consistent store at every step, so an interrupted run is finished by running it again. Each
editing command is recorded first (`UnfinishedEdit`: `private/unfinished-edit.json`,
written whole and on the disk for good before anything changes, deleted when both sections
are done; in `private/`, as patterns and texts may name a player): what was asked (the
snapshots, patterns, `rewrite`'s texts and options, `apply-private-rules`' rules as lines,
read from the rule files at the start), so it is finished even if nobody runs it again: the
next backup (`SnapshotCreator.create`, under the write lock, before it reads anything) and
the next edit finish it first, as it was asked. A `delete` folds a recorded delete as
forced as itself into its own run, and any other command the same edit cut short (compared
without what the record keeps on the side: its start, compaction, seed, and what a rewrite
changed); any other recorded edit is finished before. A backup that cannot finish it warns,
goes on, and tries again next time. A command that stops before it has changed anything
(a move that would leave copies behind, a rewrite that fails before its rows are committed)
takes its record away again: there is nothing to finish. Commands that only read the store (`list`, `restore`,
`verify` and the like) say that an edit was cut short and leave it: the store restores
meanwhile. Each edit refuses to begin while the store holds a snapshot whose manifest is
missing ([missing manifests](#missing-manifests)).

1. They read every snapshot that stays, as it will be: what each names of the paths in
   question (for `delete`, everything), including the removed-chunk markers of chunk range
   backups, the region files' timestamp tables and re-saved values. `Collector` holds this
   compactly: per region a set of longs (chunk and version, `LongSet`), per file a set of
   versions.
2. The manifests change first. `remove` writes new payloads for the changed snapshots and
   for every snapshot whose payload is, or is based on, a changed one's, under new names,
   rewrites each manifest to name its new payload (with the edit note), and only then
   deletes the old payloads (`PayloadEdits`). `delete` deletes the snapshots' manifests and
   private files, then does the same for the snapshots that named their payloads. From here
   on no snapshot names a version about to go. A chunk range backup shares the private
   snapshot of the one before it. If `--snapshots` chooses one of two that share, the chosen one
   gets a private snapshot of its own first (`StoreEditor.privateParts`), so the other keeps its
   private files.
3. `Collector` goes through every stored file and region file in question, one at a time.
   For each chunk (and each file, with the rows of other files built on it, directly or
   through a deleted version of another file), in one
   transaction: every version no snapshot names is deleted, except one that a kept version
   is built on (a diff or append diff of it, a version with the same content, another
   file's append diff of it). That one becomes a **placeholder**: an empty diff (for a
   file, an empty append diff) of its nearest kept ancestor, holding no data, and each kept
   version built on it is computed again against it, checked as on backup, and kept if
   smaller than the whole version, else stored whole. Its row keeps its place in the tree,
   at no greater depth, so neither what is built on it nor later backups' versions get
   longer chains (jump bases number a chunk's or file's rows since its last full version).
   Where a chain starts at a deleted full version (no kept ancestor), that version stays a
   full version holding the first version built on it, which becomes an empty diff of it,
   and the others are computed against it. A deleted version nothing is built on becomes a
   placeholder too when it lies in that latest run with a row left after it, so no row
   there loses its place (a gap would shift later backups' bases, and over many deletions
   lengthen their chains: by up to 15 versions in a simulation of 200). A chunk placeholder
   records no content hash: nothing names it, and each version built on it records its own
   and is checked against it as rebuilt. Only when a chain is broken, cannot be rebuilt
   exactly, or a placeholder's base already has 40 versions to read, is the first version
   built on it stored whole and the others computed against that one. A large version
   built on a deleted one is stored whole in parts. Then the parts no large file names and
   the region entries with nothing left are deleted.
4. Free pages are given back (stores made with incremental auto-vacuum) and the
   write-ahead log is truncated. Then the store is compacted unless `--no-compact`: `VACUUM
   INTO` a new file beside it, which replaces it (the old file stays intact until then).
   That needs free space about the size of what the store holds, and is skipped with a
   warning without it. The old file's write-ahead log is deleted before the swap, and only
   when empty (a log left beside the new file would be replayed onto it); one still in use
   by another connection skips the compaction with a warning.

`delete` records the next snapshot number in `store_meta` (`next_version`) when it deletes
the latest snapshots, before any manifest goes, so numbers are not used again; a backup's
previous snapshot is the latest one there is. Cut short after the manifests went, the
snapshots are gone but not what only they named: `delete` takes a number below the next
one whose snapshot is gone as such a run to finish (`deleteSelection`), and erases what no
snapshot names, up to the last number a snapshot took (rows above it are a failed backup's,
which the next takes over), the private section's too. Each run also deletes the payload files
no manifest names (`PayloadEdits.dropUnnamed`), as every edit's end does. Finishing a delete
whose snapshots were already gone, a remaining snapshot whose payload was a delta based on a
deleted one's keeps it as its base (a run that went through gives it a payload of its own).
Keys are compared as stored.

### Rewriting

`rewrite` (`StoreRewriter`) finds the versions holding OLD with `find`'s search
(`StoreSearch`), which refuses to go on if a version cannot be read, as it could not be
sure to find them all. For each chunk and file that holds it, it goes through the versions
from the first one holding it, oldest first, and stores again, under the same numbers, each
one that changed and each diff whose base was stored again: as a diff of the same base
where an exact one is found (chunk diffs checked against the base's new chain, as on
backup; NBT file diffs; append diffs if the file still only grew), else whole. A version's
old content is rebuilt through its chain as it was: a row that a later version is built on
is kept in memory, as stored, just before it is replaced, so memory holds those rows
(mostly small diffs), not every version. NBT must write back exactly as read, or the
rewrite stops before changing that chunk or file. Files over 64 MiB are rewritten whole, in
parts, as they stream, newest version first so each is read through its old chain; the
parts they no longer use are deleted. `SAME_AS` rows follow the version they name. Then
renamed files: the rows naming them (`SAME_AS`, another file's append diff) get the new
name, then their rows. Last, the payloads: renamed keys, and the whole-file hashes dropped
from region entries with rewritten chunks (so the next backup reads them again rather than
taking the entry over), with the edit notes. Deleted and replaced bytes are overwritten as
with `remove`. A player's UUID is replaced in each form the search finds it (`Replacement`:
text with or without dashes, and each form NBT keeps a UUID in).

The rows (chunks, files, renames) are stored again in one transaction per section
(`BackupStore.holdCommits`; undone on a failure, `abandonHeld`): a version's diff is only
right with the base it was computed against, so none may be committed without the rest.
Just before the commit, what changed (chunk and file versions, renames) goes into the
record (`changed_main`, `changed_private`), and the edit notes take the record's time
(`note_at`). Cut short, the rewrite run again (or finished from its record) finds the rows
not yet rewritten, adds what the record says an earlier run changed, renames what is not
renamed yet, deletes the large-file parts no version names (an earlier run's replaced
ones), and writes the notes, replacing a note of the same time and action, so each
snapshot is noted once. The private section is rewritten under the store's write lock too.
Random replacements (`--random`) are drawn from a 32-byte seed the record keeps: each
match's text from HMAC-SHA256 of the match under the seed (bytes past the last whole
multiple of 26 or 10 drawn again), a random UUID likewise, so the same match gets the same
replacement whatever order a run meets it in, and a rewrite finished later makes the same
ones.

`find` and `rewrite` look into files: NBT (also inside gzip), gzip files that are not NBT
(old logs), region files stored as files (each chunk's NBT), and zip files (not jars), each
entry as a file of its own (`ZipEntries`). A zip over 64 MiB (a zipped world) is read as
it streams: its entries up to 64 MiB are held one at a time, larger ones are searched, and
rewritten, as they stream (byte for byte; a stored entry rewritten that way becomes
deflated, as a stored entry needs its checksum before its bytes). A rewritten zip or
region file keeps its entries, their order, times and methods (a region file gets fresh
sectors).

### Moving between the sections

`move-private` and `move-main` (`SectionMover`) move paths between the store itself and its
private section in every snapshot. Both sections number a version by the snapshot that stored it
(a private snapshot takes its snapshot's number), and a snapshot keeps a path in one section
only, so a path's versions in the two sections never share a number: its rows move as they
are (`BackupStore.copyRowsFrom`: files with the large-file parts they name, region files
with their chunks, timestamp tables and re-saved values), diffs and chains unchanged, and
nothing is computed or checked again. Where a path's history alternates between the sections
(the rules changed), its versions from both end up side by side in one, each still built on
its own base. The one exception is a moved version stored as a reference to another path
that stays behind (`SAME_AS`; a renamed log's append diff): it is stored whole where it
goes. Versions that stay and refer to a moved one are the source section's to settle, as
`remove` does.

The order keeps the store consistent at every step: the rows are copied (one transaction
per path; a row already there must be the same, as an interrupted move leaves it); the
target section's snapshots name them (a main snapshot that had no private section, or shared an
earlier one's, gets a private snapshot under its own number, starting as a copy of the
shared one; payload rewrites as for `remove`, merging each entry: a live entry wins over a
removal marker, and the same entry in both sections is fine); the moved entries are checked
deep where they now are (`Verifier.verifyPaths`); a main snapshot with a new private
snapshot is made to name it; and only then does the source section lose the paths, through
`StoreEditor` and `Collector` with the edit note `"moved"`. Interrupted anywhere, a path is
at worst in both sections with the same content, which restores the same, and moving again
finishes. Finishing a move cut short after the source section's snapshots stopped naming the
paths, there is nothing left to move, and what is left of them in the source section is
erased as `remove` erases (`finishing`).

A snapshot sharing an earlier one's private section (a chunk range backup names its base's)
goes on sharing it when the entries it moves are exactly those the earlier snapshot moves
into it (`sameAsShared`). Otherwise it gets a private snapshot of its own, starting as a
copy of the shared one's listing.

`move-private` is refused before anything is written when versions of paths that stay in
the store itself hold what moves (`copiesLeftBehind`): stored references either way
(`BackupStore.crossFileReferences`), and versions with the same content hash as a moving
version, in one pass over the files table. Empty files do not count; region files are not
compared. `--leave-copies` moves anyway; a moved version stored on a path that stays is
then stored as a reference to the same content in the target section where there is one
(`findSameContent`), else whole. `move-main` runs the same check the other way and only
reports what it finds (`Result.copiesLeft`).

`apply-private-rules` decides each path by `Compiled.isPrivate` of the rules
`SectionMover.privateRuleLines` assembles: the latest snapshot's recorded rules
(`Manifests.POLICY_RULES_KEY`: every backup records `ScanPolicy.rules`, the deduplicated
list it compiled, in its private data, per folder for a snapshot of several folders) or
this version's defaults, then rule files, then `--private` patterns as `?` rules. These
lines are what its record keeps. It runs the move into the private section first, then the
one out of it, both under one hold of the write lock and one record.

## Mirrors

`backup --mirror DIR` (the mods' `mirrorFolders`, through `mod-mirror` in the background
after each backup: [mod-interface.md](mod-interface.md#mod-mirror)) brings a mirror of each
store up to date (`MirrorSync`): `DIR/<store folder name>`, and the game folder store's at
`DIR/_gamefolders/<name>`, as in the backup folder, so the world manifest's link to its
game folder store leads to the mirrored one. A mirror is a store: its tables, rows and
snapshot files are the store's, its `store_meta` too (the same `store_id`) with
`mirror_of` (whose mirror it is) and `mirror_state` (what the last sync to finish reached).
The private section (`private/store`) is synced as a store of its own, with
`private/snapshots`. Last come the logs (the files of `private/logs`, and of the mods'
status files under `notify/` those of runs that failed, which the mods keep for good, not
those of runs that succeeded nor progress files), for troubleshooting if the store is lost,
and the copy index: a log
only added to since the last sync gets the bytes added (the mirror's copy ends as the
store's does at that length, its last 4 KiB compared), any other file changed is copied
whole, and one the store no longer has (a month's log compressed into its `.gz`) is
removed. Neither is needed to restore, and a failure to copy them is reported in the
sync's line without failing it. What users see: [storage.md](storage.md#mirrors).

A sync keeps space free on the mirror's drive as a backup does on the store's
(`SpaceGuard.forMirror`): what the backup kept (`backup --mirror`), or for `mod-mirror` 1 GB or
a tenth of the newest snapshot's `source_size`. It looks before making a new mirror, whose size
it knows (the databases' pages in use and the snapshot files), and before each batch of rows
(2,000 rows or 64 MB); stopped there, it is as a sync cut short. A mirror already up to date
writes nothing and is not refused. The sync after an edit keeps none, as what the edit erased
goes from the mirror only after what is new is copied. Nor does a sync that compares the whole
mirror with a store that is no larger, as it cannot make the mirror much larger.

The snapshots the store holds (`store_meta` `snapshots`, [missing manifests](#missing-manifests))
reach the mirror in two steps: with the rows, only those both hold (a new mirror starts with
none); after the snapshot files are copied and removed, the store's. So a sync cut short
never leaves the mirror holding a snapshot whose manifest it lacks, which it would take as
lost. The store's record of an edit cut short (`private/unfinished-edit.json`) is copied
before anything else and removed after everything else: a mirror whose rows are part-way
through an edit says so (as the store does), and finishes it if it is ever used as the store.

**After an edit.** The command-line edits (`Main.syncMirrorsAfterEdit`) sync, once done and
not a dry run (and not with `--no-mirror`), each `--mirror DIR` (as `backup --mirror` lays it
out: `_gamefolders/` for a store whose latest snapshot is a game folder's) and the mirrors
the store's game lists (`GameMirrors`): its backup folder is the store's parent (above
`_gamefolders/`); its game folder the one that folder names in
`dragonbackup-game-folder.txt` (a backup folder outside the game folder), or one of the four
folders above it whose settings (`config/dragonbackup/dragonbackup.json`, or
`plugins/DragonBackup/` on Bukkit) keep their backups there (`store-location.json`'s
`in_use`, else `backupStore` resolved as the mods resolve it). Each `mirrorFolders` entry is
placed as the mods place it (`StoreLocation.mirror`, kept the same; `StoreMoveTest` checks
they agree), and only a mirror that exists is synced: a new one is made by the next backup.
The mods record their game folder in a mirror folder's folder for it once a sync has made it,
as for `backupStore`, so two game folders of the same name get folders of their own.

**What a sync copies.** A store records a new `change_mark` in `store_meta` before it first
deletes or changes a row in place, or compacts (`VACUUM INTO` may number rows anew), in the
same transaction, one for every transaction that does so (`BackupStore.markChanged`; `recover`
sets one too), so a sync that runs between two of an edit's transactions is followed by another
that sees the second. A backup only adds
rows, and SQLite numbers each new row, and each row written again by `INSERT OR REPLACE`,
after the highest: while the store's mark is the one the mirror last synced at (and its
format the same), the rows numbered above the highest then are all that is new, and only
those are read and copied. Otherwise (after an edit, a compaction, a cut-off backup's rows
deleted, or a sync cut short before it recorded its state) every table is compared row by
row in key order, data included: what the mirror lacks or holds otherwise is copied, what
the store no longer has deleted; the space is then given back and the mirror compacted, as after
an edit of the store. That reads the whole mirror, once after each edit. A
mirror is a store and can be edited itself: its `change_mark` is then set as any store's,
and its `mirror_state` removed in the same transaction, so the next sync compares it whole
and makes it the store's again (the editing commands warn that it will).

**Without the store's write lock.** The store is opened read-only: its snapshot files are
listed first, then its rows read in one read transaction (a new mirror is the store copied
whole by `VACUUM INTO`, which reads one too). A snapshot's rows are committed before its
files are written, so every snapshot listed has its rows in what is read; a backup or edit
meanwhile is seen by the next sync. A store on a network drive, which keeps the rollback
journal, cannot commit while a sync reads it: there a backup waits for a running sync.

**Order.** A folder that is not this store's mirror is refused before anything is written.
The private section first (a main snapshot names its private one), then the store: rows copied
(committed in batches), then new and changed snapshot files, payloads and private values
before the manifests that list the snapshots (each written beside its place and moved into
it; a file is the same if its size and modification time are, as a copy takes its
source's), then snapshot files the store no longer has removed (manifests first), then rows
it no longer has. Cut short anywhere, the mirror still restores every snapshot it lists.
While the store holds a snapshot whose manifest is missing, no snapshot file is removed from
the mirror, which keeps that snapshot's ([missing manifests](#missing-manifests)).
Nothing is forced onto the disk beyond SQLite's own commits: after a power cut the newest
copies may be lost, and the next sync puts them back. A new mirror's database is written
beside its place, records `mirror_of` and its state, and only then takes its place.

**Refused.** A mirror inside the store or the store inside it; a folder that holds other
files; a store that is not a mirror; another store's mirror. A failed sync is a warning
(the mods: a chat line, also when scheduled backups are quiet; the notification's
`mirrors` list), never a failed backup. A backup into a mirror makes it a store of its own
(`mirror_of` removed, with a warning), which its store's syncs then refuse.

**Damage on either side: the sound copy wins.** A sync only adds what the store added,
except in a whole comparison, where a row changed in place (an edit's, or damage on either
side) is copied over the mirror's only if the store's passes its check (`RowCheck`, given by
the `cli` layer: a chunk or file version checked as `verify --deep` checks it); one that
fails is reported (`storeDamaged`), and the mirror keeps its own. Rows the store lacks are
deleted from the mirror, except at the first sync after a `recover`, whose change mark is
also its `recovered_mark`: then they are rows the store lost, and the mirror keeps them.

**The rolling check** (`mod-mirror --check-every N`, `mirrorCheckEvery`, 24 by default;
`MirrorCheck`) checks an Nth of the mirror after each sync, holding its lock, so that all of
it is checked once every N syncs in pieces, as the rolling read reads a world's files again
an Nth at each backup; however long since the last sync, a slice is the same size. Two
cursors go through it, kept in the mirror's `mirror_check`: the stored data and the private
section's. Each slice (`RollingCheck`) takes whole region files and files in path order, the
mirror's and the store's together, until their stored bytes (`BackupStore.storedBytes`: a
region's rows, a file's versions with a large file's parts and a jar's share of its jar
groups, each once) reach an Nth of the database's used bytes. For each, every stored version
is rebuilt through its diff chain and checked against its recorded hash as `verify --deep`
checks it, each region's timestamp tables and re-saved chunks' rows are read, and the
versions it holds are compared with the store's (`BackupStore.versionKeys`, from the primary
keys' index alone): a version the store holds must be in the mirror. No manifests are
needed, as each row records its own hash, and the comparison finds what the rebuild cannot,
rows that are missing. Recorded hashes are not compared between the two: SQLite keeps them
after the row's data, so reading the store's would read all of its data too, doubling the
pass, and a mirror row whose data and hash agree with each other but not with the store's
is no damage a disk does (a whole comparison, after an edit or damage, compares every
column). The version lists come from the index too (`BackupStore.chunkVersions`), for the
same reason. Since the mirror
holds every version the store does, and the same manifests (compared as each pass starts,
below), every snapshot's references hold in the mirror as they do in the store, so the snapshots' reference check (`verify` without `--deep`, which reads
each manifest and looks up every version it names: on a world of 486,000 chunks about a
second a snapshot, for each snapshot) is not needed. The store is read without its lock, so a
backup may add rows after the sync: the comparison takes only the store's rows the sync read
(`MirrorSync.syncedRowids`: rows have rowids above the highest it read), and none while the
store has changed in place since (its change mark differs), until the next sync. New and
changed data needs no list of its own: rows a sync adds, or an edit changes in place, are in
some region file or file, which is checked whenever its cursor reaches it again, within a
pass. A cursor that reaches the end waits for the other; then the pass has ended
(`mirror_verified`: when, and what it found), and the next slice starts a new one by comparing
the snapshot files with the store's (`MirrorSync.compareFiles`): a file both have and a sync takes as the same (size and time)
but whose bytes differ was damaged on one side. Payloads are gzip (their CRC checked to the
end) and top-level manifests JSON (parsed): if only the store's reads, it replaces the
mirror's; if only the mirror's, it replaces the store's (`replaceDamaged`, under the store's write lock;
while a backup or edit holds that, it is only reported); if both read (a damaged note or time in a manifest, which no hash covers) or neither
does, both are left as they are and it is reported. The logs, the failed runs' status
files and the copy index, which record no hash, are compared the same way (`compareLocal`):
a mirror's copy that no longer reads (a status file's JSON, a `.gz` log's CRC) is replaced by
the store's that does, and one that differs while both read is reported and left on both
sides, as nothing says which is sound; the user compares them. A sync, not the check, copies
a file the store changed other than by adding to it whole, as it cannot tell such a change
from damage. A slice that finds damage clears the mirror's
sync state, so the next sync compares it whole, and the first failing version is checked in
the store to say whether the store's copy is sound; the slice after that sync checks the
damaged region files and files again first, once, so a repair is confirmed at once and damage
the store shares is not reported at every sync. On a 2.6 GB mirror (an M3 Pro) a sync with
a whole pass took about 5.5 s, against 4.2 s for `verify all --deep` and 0.4 s for the sync
alone; a sync with a 24th took about 0.8 s. A store found
damaged is checked all through at once and repaired (next section). Tests:
`test_mirrors.py`.

## Damage in the store

A disk can change stored bytes without SQLite noticing. A backup does not notice either: it
compares the world with recorded hashes and never reads the data they were taken from, so nothing but a check
of the stored data finds it, and versions stored as changes against a damaged one are lost with
it.

**The check** (`mod-mirror --check-store-every N`, `storeCheckEvery`, 24 by default;
`StoreCheck`) runs in the background after each backup, after the mirrors' and in the same
process, and with `RollingCheck` as they do: an Nth of the store's data and of its private
section's, by region file and file, every version rebuilt and compared with its recorded hash.
Where it is, is in `private/store-check.json`, written once this time's part, and the full
check after damage, have ended: cut short (the game's launcher or the computer closed), the same
part is checked again after the next backup. It cannot be one with the mirror's: a mirror is a
copy on another disk, and reading it says nothing about the store's. Nor with the rolling read
of the world's files, which compares the world with the hashes the store recorded and reads none of the stored data
they belong to. It takes no lock, and as it
starts once the backup has ended, it adds nothing to a backup's time. On a 6.8 GB store (an M3
Pro) a 24th took one thread about 8 to 12 s, and the first, with most of the small files, 25 s; all
of it at once, after damage, took about 4.5 minutes. A
backup of its unchanged 8.5 GB world started during a check took about 2.3 s instead of 1.7 s.

**Damage not known yet** makes it check everything at once (`StoreCheck.all`), also when a
mirror's sync was what met it. This reads without the lock as well; then the region files and
files that failed are checked once more under the write lock, with whatever a backup stored on
top of them meanwhile, and their damaged versions are listed in the section's `store_meta`
(`damaged_versions`, `StoreDamage`). Because the check rebuilds each version, the list has what
is damaged and everything stored as a change against it, but not the versions on other branches
of the tree of changes. `read_all_next` is set and the copy index deleted, so the next backup
reads the whole world.

**From the mirrors.** Before anything is listed, still under the write lock, each mirror given
(`--mirror`) is asked for the damaged versions those before it could not mend. A version that
passes the check in the mirror is sound there, so the rows it is made of (its own, a large
file's parts, a jar's groups) replace the store's (`MirrorSync.repairFrom`), but only where the
data is all that differs: a row whose recorded hash or form is another was changed by an edit
the mirror has not had yet. Then the versions are checked again in the store, and those still
damaged go to the next mirror. If none is left, nothing is listed and no backup is needed.
What stays listed is looked for in the mirrors again after each backup, as one may not have
been connected.

**The next backup** (`SnapshotCreator`), which the mods start at once if anything is left, treats a listed version
as if it were not there: it is not taken over as unchanged, no change is stored against it, and
nothing refers to it as the same content. For each it has two ways:

- The world still has exactly what was stored whole (its hash is the recorded one): the row's
  data is written again in place (`BackupStore.repairChunk`, `repairFile`, and a large file's
  part likewise), or, for a jar stored by entries, a large file's list of parts or a reference
  to another file, the content is stored as a new version and the damaged row made the same
  (`repairFileFrom`). That repairs every version built on it, in earlier snapshots too.
- Otherwise the chunk or file is stored whole once, as a new version. It starts a new tree of
  changes, so nothing after it leads back to the damage.

What fails still stays in the list (`StoreDamage.remaining`), so that the check does not tell of
it again, and restoring a snapshot that needs it says which chunk or file is damaged. Snapshots
are not marked or failed: the new one is sound, and the older ones hold everything else. A
mirror needs no new comparison after a repair in place, as it has the same bytes already, but
does after `repairFileFrom`, which may store other bytes for the same content.

Tests: `test_store_check.py`; in game `test_damage_in_the_store_is_an_error_and_a_backup_repairs_it`
(`test_fabric_server.py`).

## Damaged and crafted stores

A few MB of deflate can inflate to many GB, so every stream the engine inflates has a
bound, and a stream that goes past it fails at once ("inflates to more than ... (damaged,
or made to fill the memory)") instead of when the engine runs out of memory. Where the
store records a length, that length is the bound: a file's full version its size
(`files.size`), a large file's part 8 MiB (`LargeFiles.PART_SIZE`), a region's timestamp
table 4 KiB, an LZ4 block 32 MiB (lz4-java's largest). Elsewhere (chunks, diffs, gzip
members together) it is `Compression.MAX_INFLATED`: a quarter of the engine's memory, at
least 64 MiB, as anything larger could not be worked with anyway. Manifest payloads are
read as a stream; the engine's memory stays their bound. A manifest whose sections, or a
region's chunk keys, are not what a backup writes is refused as damaged, by snapshot
number.

`tools/fuzz_store.py` makes damaged and crafted copies of a small store and runs
`verify --deep`, a restore and an edit on each ([testing.md](testing.md)). Two changes it
cannot catch, as nothing records a checksum of them: a region's timestamp table, and a
chunk diff's compression code. Either restores as changed: the same chunks, with other save
times, or compressed another valid way. A rebuilt region file is not the backed-up file
byte for byte, so its whole-file hash cannot stand in.

`recover` (`StoreRecovery`) rebuilds a damaged `store.db` from what can still be read of
it. SQLite's own recovery needs an extension the bundled library is built without, so rows
are copied one table at a time into a new database with the same schema: in rowid order, a
batch at a time, and around damage one row at a time; where the way to the next rows is
itself damaged, the copy probes ahead for the first rowid it can reach again. Rows on
damaged pages are lost; everything else keeps its rowid, so region ids still match their
chunks.

## Properties

The engine and the mods read a few Java system properties, all for tests and measurements;
no setting needs one. Give them before `-jar`: `java -Ddragonbackup.rereadEvery=3 -jar ...`.

| Property | Default | What it does | Used by |
|---|---|---|---|
| `dragonbackup.rereadEvery` | 24 | The rolling read's number of backups; 0 marks nothing. | `tests/ci` (conftest, `test_copy_index`, `test_file_times`, `test_import_command`) |
| `dragonbackup.zlib` | unset | `other`: stand in for a JVM whose zlib writes other bytes; `port`: use `ExactDeflate` where Java's zlib is standard. | `test_jar_storage`, `test_resaved_chunks` |
| `dragonbackup.freeSpace` | the disk's | Bytes free, as compaction sees them. | `test_store_editing` |
| `dragonbackup.testCompactSwapFails` | false | The compaction's swap fails. | `test_jar_storage` |
| `dragonbackup.readRetrySeconds` | 300 | How long reads that time out are tried again. | measurements by hand |
| `dragonbackup.pageSize` | 65536 | Page size of new stores, in bytes. | measurements by hand |
| `dragonbackup.testSaveDelayMs` | 0 | The mods: the save before a backup takes this much longer (set on the server's Java). | `tests/server/test_watchdog.py` |

Environment variables the tests read are in [testing.md](testing.md).

## Measurements

Measured on a 12-core Apple M-series Mac with JDK 21 unless said otherwise, one run at a
time. Totals vary by up to 15% between identical runs on this machine, so versions are
compared back to back.

### Speed

A 5.5 GB modded 1.7.10 world with 1.18 million chunks, 7 snapshots (2026-10-04). Every
thread count stores exactly the same data.

| | 1 thread | 2 | 4 | 8 |
|---|---|---|---|---|
| First (full) backup | 9-11 s | 10 s | 9 s | 9-10 s |
| 6 incremental backups (total) | 51-53 s | 34 s | 33 s | 31-36 s |
| Slowest incremental | 14-15 s | 9 s | 8 s | 7-9 s |
| Check of an incremental (what the mods run) | 4-10 s | 3-6 s | 2-4 s | 2-4 s |
| `verify all --deep` | 44-47 s | 24 s | 25 s | 17-18 s |
| Restore | 58-60 s | 30 s | 22 s | 13 s |

- **The first backup** decompresses nothing. It is bound by reading the world and writing
  3.5 GB into the store, so more threads do not help.
- **Incremental backups** decompress and diff only chunks in changed region files whose
  bytes changed. Beyond about 4 threads the fixed per-backup work dominates: reading and
  hashing every region file, and the single writer. The mods default to a quarter of the
  cores for backups, from 1 to 4: in singleplayer on this Mac, 6 threads made the game's
  longest ticks longer (62-94 ms with 2; 145-187 ms with 6, on a 6 GB world), while on a
  server there (a 5.6 GB world compressed whole: 21.8 s with 2, 18.9 s with 3, 16.3 s with
  6) and on a 16-core Windows machine in play (6 threads: about half the time) ticks stayed
  as they were. Restores, during which nobody plays, get half the cores, at most 8.
- **Restores** spend most of their time recompressing chunks rebuilt from diffs, at zlib
  level 6, as Minecraft does, so restored chunks get their original bytes back. A
  long-played world, with most of its chunks stored as diffs, takes longer per gigabyte.
- **Deep verification** hashes full chunk versions as stored and rebuilds only diffs.

### Six years of a modded server

Every copy of a modded 1.7.10 Forge server kept from April 2019 to December 2025 (hourly,
daily, weekly and monthly copies of the server folder, plus the zip backups a backup mod
made on the server), imported with `import --skip-unreadable-sources --restore-check` on a Linux
machine.

| | |
|---|---|
| Sources found | 543: 218 world folders and 325 zips |
| Unreadable (skipped) | 112 zips cut off while they were copied: 4 archives, each in many copies |
| Imported | 431 worlds of 3.1-8.6 GiB, 2,380 GiB in all; 315 identical to the one before. Of the sources, 147 are distinct copies (82 world folders, 57 zips from a backup mod, 8 others); the rest repeat them, so their snapshots store nothing new |
| Dragon Backup's store of the world | 6.9 GiB (1.7 million stored chunk versions) |
| Dragon Backup's stores of the world and the game folder, together | 7.6 GiB |
| The server's rsnapshot backups of the world, for comparison (each unchanged file stored once, measured with `du -sch`) | 36 GiB for its 82 copies of the world folder: about 0.34 GiB per copy beyond the latest world's 8.6 GiB, an average over copies made hours to weeks apart. Copies of the zips a backup mod made are left out, as rsnapshot stores each new zip whole. |
| Dragon Backup's hourly backups of the 8.5 GiB world (last day) | 13 s each, about 450 KiB added, in hours when little changed: a rough baseline, not a bound. Exploring stores every new chunk whole, and mods that change the world on their own add more. |
| Dragon Backup's backups of a copy identical to the one before | 2.7 s each; each adds 2-3 KiB (its manifest) |
| Total time | 6 h: extracting zips 1.9 h, backups 1.6 h, validation 0.5 h, restore checks 0.6 h, `verify all --deep` 1 h |

Every snapshot was validated against its source and restored in memory to be compared byte
for byte; the final `verify all --deep` passed with no errors. What the space in
Dragon Backup's store of the world is used for (6.5 GiB stored in all):

| | Stored | Share |
|---|---|---|
| Chunks stored the first time they appear (the world grew from 377,000 to 1.16 million chunks) | 5.96 GiB | 92% |
| Diffs of changed chunks (543,000, 410 bytes on average) | 0.21 GiB | 3% |
| Changed chunks stored whole (16,000, 6.6 KiB on average, where a diff was not smaller) | 0.10 GiB | 1.5% |
| Other files (level.dat, data/, mod data) | 0.20 GiB | 3% |
| Snapshot lists (manifests and payloads) | 0.03 GiB | 0.5% |

So the store grew with the world, not with the number of backups: changes to chunks already
stored, across all the copies, took 5% of it, and almost all the rest is terrain explored for
the first time, which any backup keeps once. The 88 server folders went into a game folder
store. Replayed as 45 snapshots of mods, configs and logs that grow and rotate, the ways of
keeping files described under [Files](#files) took that store from 1,737 MB (each changed
file stored whole) to about 380 MB, and what its 44 later snapshots added from 1,346 MB to
8 MB.

### Five months of hourly backups

A modded 1.7.10 singleplayer world, played on Windows and backed up every hour of play from
May to September 2026 by test versions, 279 snapshots. The world grew from 2.30 to 3.94
million chunks.

| | Stored | Share |
|---|---|---|
| Chunks stored the first time they appear | 15.14 GiB | 83% |
| Diffs of changed chunks (6.0 million, 267 bytes on average) | 1.49 GiB | 8% |
| Changed chunks stored whole (125,000, 4.6 KiB on average) | 0.55 GiB | 3% |
| Other files | 0.01 GiB | 0.1% |
| Snapshot lists (each written whole by those versions) | 1.07 GiB | 6% |

The database's records of the 10 million stored versions take the rest of its 20.6 GiB.
With payload deltas the snapshot lists take 230 MiB instead of 1.07 GiB (those 279 lists
written as the engine writes them now).

### Diff threshold

A changed chunk or file is stored as a diff only when the diff is smaller than
`diffThreshold` (0.5 by default) times the whole version. `tools/threshold_sweep.py` backed
up the same snapshots with diffs off and thresholds 0.3 to 1.0 (2026-10-27, macOS; Linux
gave the same sizes):

| Series | Diffs off | 0.3 | 0.5 | 1.0 | Diffs kept at 0.5 |
|---|---|---|---|---|---|
| Modded 1.7.10, 5.5 GB (7 snapshots) | 4,429.8 MB | 4,348.1 MB | 4,347.4 MB | 4,346.7 MB | 19,092 of 19,617 |
| Generated 1.21.11 (8 snapshots) | 4.7 MB | 3.1 MB | 3.1 MB | 3.1 MB | 375 of 379 |
| Generated 1.7.10 (8 snapshots) | 4.0 MB | 3.6 MB | 3.6 MB | 3.6 MB | 127 of 127 |

Between 0.3 and 1.0 the stores differ by 0.03% at most and the times only by noise; diffs
against none cost about 10% more backup time and 30% more restore time. Diffs saved just
1.8% on the modded world because its incrementals are mostly new terrain, but they matter
for hourly backups of a world being played: on a tester's 58 hourly 26.3 backups a typical
snapshot added 5.1 MB with diffs against about 20 MB without. So the default stays 0.5, one
threshold for chunks and files.

### Page size, measured

| Page size | Store of the 5.5 GB modded world (4.15 GB of stored data) |
|---|---|
| 4 KiB | 5.12 GB |
| 16 KiB | 4.86 GB |
| 64 KiB | 4.36 GB |

Backup speed was the same with every page size, and restores a little faster with larger
pages. The 12 generated series (small worlds, mostly diffs) grew 16% less with 64 KiB
pages: 3.08 MB against 3.67 MB in total, smaller in 11 of 12.

### Diff dictionary, measured

How well one dictionary generalizes was measured leave-one-out: built without a world, then
used on it. A dictionary brought diffs to about 43% of the bytes zlib alone gave them on
average (15-68% by world: worlds whose diffs are mostly raw light and block arrays, which no
dictionary can predict, gain least). The compact layout, with a dictionary trained on it,
took them to 82% of that overall (70-95% on most worlds); superflat worlds, where almost
every diff only sets `LastUpdate` and is a few bytes either way, grew by about 2 bytes a
diff. Alternatives measured on the same diffs:

- **A dictionary per store,** built from its own first diffs: about as good, but the first
  incremental and NBT file diffs gained nothing, and every store had to keep and look up its
  own dictionaries.
- **A dictionary per era** (numeric ids up to 1.12, palettes 1.13-1.17, 1.18+): no better
  than one for all versions.
- **zstd:** 90-100% of zlib's size without a dictionary, 26-51% with a 128 KiB one: no
  better than zlib with a dictionary, and it would need a native library in the mods.
- **A dictionary of strings only** (every string in the diffs, scored by how many worlds'
  diffs hold it): worse (71% against 50% of no dictionary), as the trainer's segments also
  hold the binary framing around strings (msgpack headers, operation codes, common values).

### Files not read again, measured

On a Mac SSD with a warm cache, 2 threads, backup and check, skipping against `--read-all`
(2026-11-15): a modded 1.7.10 world of 6-9 GB, five snapshots, months apart then an hour
apart: about the same where months passed (60 against 60 s, 43 against 46 s: diffs take
the time), 13.1 against 17.9 s and 7.0 against 12.8 s an hour apart (8.5-8.9 GB not
read). A tester's 26.3 world of 1.4-2.1 GB, five snapshots one to three hours apart: 4.6
against 4.7 s, 14.0 against 15.7, 6.5 against 7.0, 15.1 against 15.7 (70-85% not read: a
world in active play spends its time on changed chunks). Disks slower than this one, or
Windows' scanning of each opened file, gain more. Reading everything once a day in one
backup made the first backup of a day's play three times as long, which the rolling read
spreads over 24.

### Live logs, measured

A backup stores what was added to `latest.log` since the last one, compressed, so the live
log costs about what its rotated `.gz` costs a session later:

| Sample | Cost of keeping `latest.log` |
|---|---|
| A NeoForge 1.21.1 pack, one session replayed three times, a backup every 1 or 5 minutes | 153-197 KB per session (the session's log as gzip: 161 KB); `debug.log`, kept too, about 1.6 MB per session |
| A Forge 1.7.10 pack, 150 server and 436 client sessions | 0.27 MB and 20.6 MB in all, the size of their rotated `.gz` files |
| A vanilla 1.14.1 client, 24 sessions, a small world backed up after each | 1.5 KB more per backup, next to 335 KB for the world and 44 KB for the rest of the game folder |
| A lightly modded 1.21.11 client, 3 sessions | 42 KB per session |

Small worlds are where the log weighs most, and it stays a few percent of a backup, except
after a session that logs an error over and over, which adds about that session's log as
gzip once.

### Jars, measured

A large public modpack over eight consecutive releases (about 450 jars). In the jars that
changed and had an older version, 95.5% of the entries and 89.8% of the compressed bytes
were the same as in that version.

| Stored as | First release | 7 updates | Total |
|---|---|---|---|
| Whole jars | 1,274 MB | 2,386 MB | 3,660 MB |
| Each entry once, compressed as in the jar | 1,114 MB | 290 MB | 1,403 MB |
| + Deflate 9 in 4 MiB groups | 970 MB | 273 MB | 1,242 MB |
| + diffs against the older version (with headers as entries) | 971 MB | 165 MB | 1,136 MB |
| The engine: new entries kept as in the jar, until recompressed | 1,131 MB | 174 MB | 1,305 MB |
| The engine, recompressed (`recompress-jars`, in the background) | | | 1,131 MB |

Times: the first backup 7.3 s (4.6 s storing whole jars), updates 4 to 9 s; restores 2.5 to
5.6 s while entries are kept as in the jar, 18 to 24 s once recompressed. Recompression took
125 s on one thread (1,262 MB of groups down to 1,089 MB). On the servers of four modpacks
(about 330 to 470 jars), where a backup also copies the world and game folder and checks
them, a first backup with every new entry decompressed took 45 to 106 s (10 to 31 s storing
whole jars) and an update 23 to 41 s (about 20 to 30 s).

`ExactDeflate` against Java's zlib and JZlib, on 3,318 jars (3.8 million entries, 8 GB
compressed) from eight versions of four packs:

| Deflate | Entries rebuilt exactly | Bytes |
|---|---|---|
| Java's zlib (Java 8, 17, 21 with their own; 26 with the system's) | 98.28% | 97.69% |
| JZlib as published | 97.94% | 87.95% (69.5% of entries of 32 KiB to 1 MiB) |
| `ExactDeflate` | 98.28% | 97.69% |

Choices measured on one large pack's two versions (1,584 MB as whole jars), total with
headers:

| Compression, 16 MiB groups | Stored | Compress CPU | Decompress CPU | In the jar |
|---|---|---|---|---|
| Deflate 9 | 908 MB | 55 s | 2.0 s | nothing |
| zstd 9 | 842 MB | 24 s | 1.0 s | 6.2 MB, native |
| zstd 19 | 812 MB | 540 s | 1.4 s | 6.2 MB, native |
| xz 6 | 798 MB | 529 s | 32 s | 164 KiB |

Deflate keeps the mod's jar as it is and runs in Java on every platform, and most of what an
update adds is removed before compression. On the same data:

- **Group size:** deflate looks back 32 KiB, so on the seven updates groups of 256 KiB,
  1 MiB, 4 MiB and 32 MiB took 437.8, 436.9, 436.6 and 436.6 MB. 4 MiB keeps single-file
  reads small.
- **Order in a group:** as read (each jar's entries together) 1,126.5 MB, sorted by file
  type and name across jars 1,143.1 MB, a group per file type 1,124.9 MB: not worth having.
- **Level:** deflate 6 took 0.26% more than 9 and a third less compression CPU (39 s
  against 59 s), so it is used. Groups do not record their level (inflating needs none).
- **Preset dictionaries:** with zstd 9, one trained on the pack itself saved 2.3% at 64 KiB
  groups, 0.5% at 1 MiB and nothing from 16 MiB. Most of what is compressed is images and
  sound (504 of 652 MB), which no dictionary helps, and a shipped one could not be trained
  on mods' files anyway ([Diff dictionary](#diff-dictionary)).
- **Entries with the same content but other compression:** 0.2 MB of 2,518 MB, so entries
  are identified by their compressed bytes alone.
- **Leaving images uncompressed in groups:** 14% larger, so they are deflated too.
- **Jump chains** against sequential diffs over the seven updates: 173.5 MB against
  171.9 MB, with a longest chain of 3 instead of 7.

## Tests

- `cd core && ./gradlew test` runs the unit tests:
  - XXH32, XXH64 and XXH3 against vectors generated with Python's xxhash;
  - ignore patterns: sets of rules with the answers expected of them, and each kind of
    wildcard (`IgnorePatternTest`);
  - NBT round trips, msgpack encodings and real LZ4 chunks;
  - diffs of every chunk pair, chunk and NBT file in `tests/fixtures/corpus` and of
    hand-built cases, the palette codec, and the stored layouts (`DiffTest`,
    `StoreFormatsTest`);
  - the mods' shared code (`../mod-common`, compiled into the test sources), which needs no
    Minecraft classes: permission levels, `dragonbackup-ops.json`, `/dragonbackup op` and
    `deop`, chunk range limits and notification recipients
    (`DragonBackupPermissionsTest`), and the chunk range copy (`ChunkCopierTest`).
- `tests/ci` runs the command-line tool on worlds built from the corpus
  ([testing.md](testing.md)).
