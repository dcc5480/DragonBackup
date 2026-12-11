# Store layout

<!-- Written by tools/store_layout.py: change that, not this page. -->

For developers: what a store holds, in which format, and where. Made by
`tools/store_layout.py` from stores it backs up with the engine, the way the mods do (a
server with a world split into `world` and `world_nether`, its game folder, a mirror);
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
(`dragon_backups/_environments/<game folder>`) each have a **private part**
(`private/store`, a store of its own under the same snapshot numbers) for files the rules
keep private. A **mirror** is a whole copy of a store and its private part, kept by the
sync. The world and environment stores of one backup name each other in their snapshots.

### store_meta keys

✓: in the sample stores.

| Key | world | environment | private part | mirror | What it is |
|---|---|---|---|---|---|
| `format_version` | ✓ | ✓ | ✓ | ✓ | The format the store was last written in (BackupStore.STORE_FORMAT_VERSION). |
| `created_format_version` | ✓ | ✓ | ✓ | ✓ | The format it was created in; below BackupStore.OLDEST_FORMAT it is refused. |
| `store_id` | ✓ | ✓ | ✓ | ✓ | The store's identity; its private part and its mirrors have the same. |
| `next_version` | ✓ |  | ✓ | ✓ | The next snapshot number, kept when the newest snapshot is deleted so numbers are not used again. |
| `writing_snapshot` | ✓ | ✓ | ✓ | ✓ | The snapshot a backup is writing (CutOffBackups): the next backup settles one never finished. Nothing clears it. |
| `change_mark` | ✓ |  | ✓ | ✓ | Set anew before rows are deleted or changed in place: a mirror synced at an older mark compares every row (MirrorSync). |
| `recovered_mark` |  |  |  |  | The change mark the last recover set, while it is the current one. |
| `mirror_of` |  |  |  | ✓ | A mirror's: the store_id of the store it mirrors. |
| `mirror_state` |  |  |  | ✓ | A mirror's: what its last whole sync reached (change mark, format, highest rowid of each table). |
| `mirror_verified` |  |  |  | ✓ | A mirror's: when it was last checked whole, and what the check found. |

### Snapshot summaries

`snapshots/<time>_<number>.json`: the keys in the sample stores (others appear when they
apply: Manifests.java). `stats.*` is about 90 counts, sizes and times.

| Key | world | environment | private part | mirror |
|---|---|---|---|---|
| `version` | ✓ | ✓ | ✓ | ✓ |
| `name` | ✓ | ✓ | ✓ | ✓ |
| `snapshot_kind` | ✓ | ✓ | ✓ | ✓ |
| `minecraft_version` | ✓ | ✓ | ✓ | ✓ |
| `data_version` | ✓ | ✓ | ✓ | ✓ |
| `world_name` | ✓ | ✓ | ✓ | ✓ |
| `created_at` | ✓ | ✓ | ✓ | ✓ |
| `enable_diffs` | ✓ | ✓ | ✓ | ✓ |
| `read_at` | ✓ | ✓ | ✓ | ✓ |
| `full_read_at` | ✓ | ✓ | ✓ | ✓ |
| `keys_exact` | ✓ | ✓ | ✓ | ✓ |
| `metadata` | ✓ | ✓ | ✓ | ✓ |
| `metadata.linked_environment_snapshot_version` | ✓ |  |  | ✓ |
| `metadata.linked_environment_name` | ✓ | ✓ |  | ✓ |
| `metadata.policy_patterns` | ✓ | ✓ |  | ✓ |
| `metadata.world_root_names` | ✓ | ✓ |  | ✓ |
| `metadata.primary_world_root_name` | ✓ | ✓ |  | ✓ |
| `metadata.dragonbackup_mod_loader` | ✓ | ✓ |  | ✓ |
| `metadata.dragonbackup_mod_version` | ✓ | ✓ |  | ✓ |
| `metadata.dragonbackup_mod_minecraft_version` | ✓ | ✓ |  | ✓ |
| `metadata.dragonbackup_mod_runtime` | ✓ | ✓ |  | ✓ |
| `metadata.dragonbackup_engine` | ✓ | ✓ |  | ✓ |
| `metadata.source_size` | ✓ | ✓ |  | ✓ |
| `metadata.private_snapshot` | ✓ | ✓ |  | ✓ |
| `metadata.linked_environment_store` | ✓ |  |  | ✓ |
| `engine` | ✓ | ✓ | ✓ | ✓ |
| `dragonbackup_version` | ✓ | ✓ | ✓ | ✓ |
| `store_format` | ✓ | ✓ | ✓ | ✓ |
| `stats` | ✓ | ✓ | ✓ | ✓ |
| `stats.*` | ✓ | ✓ | ✓ | ✓ |
| `payload_file` | ✓ | ✓ | ✓ | ✓ |
| `payload_format` | ✓ | ✓ | ✓ | ✓ |
| `regions_count` | ✓ | ✓ | ✓ | ✓ |
| `other_files_count` | ✓ | ✓ | ✓ | ✓ |
| `metadata.linked_world_snapshot_version` |  | ✓ |  |  |
| `metadata.linked_world_name` |  | ✓ |  |  |
| `metadata.environment_store` |  | ✓ |  |  |
| `metadata.linked_world_store` |  | ✓ |  |  |

### Snapshot payloads

`snapshots/payloads/<time>_<number>.payload.json.gz`: each region file (its chunks by
place, `_`-keys about the file) and each other file. A chunk or file names the version
that holds it; the payload may be a delta against an earlier one.

| Key | world | environment | private part | mirror |
|---|---|---|---|---|
| `regions` | ✓ | ✓ | ✓ | ✓ |
| `regions.<path>.<x>,<z>` | ✓ |  |  | ✓ |
| `regions.<path>._file_xxh3` | ✓ |  |  | ✓ |
| `regions.<path>._file_size` | ✓ |  |  | ✓ |
| `regions.<path>._ts` | ✓ |  |  | ✓ |
| `regions.<path>._read_in` | ✓ |  |  | ✓ |
| `regions.<path>._mtime` | ✓ |  |  | ✓ |
| `regions.<path>._sample` | ✓ |  |  | ✓ |
| `other_files` | ✓ | ✓ | ✓ | ✓ |
| `other_files.<path>.ref` | ✓ | ✓ | ✓ | ✓ |
| `other_files.<path>.mode` | ✓ | ✓ | ✓ | ✓ |
| `other_files.<path>.mtime` | ✓ | ✓ | ✓ | ✓ |
| `other_files.<path>.read_in` | ✓ |  |  | ✓ |
| `other_files.<path>.reread` | ✓ | ✓ | ✓ | ✓ |

### Private snapshot data

`private/snapshots/<time>_<number>.json`: what stays on this computer. A private part has
none of its own.

| Key | world | environment | private part | mirror |
|---|---|---|---|---|
| `world_root` | ✓ |  |  | ✓ |
| `linked_environment_root` | ✓ |  |  | ✓ |
| `linked_environment_store` | ✓ |  |  | ✓ |
| `policy_files` | ✓ | ✓ |  | ✓ |
| `policy_rules` | ✓ | ✓ |  | ✓ |
| `environment_root` |  | ✓ |  |  |
| `linked_world_root` |  | ✓ |  |  |
| `linked_world_roots` |  | ✓ |  |  |
| `environment_store` |  | ✓ |  |  |
| `linked_world_store` |  | ✓ |  |  |

## Folders

The backup folder after backups by a mod, and a mirror folder. The environment store and
the mirrors have the world store's layout, with the differences noted. The mods' own
files, temporary copies and what restores leave beside the game folder are in
[files and folders](files.md).

```text
dragon_backups/                                      the backup folder (setting backupStore)
    <world>/                                         the world's store
        private/                                     what stays on this computer
            copy-index.json                          what the last backup read, so the next skips unchanged files
            logs/
                dragonbackup-<year>-<month>.log      each command run for this store, a backup's environment part too
            snapshots/
                <time>_<number>.json                 full paths, rules, who asked
            store/                                   the private part: a store of its own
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
<mirror>/                                            a mirror (setting mirrors)
    <world>/                                         each the same, without logs/ and copy-index.json
    _environments/
        <game folder>/
```
