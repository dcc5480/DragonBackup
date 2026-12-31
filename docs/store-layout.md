# Store layout

<!-- Written by tools/store_layout.py: change that, not this page. -->

For developers: what a store holds, in which format, and where. Made by
`tools/store_layout.py` from stores it backs up with the engine: an ordinary sample, a
server with a world split into `world` and `world_nether` and its game folder backed up
the way the mods do, with a mirror; and [the edge cases](#the-edge-cases), each a step on
a second store. "First in" names the edge case that first showed a key, form, row or
file; blank: the ordinary sample has it. ✓: a kind of store that has it in the samples.
Keys, forms and rows the engine has that no sample shows are listed with the reason.
`tests/ci/test_store_layout.py` fails when this page no longer matches them (on macOS and
Linux: Windows records no file modes). The tables are described in
[the engine](java-engine.md#the-store), the folders players see in
[files and folders](files.md).

## The database

`store.db` in every store (SQLite). Every kind of store has the same tables; which hold
rows depends on what was backed up. A version is numbered by the snapshot that stored
it. "Format" is the store format a table or column came with; stores created before
format 9 are refused.

```mermaid
erDiagram
    regions ||--o{ chunks : "region_id"
    regions ||--o{ region_timestamps : "region_id"
    regions ||--o{ chunk_volatile : "region_id"
    files }o--o{ file_parts : "keys in data"
    files }o--o{ jar_groups : "recipe in data"
    regions {
        INTEGER region_id PK
        TEXT path
    }
    chunks {
        INTEGER region_id PK
        INTEGER cx PK
        INTEGER cz PK
        INTEGER version PK
        INTEGER is_diff
        BLOB data
        BLOB content_hash "format 2"
        BLOB blob_hash "format 3"
        INTEGER compression "format 9"
    }
    files {
        TEXT path PK
        INTEGER version PK
        INTEGER is_diff
        BLOB data
        BLOB content_hash "format 2"
        INTEGER parts "format 6"
        INTEGER encoding "format 8"
        INTEGER size "format 8"
    }
    file_parts {
        BLOB key PK "format 6"
        BLOB data "format 6"
        INTEGER encoding "format 8"
    }
    jar_groups {
        INTEGER id PK "format 13"
        BLOB meta "format 13"
        INTEGER hash "format 13"
        BLOB data "format 13"
    }
    region_timestamps {
        INTEGER region_id PK "format 2"
        INTEGER version PK "format 2"
        BLOB data "format 2"
    }
    chunk_volatile {
        INTEGER region_id PK "format 5"
        INTEGER version PK "format 5"
        BLOB data "format 5"
    }
    store_meta {
        TEXT key PK "format 2"
        TEXT value "format 2"
    }
```

| Table | Format | Holds |
|---|---|---|
| `regions` | 1 | Each region file path, by number. |
| `chunks` | 1 | Chunk versions, full or diffs. |
| `files` | 1 | Versions of every other file, full or diffs. |
| `file_parts` | 6 | Parts of files of 64 MiB or more (LargeFiles), each stored once. |
| `jar_groups` | 13 | Jar entries (JarGroups), each stored once, in groups of about 4 MiB; a jar's row in files holds its recipe. |
| `region_timestamps` | 2 | Each region file's timestamp table, per version. |
| `chunk_volatile` | 5 | The save time and inhabited time of chunks saved again without other changes (VolatileFields), per region and version. |
| `store_meta` | 2 | Format, identity and state (keys below). |

| Column | Type | Format | What it is |
|---|---|---|---|
| `regions.region_id` | INTEGER (key) | 1 | number of the region file |
| `regions.path` | TEXT | 1 | its path in the snapshot, such as world/region/r.0.0.mca |
| `chunks.region_id` | INTEGER (key) | 1 | the region file |
| `chunks.cx` | INTEGER (key) | 1 | the chunk's place in its region file, 0-31 |
| `chunks.cz` | INTEGER (key) | 1 | the chunk's place in its region file, 0-31 |
| `chunks.version` | INTEGER (key) | 1 | the snapshot that stored it |
| `chunks.is_diff` | INTEGER | 1 | 1 for a diff against an earlier version |
| `chunks.data` | BLOB | 1 | the compressed chunk, or the diff |
| `chunks.content_hash` | BLOB | 2 | a diff's: of its rebuilt NBT |
| `chunks.blob_hash` | BLOB | 3 | a full version's: of its compressed bytes |
| `chunks.compression` | INTEGER | 9 | a diff's: how a restore compresses the rebuilt chunk |
| `files.path` | TEXT (key) | 1 | its path in the snapshot |
| `files.version` | INTEGER (key) | 1 | the snapshot that stored it |
| `files.is_diff` | INTEGER | 1 | 1 for a diff (NBT, append or byte diff) against an earlier version |
| `files.data` | BLOB | 1 | the content as encoding says, the diff, or the keys of its parts |
| `files.content_hash` | BLOB | 2 | of the file's bytes (a large file's: of its parts' keys) |
| `files.parts` | INTEGER | 6 | how many parts in file_parts; 0: none |
| `files.encoding` | INTEGER | 8 | FileEncoding: 0 raw, 1 deflated, 2 same as another version, 3 jar recipe |
| `files.size` | INTEGER | 8 | the file's length, where known |
| `file_parts.key` | BLOB (key) | 6 | the part's hashes (16 bytes) |
| `file_parts.data` | BLOB | 6 | the part |
| `file_parts.encoding` | INTEGER | 8 | raw or deflated |
| `jar_groups.id` | INTEGER (key) | 13 | group number |
| `jar_groups.meta` | BLOB | 13 | each entry's form, lengths, hashes and diff base |
| `jar_groups.hash` | INTEGER | 13 | a check of the group's contents |
| `jar_groups.data` | BLOB | 13 | the entries, deflated together |
| `region_timestamps.region_id` | INTEGER (key) | 2 | the region file |
| `region_timestamps.version` | INTEGER (key) | 2 | the snapshot that stored it |
| `region_timestamps.data` | BLOB | 2 | the region file's timestamp table |
| `chunk_volatile.region_id` | INTEGER (key) | 5 | the region file |
| `chunk_volatile.version` | INTEGER (key) | 5 | the snapshot that stored it |
| `chunk_volatile.data` | BLOB | 5 | the two values of each chunk saved again |
| `store_meta.key` | TEXT (key) | 2 | name |
| `store_meta.value` | TEXT | 2 | text or JSON |

Index `files_by_content` on `files` (format 8): full versions by content hash, to store each content once.

### Row forms

The forms rows take, by table (from `files.is_diff`, `files.encoding`, `files.parts` and
a diff's first byte; for jar entries, from each group's `meta`).

| Table | Form | world | environment | private section | mirror | First in | What it is |
|---|---|---|---|---|---|---|---|
| `chunks` | whole | ✓ |  |  | ✓ |  | a chunk as the region file holds it (compressed) |
| `chunks` | diff | ✓ |  |  | ✓ |  | a diff against an earlier version, with the compression to rebuild it in |
| `files` | whole, encoding 0 | ✓ | ✓ |  | ✓ |  | the file's bytes |
| `files` | whole, encoding 1 | ✓ |  | ✓ | ✓ |  | deflated (raw deflate, level 6) |
| `files` | whole, encoding 2 | ✓ |  |  |  | two files alike | the same as another stored version of 4 KiB or more: its version and path |
| `files` | whole, encoding 3 |  | ✓ |  | ✓ |  | a jar's recipe; its entries are in jar_groups |
| `files` | whole, encoding 0, in parts | ✓ |  |  | ✓ | file of 64 MiB | a file of 64 MiB or more: its parts' keys, the parts in file_parts |
| `files` | diff, NBT | ✓ |  |  | ✓ | NBT file changed | a diff of an NBT file |
| `files` | diff, append |  |  | ✓ |  |  | tag 0x03: the bytes added to the end of the base version |
| `files` | diff, append to another file |  |  | ✓ |  | logs grown and renamed | tag 0x04: the bytes added to another file (a log renamed on a restart) |
| `file_parts` | encoding 0 | ✓ |  |  | ✓ | file of 64 MiB | a part as it is |
| `file_parts` | encoding 1 | ✓ |  |  | ✓ | file of 64 MiB | a part, deflated |
| `jar_groups` | stored |  | ✓ |  | ✓ |  | an entry the jar holds uncompressed |
| `jar_groups` | level |  | ✓ |  | ✓ | jar entries recompressed | its content; a restore compresses it at the level the jar had |
| `jar_groups` | pending |  | ✓ |  |  | backup | kept as the jar has it, until recompress-jars stores its content or makes it verbatim |
| `jar_groups` | verbatim |  | ✓ |  |  | jar entries recompressed | kept as the jar has it: no level of standard zlib writes those bytes |
| `jar_groups` | erased |  | ✓ |  | ✓ | jar removed | no jar names it any more: overwritten with zeros |
| `jar_groups` | diff |  | ✓ |  | ✓ |  | a byte diff of an older version of the entry (ByteDiff) |
| `region_timestamps` | row | ✓ |  |  | ✓ |  |  |
| `chunk_volatile` | row | ✓ |  |  | ✓ | chunk saved again |  |
| `regions` | row | ✓ |  |  | ✓ |  |  |

## Format history

From the comment on `BackupStore.STORE_FORMAT_VERSION`, with the tables and columns each
format added.

| Format | Change | Added |
|---|---|---|
| 1 | original | `chunks`, `files`, `regions` |
| 2 | byte-exact restores, verified diffs, content hashes | `chunks.content_hash`, `files.content_hash`, `region_timestamps`, `store_meta` |
| 3 | full chunk versions are identified by blob_hash (the hash of their compressed bytes) instead of content_hash, so backups need not decompress them; diffs are compressed with a built-in dictionary and name their base by version only | `chunks.blob_hash` |
| 4 | diffs in the compact layout with dictionary 2 (see DiffCodec), snapshot payloads may be deltas against an earlier full payload |  |
| 5 | chunk_volatile | `chunk_volatile` |
| 6 | large files stored in parts (files.parts, file_parts; see LargeFiles) | `file_parts`, `files.parts` |
| 7 | a backslash in a key is part of a name, not a separator (manifests say so with "keys_exact"; see normalizeKey) |  |
| 8 | full file versions and large files' parts compressed, or shared with another stored version, and append diffs for files that only grew (files.encoding, files.size, file_parts.encoding; see FileEncoding and LargeFiles) | `file_parts.encoding`, `files.encoding`, `files.size`, `index files_by_content` |
| 9 | manifests hold no absolute paths, which go with other private data into private/ (see PrivateData) | `chunks.compression` |
| 10 | a snapshot's private files may be in the private store (PrivateData.store), which it names by "private_snapshot" |  |
| 11 | symbolic links are kept as links, in a snapshot's private data ("symlinks", see Manifests.SYMLINKS_KEY), not followed |  |
| 12 | files and region files keep their modification times, and files the attributes FileAttrs allows (Manifests.MTIME_KEY, REGION_MTIME_KEY, ATTRS_KEY) |  |
| 13 | jars are stored by entries: a recipe in files (FileEncoding.JAR, JarLayout), each entry once in jar_groups (JarGroups) | `jar_groups` |

## Kinds of store

A **world** store (`dragon_backups/<world>`) and an **environment** store
(`dragon_backups/_environments/<game folder>`) each have a **private section**
(`private/store`, a store of its own under the same snapshot numbers) for files the rules
keep private. A **mirror** is a whole copy of a store and its private section, kept by the
sync. The world and environment stores of one backup name each other in their snapshots.

### store_meta keys

| Key | world | environment | private section | mirror | First in | What it is |
|---|---|---|---|---|---|---|
| `format_version` | ✓ | ✓ | ✓ | ✓ |  | The format the store was last written in (BackupStore.STORE_FORMAT_VERSION). |
| `created_format_version` | ✓ | ✓ | ✓ | ✓ |  | The format it was created in; below BackupStore.OLDEST_FORMAT it is refused. |
| `store_id` | ✓ | ✓ | ✓ | ✓ |  | The store's identity; its private section and its mirrors have the same. |
| `next_version` | ✓ |  | ✓ | ✓ |  | The next snapshot number, kept when the newest snapshot is deleted so numbers are not used again. |
| `snapshots` | ✓ | ✓ | ✓ | ✓ |  | The snapshots the store holds, as ranges ("0-5,7"): one without its summary was lost, not deleted, so its rows are kept (BackupStore.missingSnapshots). |
| `writing_snapshot` | ✓ | ✓ | ✓ | ✓ |  | The snapshot a backup is writing (CutOffBackups): the next backup settles one never finished. Nothing clears it. |
| `read_all_next` |  |  |  |  | (not in the samples) | The next backup reads every file: set when a mod's check of a backup found a difference after one that did not, or the check of the store found damage. |
| `damaged_versions` |  |  |  |  | (not in the samples) | The stored versions known to be damaged (StoreDamage): no backup uses them; the one that repairs them takes them off. |
| `change_mark` | ✓ | ✓ | ✓ | ✓ |  | Set anew before rows are deleted or changed in place: a mirror synced at an older mark compares every row (MirrorSync). |
| `recovered_mark` | ✓ |  | ✓ | ✓ | recover | The change mark the last recover set, while it is the current one: rows the store lacks are ones the recover lost, which its mirrors keep. |
| `mirror_of` |  |  |  | ✓ |  | A mirror's: the store_id of the store it mirrors. |
| `mirror_state` |  |  |  | ✓ |  | A mirror's: what its last whole sync reached (change mark, format, highest rowid of each table). |
| `mirror_verified` |  |  |  | ✓ |  | A mirror's: when its rolling check last ended a pass through all of it, and what the pass found. |
| `mirror_check` |  |  |  | ✓ |  | A mirror's: where its rolling check is (the region file or file each cursor last checked, the main section's and the private section's), the keys to check again after a sync repaired them, and the pass's start and problems so far. |

### Snapshot summaries

`snapshots/<time>_<number>.json`. `stats.*` is about 90 counts, sizes and times; `[]`, each
object of a list.

| Key | world | environment | private section | mirror | First in | What it is |
|---|---|---|---|---|---|---|
| `created_at` | ✓ | ✓ | ✓ | ✓ |  | when it was taken (ISO 8601) |
| `data_version` | ✓ | ✓ | ✓ | ✓ |  | level.dat's DataVersion, if any |
| `dragonbackup_version` | ✓ | ✓ | ✓ | ✓ |  | the version of the jar that wrote it, when run from a built one (Manifests.putWriter) |
| `enable_diffs` | ✓ | ✓ | ✓ | ✓ |  | false: changed chunks and files were stored whole (--disable-diffs) |
| `engine` | ✓ | ✓ | ✓ | ✓ |  | "java" |
| `full_read_at` | ✓ | ✓ | ✓ | ✓ |  | when the last snapshot that read every file was taken (format 12) |
| `keys_exact` | ✓ | ✓ | ✓ | ✓ |  | true: a backslash in a path is part of a name, not a separator (format 7; BackupStore.normalizeKey) |
| `metadata` | ✓ | ✓ | ✓ | ✓ |  | what the backup was given and its links to other snapshots (below) |
| `metadata.dragonbackup_engine` | ✓ | ✓ |  | ✓ |  | "java" |
| `metadata.dragonbackup_mod_loader` | ✓ | ✓ |  | ✓ |  | the mod that ran the backup: its loader |
| `metadata.dragonbackup_mod_minecraft_version` | ✓ | ✓ |  | ✓ |  | the Minecraft version it was built for |
| `metadata.dragonbackup_mod_runtime` | ✓ | ✓ |  | ✓ |  | its jar, by name |
| `metadata.dragonbackup_mod_version` | ✓ | ✓ |  | ✓ |  | its version |
| `metadata.environment_store` |  | ✓ |  | ✓ |  | an environment snapshot's: its own store, as linked_environment_store |
| `metadata.linked_environment_name` | ✓ | ✓ |  | ✓ |  | the environment's name |
| `metadata.linked_environment_snapshot_version` | ✓ |  |  | ✓ |  | a world snapshot's: the environment snapshot taken with it |
| `metadata.linked_environment_store` | ✓ |  |  | ✓ |  | a world snapshot's: the environment store, relative to the backup folder when inside it (in full in the private data) |
| `metadata.linked_world_name` |  | ✓ |  | ✓ |  | an environment snapshot's: the world's name |
| `metadata.linked_world_snapshot_version` |  | ✓ |  | ✓ |  | an environment snapshot's: the world snapshot taken with it |
| `metadata.linked_world_store` |  | ✓ |  | ✓ |  | an environment snapshot's: the world store, as linked_environment_store |
| `metadata.policy_patterns` | ✓ | ✓ |  | ✓ |  | the rules given on the command line (--exclude and the others) |
| `metadata.primary_world_root_name` | ✓ | ✓ |  | ✓ |  | the main world folder's name |
| `metadata.private_snapshot` | ✓ | ✓ |  | ✓ |  | the private section's snapshot holding its private files |
| `metadata.source_size` | ✓ | ✓ |  | ✓ |  | the size of what was backed up, in bytes |
| `metadata.world_root_names` | ✓ | ✓ |  | ✓ |  | the world folders' names (a Bukkit server's several) |
| `minecraft_version` | ✓ | ✓ | ✓ | ✓ |  | the Minecraft version level.dat names, if any |
| `name` | ✓ | ✓ | ✓ | ✓ |  | its name (backup -n), or null |
| `other_files_count` | ✓ | ✓ | ✓ | ✓ |  | how many other files it lists |
| `payload_file` | ✓ | ✓ | ✓ | ✓ |  | its payload, relative to snapshots/ |
| `payload_format` | ✓ | ✓ | ✓ | ✓ |  | "json.gz" |
| `read_at` | ✓ | ✓ | ✓ | ✓ |  | when the snapshot's files were read where they change (for the mods' temporary copies, when the copy began), ISO 8601; files modified since the instant before it are read again (see SnapshotCreator.skipBefore) (format 12) |
| `regions_count` | ✓ | ✓ | ✓ | ✓ |  | how many region files it lists |
| `snapshot_kind` | ✓ | ✓ | ✓ | ✓ |  | "world" or "environment" |
| `stats` | ✓ | ✓ | ✓ | ✓ |  | what the backup did: counts, sizes and times, for reports; nothing reads them back |
| `stats.*` | ✓ | ✓ | ✓ | ✓ |  |  |
| `store_format` | ✓ | ✓ | ✓ | ✓ |  | the store format it was written in (the store may be upgraded since) |
| `version` | ✓ | ✓ | ✓ | ✓ |  | the snapshot number |
| `world_name` | ✓ | ✓ | ✓ | ✓ |  | the world's name |
| `metadata.note` | ✓ | ✓ |  | ✓ | named, with a note | its note (backup --note, the note command) |
| `payload_delta_of` | ✓ |  | ✓ | ✓ | chunk in a .mcc file | the full payload its payload is a delta of |
| `empty_dirs` | ✓ |  |  | ✓ | link and empty folder | ["path", ...], the folders with nothing backed up in them, which a restore makes again (in each section, its own; see SourceScan.emptyDirs) (format 12) |
| `chunk_range` | ✓ |  |  | ✓ | chunk range | a chunk range backup's range (ChunkRange) |
| `chunk_range.base_snapshot` | ✓ |  |  | ✓ | chunk range | the snapshot the rest of the world is listed as |
| `chunk_range.from` | ✓ |  |  | ✓ | chunk range | one corner, in chunks |
| `chunk_range.region_dir` | ✓ |  |  | ✓ | chunk range | the folder of the region files it covers |
| `chunk_range.to` | ✓ |  |  | ✓ | chunk range | the other corner |
| `metadata.partial` | ✓ |  |  | ✓ | cut-off backup kept | metadata of a partial snapshot: one imported from a zip cut off before its end, {"reason": "cut-off zip", "archive", "member_cut", ...}, or a backup cut off before it finished and kept (CutOffBackups), {"reason": "cut-off backup", ...}, or one imported from an incremental backup (PARTIAL_INCREMENTAL) (format 12) |
| `metadata.partial.chunks_written` | ✓ |  |  | ✓ | cut-off backup kept | chunks the cut-off backup had written |
| `metadata.partial.files_written` | ✓ |  |  | ✓ | cut-off backup kept | files the cut-off backup had written |
| `metadata.partial.listed_as_before_from` | ✓ |  |  | ✓ | cut-off backup kept | the snapshot what it lacks is listed as |
| `metadata.partial.name` | ✓ |  |  | ✓ | cut-off backup kept | the cut-off backup's name |
| `metadata.partial.reason` | ✓ |  |  | ✓ | cut-off backup kept | "cut-off backup" or "cut-off zip" |
| `edits` | ✓ | ✓ | ✓ | ✓ | paths removed | changes made to a snapshot after it was taken (by the store editing tools: removing or rewriting data such as a player's): a list of {"at": time, "action": ..., "note": text} (format 9) |
| `edits[].action` | ✓ | ✓ | ✓ | ✓ | paths removed | "removed" or "rewritten" |
| `edits[].at` | ✓ | ✓ | ✓ | ✓ | paths removed | when |
| `edits[].note` | ✓ |  | ✓ | ✓ | paths removed | why (--note) |
| `edits[].paths_removed` | ✓ | ✓ |  | ✓ | paths removed | how many files and region files it lost, not their names |
| `edits[].chunks` |  |  | ✓ |  | text rewritten | the chunks rewritten, by region file |
| `edits[].files` |  |  | ✓ |  | text rewritten | the files rewritten, which validating the snapshot against its world leaves out |
| `metadata.import_validated` | ✓ |  |  |  | import of a cut-off zip | true once the import checked it against its source |
| `metadata.imported_at` | ✓ |  |  |  | import of a cut-off zip | when it was imported |
| `metadata.partial.archive` | ✓ |  |  |  | import of a cut-off zip | the zip |
| `metadata.partial.chunks_as_before` | ✓ |  |  |  | import of a cut-off zip | chunks listed as in the snapshot before |
| `metadata.partial.files_as_before` | ✓ |  |  |  | import of a cut-off zip | other files listed as in the snapshot before |
| `metadata.partial.member_cut` | ✓ |  |  |  | import of a cut-off zip | the file the zip was cut in |
| `metadata.partial.member_cut_bytes_read` | ✓ |  |  |  | import of a cut-off zip | how much of it the zip held |
| `metadata.partial.member_cut_kept_as` | ✓ |  |  |  | import of a cut-off zip | where its start is kept (.dragonbackup-partial/) |
| `metadata.partial.members_whole` | ✓ |  |  |  | import of a cut-off zip | how many files the zip held whole |
| `metadata.partial.region_files_as_before` | ✓ |  |  |  | import of a cut-off zip | region files listed as in the snapshot before |
| `metadata.source_saved_at` | ✓ |  |  |  | import of a cut-off zip | when the imported world was last saved |

### Snapshot payloads

`snapshots/payloads/<time>_<number>.payload.json.gz`: each region file (its chunks by
place, `_`-keys about the file) and each other file. A chunk or file names the version
that holds it (see [value forms](#value-forms)); the payload may be a delta against an
earlier full one.

| Key | world | environment | private section | mirror | First in | What it is |
|---|---|---|---|---|---|---|
| `other_files` | ✓ | ✓ | ✓ | ✓ |  | every other file, by path |
| `other_files.<path>.mode` | ✓ | ✓ | ✓ | ✓ |  | its permission bits (none on Windows) |
| `other_files.<path>.mtime` | ✓ | ✓ | ✓ | ✓ |  | a file's modification time, in milliseconds since 1970: a file entry {"ref": ..., "mtime": time} (format 12) |
| `other_files.<path>.read_in` | ✓ |  |  | ✓ |  | the rolling read (java-engine.md "Files not read again"): the snapshot whose backup last read the file whole, when it is not the one the file is stored from (a file read and found unchanged) |
| `other_files.<path>.ref` | ✓ | ✓ | ✓ | ✓ |  | its reference |
| `other_files.<path>.reread` | ✓ | ✓ | ✓ | ✓ |  | the rolling read: true, the next backup reads the file whole whatever its size and time (and the mods' copy before it takes it) |
| `regions` | ✓ | ✓ | ✓ | ✓ |  | region files, by path |
| `regions.<path>.<x>,<z>` | ✓ |  |  | ✓ |  | a chunk, by its place in the region file: its reference |
| `regions.<path>._file_size` | ✓ |  |  | ✓ |  | the region file's length |
| `regions.<path>._file_xxh3` | ✓ |  |  | ✓ |  | XXH3-64 of the whole region file (hex) |
| `regions.<path>._mtime` | ✓ |  |  | ✓ |  | a region file's modification time, as mtime (format 12) |
| `regions.<path>._read_in` | ✓ |  |  | ✓ |  | read_in of a region file: the snapshot whose backup last read it whole |
| `regions.<path>._reread` | ✓ |  |  | ✓ |  | reread of a region file |
| `regions.<path>._sample` | ✓ |  |  | ✓ |  | a region file's sample, as sample (format 12) |
| `regions.<path>._ts` | ✓ |  |  | ✓ |  | the snapshot whose region_timestamps row holds its timestamp table |
| `other_files.<path>.sample` | ✓ |  | ✓ | ✓ | backup | a file's sample (files of SnapshotCreator.SAMPLE_MIN bytes or more): XXH3-64 of its first 8 KiB, 4 KiB from its middle and its last 4 KiB, in hex; a file not read again must still have it (format 12) |
| `regions.<path>._empty` | ✓ |  |  | ✓ | backup | true: a region file with no chunks |
| `delta_of` | ✓ |  | ✓ | ✓ | chunk in a .mcc file | a delta's: the full payload it is applied to, relative to snapshots/ |
| `regions.<path>._ext` | ✓ |  |  | ✓ | chunk in a .mcc file | ["x,z", ...]: chunks too large for the region file, kept in a c.<x>.<z>.mcc file beside it; stored like any chunk, written back as that file (format 5) |
| `other_files.<path>._error` | ✓ |  |  | ✓ | file not readable | why it could not be read: listed, not stored, not restored |
| `regions.<path>._vol` | ✓ |  |  | ✓ | chunk saved again | {"x,z": version}: chunks saved again with only LastUpdate/InhabitedTime changed; their values are in that version's chunk_volatile row (see VolatileFields) (format 5) |
| `regions.<path>._rows` | ✓ |  |  | ✓ | region file moved | the region its chunks (and timestamp and re-saved rows) are stored under, when not its own path: a region file Minecraft moved (26.1's dimensions/ layout) goes on with the versions of its old path, which earlier snapshots name (see SnapshotCreator.movedFrom, rowsRegion) (format 12) |
| `other_files.<path>.read_always` | ✓ |  |  | ✓ | file changed, time kept | a file whose content changed while its modification time stayed the same (as a file written through a memory map on Windows does): true, and it is read whole by every backup from then on |

### Private snapshot data

`private/snapshots/<time>_<number>.json`: what stays on this computer. A private section has
none of its own.

| Key | world | environment | private section | mirror | First in | What it is |
|---|---|---|---|---|---|---|
| `environment_root` |  | ✓ |  | ✓ |  | an environment snapshot's: the game folder, in full |
| `environment_store` |  | ✓ |  | ✓ |  | an environment snapshot's: its own store, in full |
| `initiated_by` | ✓ | ✓ |  | ✓ |  | who asked for the backup (--initiated-by): kind, and a player's name and UUID |
| `initiated_by.kind` | ✓ | ✓ |  | ✓ |  | player, console, schedule, ... |
| `initiated_by.name` | ✓ | ✓ |  | ✓ |  |  |
| `initiated_by.uuid` | ✓ | ✓ |  | ✓ |  |  |
| `linked_environment_root` | ✓ |  |  | ✓ |  | a world snapshot's: the game folder, in full |
| `linked_environment_store` | ✓ |  |  | ✓ |  | a world snapshot's: the environment store, in full |
| `linked_world_root` |  | ✓ |  | ✓ |  | an environment snapshot's: the world folder, in full |
| `linked_world_roots` |  | ✓ |  | ✓ |  | an environment snapshot's: each world folder, in full |
| `linked_world_store` |  | ✓ |  | ✓ |  | an environment snapshot's: the world store, in full |
| `policy_files` | ✓ | ✓ |  | ✓ |  | the rules files read, in full |
| `policy_rules` | ✓ | ✓ |  | ✓ |  | {folder: [rule, ...]}, the rules the backup applied, in order (ScanPolicy.rules), under "" for the whole folder or under each folder's name for a snapshot of several (Bukkit's) |
| `policy_rules.<folder>` | ✓ | ✓ |  | ✓ |  | the rules for one folder ("": the whole folder), in order |
| `world_root` | ✓ |  |  | ✓ |  | a world snapshot's: the world folder, in full |
| `symlinks` | ✓ |  |  | ✓ | link and empty folder | {path: target} of the symbolic links (and Windows junctions) in the folder, kept as links rather than followed (format 11) |
| `symlinks.<path>` | ✓ |  |  | ✓ | link and empty folder | a link's target |
| `import_source` | ✓ |  |  |  | import of a cut-off zip | what the import read it from |

### Keys not in the samples

Keys the engine names (its `*_KEY` constants) that no sample shows, and why.

| Key | Constant | Why |
|---|---|---|
| `_file_hash` | `Manifests.FILE_HASH_KEY` | written by the first engines for a region file, before _file_xxh3; read and dropped, never written |
| `attrs` | `Manifests.ATTRS_KEY` | only on macOS (a Finder alias keeps its Finder info), so the samples, alike on every system, have none |
| `read_all_next` | `SnapshotCreator.READ_ALL_NEXT` | set only when a mod's check of a backup finds a difference, or the check of the store finds damage; the next backup clears it |
| `damaged_versions` | `StoreDamage.KEY` | only while a store is damaged (StoreDamage) |

## Value forms

How payloads name versions: a reference is a snapshot number N, or a string of them (shown
with each number as N). A version is read from the snapshot that stored it; a diff is
applied to its base, which may itself be a diff.

| Where | Form | world | environment | private section | mirror | First in | What it is |
|---|---|---|---|---|---|---|---|
| chunk | `N` | ✓ |  |  | ✓ |  | stored whole in snapshot N |
| chunk | `D:N:N` | ✓ |  |  | ✓ |  | a diff stored in snapshot N against the version of snapshot B (D:N:B) |
| chunk | `R:N` | ✓ |  |  | ✓ | region file moved | not in the region file any more; was stored whole in N |
| file | `N` | ✓ | ✓ | ✓ | ✓ |  | stored whole in snapshot N |
| file | `D:N:N` | ✓ |  | ✓ | ✓ |  | a diff stored in snapshot N against the version of snapshot B (D:N:B) |
| file | `R:N` | ✓ |  | ✓ | ✓ | logs grown and renamed | removed since the previous snapshot; was stored whole in N |
| file | `RD:N:N` |  |  | ✓ |  | files deleted | removed since the previous snapshot; was a diff (as D:N:B) |
| file entry | `{"ref": …}` | ✓ | ✓ | ✓ | ✓ |  | its reference with its mode, modification time and the other keys below |
| file entry | `{"_error": …}` | ✓ |  |  | ✓ | file not readable | listed but not read: why (not restored) |
| file entry | `null` | ✓ |  |  | ✓ | files deleted | in a delta payload: gone since the full payload |
| region entry | `null` | ✓ |  |  | ✓ | files deleted | in a delta payload: gone since the full payload |
| region key | `null` | ✓ |  |  | ✓ | region file moved | in a delta payload: a key of the region file's the full payload has and it has not |
| file path | `.dragonbackup-partial/<path>` |  |  | ✓ |  | import of a cut-off zip | in a partial snapshot of a cut-off zip: the start of the file the zip was cut in |
| summary | `payload of an earlier snapshot` | ✓ | ✓ | ✓ | ✓ | named, with a note | payload_file names an earlier snapshot's payload: nothing changed |
| chunk | `null` |  |  |  |  | (not in the samples: a backup marks a chunk gone from its region file R:N instead) | in a delta payload: gone since the full payload (Manifests.applyDelta) |
| file entry | `a reference alone` |  |  |  |  | (not in the samples: Windows records no modes, and only stores before format 12 no times) | a file with neither mode nor time |

## Folders

The backup folder after backups by a mod, and a mirror folder. The environment store and
the mirrors have the world store's layout, with the differences noted. The mods' own
files, temporary copies and what restores keep are in
[files and folders](files.md).

```text
<mirror>/                                            a mirror (setting mirrors)
    <world>/                                         each the same, but of logs/notify/ only failed runs' status files
    _environments/
        <game folder>/
dragon_backups/                                      the backup folder (setting backupStore)
    <world>/                                         the world's store
        private/                                     what stays on this computer
            copy-index.json                          what the last backup read or restore left, to skip unchanged files
            logs/
                dragonbackup-<year>-<month>.log      each command run for this store (a world backup logs its environment store's run here too)
            snapshots/
                <time>_<number>.json                 full paths, rules, who asked
            store-check.json                         how far the rolling check of the store is (StoreCheck)
            store/                                   the private section: a store of its own
                snapshots/                           under the same numbers
                    <time>_<number>.json
                    payloads/
                        <time>_<number>.payload.json.gz
                store.db
                write.lock
        snapshots/
            <time>_<number>.json                     a snapshot's summary
            payloads/
                <time>_<number>.payload.json.gz      a snapshot's list of chunks and files
        store.db                                     the database above
        write.lock                                   held by the command writing the store
    _environments/
        <game folder>/                               the environment store: the same (logs/ once a command runs for it alone)
    orphaned-data.json                               what the next backups delete (temporary copies, what restores replaced)
```

Files only the edge cases made:

| Path | First in | What it is |
|---|---|---|
| `dragon_backups/<world>/snapshots/payloads/<time>_<number>.edited-<time>.payload.json.gz` | paths removed | the payload of a snapshot an edit changed (remove, rewrite), written beside the one it replaces |
| `dragon_backups/<world>/private/store/snapshots/payloads/<time>_<number>.edited-<time>.payload.json.gz` | text rewritten | the private section's payload of a snapshot an edit changed |
| `dragon_backups/<world>/private/store/store.db.damaged-<time>` | recover | the private section's database recover replaced |
| `dragon_backups/<world>/store.db.damaged-<time>` | recover | the database recover replaced, kept unchanged (with its -wal and -shm files) |
| `dragon_backups/<world>/private/logs/partial-snapshot-<number>.json` | import of a cut-off zip | what a cut-off zip held, for its partial snapshot |

## The edge cases

Steps on the second sample store, in this order: a world in a game folder, backed up
with the command-line tool with its environment, then edited, recovered, mirrored, and
a second world store imported. Its backups run without the rolling read (java-engine.md),
which would mark most of its small files to be read again at every backup, so that its
payloads change only where the files do (and are deltas).

| Case | What it does |
|---|---|
| backup | a world (with 300 small files and a region file with no chunks) and its game folder (two jars, one compressed by another library), backed up with the command-line tool |
| named, with a note | backup -n and --note |
| chunk in a .mcc file | a chunk too large for its region file, in a c.<x>.<z>.mcc file |
| file of 64 MiB | a file backed up in parts, most of them zeros |
| two files alike | two files of 8 KiB with the same bytes |
| link and empty folder | a symbolic link and a folder with nothing in it |
| file not readable | a file changed that the backup can no longer read |
| logs grown and renamed | a log that grew, and a log of 1 MiB renamed with lines added |
| chunk saved again | a chunk Minecraft saved again with only its save and inhabited times changed |
| region file moved | a dimension's region file moved to 26.1's dimensions/ layout |
| file changed, time kept | a file changed without a new modification time, read by backup --read-all |
| NBT file changed | level.dat saved again with its time one tick later |
| files deleted | a file, a log stored as a diff, the region file with no chunks and the file not readable deleted |
| chunk range | backup --from --to: one chunk |
| cut-off backup kept | a backup cut off before its snapshot was written, kept by the next with --keep-cut-off |
| paths removed | remove --path of a file from every snapshot |
| text rewritten | rewrite of a text in every version |
| jar entries recompressed | recompress-jars on the environment store |
| jar removed | remove of a jar from every environment snapshot |
| recover | recover --force |
| mirror | mod-mirror of both stores |
| import of a cut-off zip | import of a zip of the world and of a copy of it cut off |
