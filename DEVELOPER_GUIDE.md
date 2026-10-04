# Developer Guide: Minecraft Chunk Backup System

> Parts of this guide predate byte-exact restores (September 2026). Where it disagrees with `docs/validation.md` or `docs/testing.md`, those are current.

This guide provides a comprehensive overview of the Minecraft world backup system, including its architecture, key algorithms, and guidance for conducting analysis and extending the system.

## Table of Contents

1. [System Overview](#system-overview)
2. [Architecture](#architecture)
3. [Core Components](#core-components)
4. [Storage Model](#storage-model)
5. [Chunk Processing Pipeline](#chunk-processing-pipeline)
6. [Diff System](#diff-system)
7. [Diff Chain Performance](#diff-chain-performance)
8. [CLI Commands](#cli-commands)
9. [Testing & Validation](#testing--validation)
10. [Mod Integration Plan](#mod-integration-plan)
11. [Planned Next Steps](#planned-next-steps)

---

## System Overview

This system implements **chunk-level deduplicated, NBT-diff-based backups** for Minecraft Java Edition worlds. Instead of storing complete copies of world files, it tracks changes at the NBT field level — enabling far smaller incremental backups than any file- or region-level approach.

### Key Features

- **Version-indexed SQLite storage**: Chunks and files are indexed by snapshot version number, not content hash, enabling efficient querying with no filesystem churn
- **NBT-aware diffing**: Compact diffs at the field level (not byte/region level), serialized as msgpack + zlib
- **Level 2 canonicalization**: Palette-based block/biome data is decoded to canonical global IDs before diffing, ensuring diffs are palette-ordering-independent
- **Strict (no-field-removal) operation**: No volatile fields are stripped; the backup is a semantically exact record of the world state at each snapshot
- **Cross-version support**: Works with Minecraft 1.7.10–1.21+ and modded worlds (Forge, Fabric, NeoForge)
- **Byte-exact restores**: typed NBT model, exact compression containers, and verify-on-write for every diff (see `docs/validation.md`)
- **Exact validation and store verification**: `validate` compares bytes against the world; `verify --deep` checks stored content hashes without it
- **Automated tests**: `docs/testing.md` (pytest suite in CI, headless server tests)

### Storage Efficiency

| Scenario | Without Diffs | With Diffs |
|----------|---------------|------------|
| Initial backup (vanilla 1.20) | ~42 MB | ~42 MB (baseline) |
| Minor changes (few chunks updated) | ~2.5 MB (full chunks) | ~0.3–0.6 MB (diffs) |
| Moderate changes | ~1 MB | ~0.3–0.5 MB |

---

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                        CLI (cli.py)                              │
│  backup, restore, list, info, verify, validate, stats, dump      │
└─────────────────────────────────────────────────────────────────┘
                              │
         ┌────────────────────┼────────────────────┐
         ▼                    ▼                    ▼
┌─────────────────┐  ┌─────────────────┐  ┌─────────────────────┐
│  snapshot_v2.py │  │  restore_v2.py  │  │    store_v2.py      │
│ create_snapshot │  │restore_snapshot │  │  BackupStoreV2      │
│ list_snapshots  │  │ verify_snapshot │  │  ChunkStoreV2       │
│ load_snapshot   │  │                 │  │  FileStoreV2        │
└─────────────────┘  └─────────────────┘  └─────────────────────┘
         │                    │                    │
         ▼                    ▼                    ▼
┌─────────────────────────────────────────────────────────────────┐
│                     Core Libraries                               │
├────────────────┬────────────────┬───────────────────────────────┤
│   region.py    │    nbt.py      │         hashing.py            │
│ RegionFile     │ parse_nbt      │  hash_chunk_canonical         │
│ ChunkData      │ serialize_nbt  │  decompress_chunk_blob        │
│RegionFileWriter│ NBT types      │  hash_bytes (BLAKE3)          │
├────────────────┴────────────────┴───────────────────────────────┤
│              chunk_diff.py                                       │
│  compute_chunk_diff / compute_nbt_diff                          │
│  apply_nbt_diff                                                  │
│  canonicalize_chunk_level2 / _reencode_blocks                    │
│  serialize_diff / deserialize_diff  (msgpack + zlib)             │
├─────────────────────────────────────────────────────────────────┤
│   validate.py                  │    logging_config.py           │
│  validate_snapshot_v2          │    structured logging          │
│  validate_chunk (semantic)     │                                 │
└─────────────────────────────────────────────────────────────────┘
```

The V2 system replaced the original V1 (hash-based, filesystem-store) system entirely. V1 files (`snapshot.py`, `restore.py`, `store.py`) have been removed.

---

## Core Components

### region.py — Region File I/O

Handles Minecraft's `.mca` region file format (unchanged since V1):

```python
class RegionFile:
    def iter_chunks(self) -> Iterator[Tuple[int, int, ChunkData]]
    def get_chunk_raw(self, x: int, z: int) -> Optional[Tuple[bytes, int]]

class RegionFileWriter:  # also lives in restore_v2.py for simplicity
    def add_chunk(self, x: int, z: int, compressed_blob: bytes)
    def finalize(self)
```

**Chunk blob format** (stored inside `.mca` files and in the SQLite store):
- 4 bytes: Length (big-endian, counts compression byte + data)
- 1 byte: Compression type (1=gzip, 2=zlib, 3=none, 4=lz4)
- N bytes: Compressed NBT data

### nbt.py — NBT Parser/Serializer

Full Python implementation of Minecraft's Named Binary Tag format. Key types:

| Python type | NBT tag |
|-------------|---------|
| `int` | TAG_Byte / TAG_Short / TAG_Int / TAG_Long |
| `float` | TAG_Float / TAG_Double |
| `str` | TAG_String |
| `bytes` | TAG_Byte_Array (raw) |
| `ByteArray` | TAG_Byte_Array (typed wrapper) |
| `IntArray` | TAG_Int_Array |
| `LongArray` | TAG_Long_Array |
| `dict` | TAG_Compound |
| `list` | TAG_List |

`serialize_nbt_canonical` sorts compound keys alphabetically, producing deterministic output for hashing regardless of field insertion order.

### hashing.py — Content Hashing

Uses BLAKE3 for fast, cryptographically strong hashing.

```python
def hash_bytes(data: bytes) -> str          # 64-char hex BLAKE3
def hash_chunk_canonical(blob, use_level2)  # canonical hash of a chunk blob
def decompress_chunk_blob(blob) -> bytes    # strip length header + decompress
```

**Canonical hash pipeline** (used for change detection):
1. Decompress chunk blob
2. Parse NBT
3. Optionally apply Level 2 canonicalization (decode palettes → global IDs)
4. Serialize with sorted keys
5. BLAKE3 hash → 64-char hex

**BLAKE3 fast path**: Before the expensive canonical pipeline, `hash_bytes` is compared on the raw blobs. If identical, the chunk is unchanged — no parsing required.

### store_v2.py — SQLite Storage Backend

Single-file SQLite database with three logical stores:

```python
class BackupStoreV2:
    chunks: ChunkStoreV2   # Chunk blobs indexed by (region, cx, cz, version)
    files:  FileStoreV2    # Non-region files indexed by (path, version)
    conn:   sqlite3.Connection

class ChunkStoreV2:
    def put(region, cx, cz, version, data, is_diff)
    def get(region, cx, cz, version) -> Optional[bytes]
    def is_diff(region, cx, cz, version) -> bool
    def get_previous_version(region, cx, cz, version) -> Optional[int]

class FileStoreV2:
    def put(path, version, data, is_diff)
    def get(path, version) -> Optional[bytes]
    def is_diff(path, version) -> bool
```

**SQLite schema**:
```sql
regions (region_id INTEGER PRIMARY KEY, path TEXT UNIQUE)
chunks  (region_id, cx, cz, version, is_diff, data BLOB, PRIMARY KEY (region_id, cx, cz, version))
files   (path, version, is_diff, data BLOB, PRIMARY KEY (path, version))
```

The optional `--store-uncompressed` flag removes the zlib/gzip layer from stored chunks, allowing the SQLite WAL compression (or external tools) to act on the raw NBT bytes instead. Diffs are always stored as-is.

### chunk_diff.py — NBT-Aware Diffing

The most complex module. Handles Level 2 canonicalization, diff computation, diff application, and serialization.

**Level 2 canonicalization** (`canonicalize_chunk_level2`):
Decodes palette-indexed block/biome storage into lists of block-state dicts. This makes diffs palette-ordering-independent. The original palette encoding is stored in the diff so it can be re-applied exactly on restoration.

```python
# Before (palette-indexed — diff unstable if palette reorders):
"block_states": {"palette": [...], "data": LongArray([...])}

# After Level 2 (canonical — diff stable):
"block_states": {"blocks": [{"Name":"minecraft:stone"}, ...]}
```

**Diff operations**:

| Operation | Meaning |
|-----------|---------|
| `SET` | Set a scalar or compound value at a path |
| `DELETE` | Remove a key from a compound |
| `REPLACE` | Replace an entire subtree |
| `TRUNCATE` | Truncate a list to a given length |
| `ARRAY_PATCH` | Sparse patch of a primitive array: `[(index, value), ...]` |
| `BLOCK_CHANGES` | Compact block diff grouping indices by block state |

**List diffing strategy**:
- Sections → Y-indexed (matched by Y coordinate, not list position)
- Palette-based block/biome lists → Level 2 decode then diff on decoded form
- Entity/tile-entity lists with UUID → identity-matched by UUID
- Entity lists with Slot → identity-matched by slot
- Entity lists with (x, y, z) → identity-matched by position
- All other lists → positional diff (index-by-index)
- No set-based diffing (removed due to duplicate-item edge cases)

**Serialization**: msgpack + zlib. msgpack is used instead of JSON for binary efficiency — native byte arrays, variable-length integer encoding, and ~2× smaller output for typical diffs.

### snapshot_v2.py — Snapshot Creation

`create_snapshot_v2` orchestrates the full backup cycle:

1. Scan all `.mca` and non-region files in the world directory (excluding `session.lock`, `.DS_Store`, etc.)
2. Load the previous snapshot manifest to build a `prev_versions` lookup
3. For each chunk: retrieve the previous blob via `_get_chunk_blob_v2`, do a BLAKE3 fast-compare, if changed try to compute a diff, store whichever is smaller (if diff is below the threshold)
4. Track removed chunks and files (manifested as `R:` / `RD:` entries)
5. Write the manifest JSON to `{store}/snapshots/{version}.json`

`_get_chunk_blob_v2` handles diff chain resolution (see [Diff Chain Performance](#diff-chain-performance)).

### restore_v2.py — Snapshot Restoration

`restore_snapshot_v2` reads the manifest for a given version and for each region builds a new `.mca` file from scratch, calling `_get_chunk_blob_v2` for each chunk. Non-region files are restored via `_resolve_file_diff` for diff-based versions.

### validate.py — Semantic Validation

`validate_snapshot_v2` compares every chunk in a stored snapshot against the original world:

1. **Fast path**: BLAKE3 hash of both blobs — if identical, valid
2. **Canonical hash path**: Compute Level 2 canonical hash of both — if equal, valid
3. **Detailed path**: Parse both, compare sections semantically (block-by-block using `decode_block_states_hashed`), entity counts, tile entity counts

A module-level LRU-style cache (`_chunk_parse_cache`, max 256 entries) avoids re-parsing the same blob within a single validation run. This is keyed by `hash_bytes(blob)`, so it helps when multiple chunks share the same stored blob (common for unchanged chunks from much earlier versions that haven't been re-stored).

---

## Storage Model

### Version-Based Manifest

Each snapshot is a JSON manifest stored at `{store}/snapshots/{version}.json`. Every chunk and file entry records the **version number** when it was last changed (not a content hash):

```json
{
  "version": 3,
  "name": "After exploring the nether",
  "minecraft_version": "1.20.4",
  "data_version": 3578,
  "world_name": "MyWorld",
  "created_at": "2026-01-15T10:30:00+00:00",
  "normalize_profile": "strict",
  "enable_diffs": true,
  "regions": {
    "region/r.0.0.mca": {
      "0,0": 0,          // Full chunk stored at version 0
      "0,1": 0,          // Still pointing to version 0 (unchanged)
      "1,0": "D:3",      // Diff stored at version 3 (changed this snapshot)
      "2,5": "R:2",      // Chunk removed in this snapshot (was at version 2)
      "3,3": "RD:1"      // Chunk-as-diff removed in this snapshot
    }
  },
  "other_files": {
    "level.dat": 3,      // New full version at snapshot 3
    "playerdata/uuid.dat": "D:3"  // Diff at version 3
  },
  "stats": { ... }
}
```

**Manifest key prefixes**:

| Value form | Meaning |
|-----------|---------|
| `N` (integer) | Full chunk/file stored at version N |
| `"D:N"` | Diff stored at version N |
| `"R:N"` | Chunk/file was removed; last full version was N |
| `"RD:N"` | Chunk/file was removed; last diff version was N |

### Chunk Categories During Backup

| Category | Condition | Action |
|----------|-----------|--------|
| **Unchanged** | BLAKE3 hash matches previous blob | Record previous version number |
| **New** | No previous version in store | Store full blob at current version |
| **Updated (full)** | Changed, diff not efficient | Store full blob at current version |
| **Updated (diff)** | Changed, diff < threshold × full size | Store diff at current version |
| **Removed** | Present in prev manifest, absent from world | Record `R:` or `RD:` marker |

### SQLite Database Layout

```
{store}/store.db
├── regions(region_id, path)          — maps region paths to integer IDs
├── chunks(region_id, cx, cz, version, is_diff, data)
└── files(path, version, is_diff, data)

{store}/snapshots/
├── 0.json
├── 1.json
└── 2.json
```

The store supports an optional `--store-uncompressed` mode where chunk blobs are stored with their inner compression removed, letting SQLite's page-level compression work on raw NBT bytes. Diffs are always stored compressed (msgpack + zlib is already their native form).

---

## Chunk Processing Pipeline

### Backup Flow

```
World Directory
      │
      ▼
scan_world_files()          Recursively find all .mca and other files,
      │                     exclude session.lock, .DS_Store, etc.
      ▼
For each .mca region file:
      │
      ▼
RegionFile.iter_chunks()    Extract individual chunk blobs
      │
      ▼
BLAKE3 fast compare         hash_bytes(raw_blob) == hash_bytes(prev_blob)?
      │
      ├─── Identical ──────► Record previous version in manifest (unchanged)
      │
      └─── Different ──────► hash_chunk_canonical(blob, use_level2=prev_was_diff)
                              │
                              ├─── Same canonical hash ─► Record previous version
                              │
                              └─── Different ──────────► compute_chunk_diff(prev, curr)
                                                          │
                                                   ┌──────┴───────┐
                                                   ▼              ▼
                                            diff efficient?  diff not efficient
                                            Store diff       Store full blob
                                            "D:{version}"    {version}
```

### Restore / Diff Chain Resolution

```
Manifest entry for chunk (cx, cz):
      │
      ├─── integer N ──────► store.chunks.get(region, cx, cz, N)
      │                      (full blob, return directly)
      │
      └─── "D:N" ──────────► _get_chunk_blob_v2(store, region, cx, cz, N)

_get_chunk_blob_v2:
      │
      Walk backward collecting diffs:
      while current_version is a diff:
          diff_chain.append(deserialize_diff(data))
          current_version = store.chunks.get_previous_version(...)
      │
      base_blob = store.chunks.get(..., current_version)  # Full chunk
      │
      nbt = parse(canonicalize_level2(base_blob))
      for diff in reversed(diff_chain):          # Apply oldest→newest
          nbt = apply_nbt_diff(nbt, diff.operations)
      │
      result = _reencode_blocks(nbt)             # Re-pack palette format
      return recompress(result, compression_type)
```

---

## Diff System

### Level 2 Canonicalization

The core challenge: Minecraft's palette-based block storage means semantically identical chunks can have different binary representations if block types appear in a different palette order. Without canonicalization, an unmodified chunk that was re-saved by Minecraft with a reordered palette would appear "changed," causing a spurious diff.

**Level 2 canonicalization** solves this by decoding every section's palette + block states into a flat list of 4096 block-state dicts before diffing:

```python
# Raw section (palette-indexed, order-sensitive):
section["block_states"] = {
    "palette": [{"Name": "minecraft:air"}, {"Name": "minecraft:stone"}],
    "data": LongArray([...])   # bit-packed indices into palette
}

# After Level 2 canonicalization (decoded, order-stable):
section["block_states"] = {
    "blocks": [{"Name": "minecraft:stone"}, {"Name": "minecraft:air"}, ...]
    # 4096 entries, explicit for every block position
}
```

For biomes, the same decode is applied. After applying all diffs, `_reencode_blocks` repackages the blocks back into palette format, preserving the original palette ordering where possible.

### Section List Matching

Chunk sections (vertical 16×16×16 slices) are Y-indexed, not positionally indexed. This means adding or removing sections (e.g., building above the old height limit) generates correct minimal diffs:

```python
base_sections = {s.get('Y', s.get('y')): s for s in base.get('sections', [])}
target_sections = {s.get('Y', s.get('y')): s for s in target.get('sections', [])}
```

All other list types use positional diffing except:
- Lists with items carrying UUID / Slot / (x,y,z) identity → identity-matched
- `FIXED_SIZE_LISTS` (Pos, Motion, Rotation, etc.) → element-wise diff

### Diff Efficiency Threshold

A diff is only stored if its serialized+compressed size is below a fraction of the full chunk size:

```python
def is_efficient(self, full_chunk_size: int, threshold: float = 0.5) -> bool:
    return self.compressed_size < full_chunk_size * threshold
```

Default threshold: 50%. Chunks where the diff is larger (e.g., first-time area generation) are stored as full blobs instead.

---

## Diff Chain Performance

### Current Behavior (Linear)

Restoring a diff-based chunk requires walking backward through all intermediate versions to find the base full chunk, then re-applying every diff in order:

```
version 0: full chunk  ←── diff_v1 ←── diff_v2 ←── ... ←── diff_vN  (target)
```

For N diffs, restoration cost is O(N): N SQLite reads, N msgpack decompresses, N `apply_nbt_diff` calls. With hundreds or thousands of backups this becomes significant.

### Planned: Jump Diffs

Jump diffs are pre-computed combined diffs between non-adjacent versions at power-of-two intervals. Alongside the chain `v0→v1→v2→v3→v4→...`, the store would also hold:
- `v0→v2` (span 2)
- `v0→v4` (span 4)
- `v0→v8` (span 8)

To restore version 7 with jump diffs available, the optimal path uses the largest available jump that doesn't overshoot:
- `v0→v4` (1 application) + `v4→v6` (1) + `v6→v7` (1) = 3 applications instead of 7

In the general case this achieves O(log N) diff applications instead of O(N). The storage overhead is bounded: each new jump diff is at most as large as the full chunk, and in practice it will often be smaller because the combined diff compresses better than individual diffs applied sequentially. At most, total diff storage doubles.

Jump diffs are **optional and off by default**. They can be added to an existing store incrementally without rewriting history. A future `dragonbackup reindex --jump-diffs` command would compute and store jump diffs for all eligible chains.

Jump diffs are distinct from **materialized checkpoints** (periodically storing a new full chunk). Checkpoints reduce chain depth but increase backup size more aggressively. Jump diffs keep extra storage proportional to the number of changed versions and don't affect historical restoration semantics. Materialized checkpoints are a separate optional feature that is also off by default.

### Existing Parsing Cache

`validate.py` contains a module-level LRU cache (`_chunk_parse_cache`) that avoids re-parsing the same compressed blob within a single validation run. This is keyed by BLAKE3 hash of the blob.

**What this cache covers**: Decompression + NBT parsing of a blob that appears multiple times.

**What it does not cover**: Diff chain resolution — if the same `(region, cx, cz, version)` tuple is requested multiple times (e.g., in a multi-snapshot comparison or manual iteration), the full chain walk is repeated. A reconstruction cache keyed by `(region_path, cx, cz, version)` would help for these patterns. In current single-snapshot backup/restore/validate flows, each unique coordinate is only evaluated once, so the benefit is limited to multi-snapshot tooling.

---

## CLI Commands

All commands share a global `--store` option pointing at the backup store directory (default: `./dragon_backups`) and a `-q`/`--quiet` flag for minimal output. Machine-readable output can be requested with `--json` on most commands.

### backup

```
dragonbackup backup <world> [options]
```

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `world` | Path | required | Path to the Minecraft world directory |
| `--name`/`-n` | str | — | Human-readable snapshot label |
| `--base`/`-b` | str | most recent | Base snapshot ID for manifest diff (incremental) |
| `--no-base` | flag | off | Disable incremental mode; store all chunk hashes as new |
| `--disable-diffs` | flag | off | Store all chunks as full blobs (no diff computation) |
| `--diff-threshold` | float | 0.5 | Only store diff if `diff_size < full_size * threshold` |
| `--store-uncompressed` | flag | off | Strip internal chunk compression (best paired with whole-DB compression) |
| `--validate` | flag | off | Run semantic validation immediately after the snapshot is created |
| `--track-tags` | Path | — | Write per-NBT-tag change statistics to a JSON file (requires `--validate`) |
| `--tag-depth` | int | 1 | Ancestor path depth used when grouping tag names (requires `--validate`) |

**Note**: `--base` and `--no-base` are registered arguments but the body of `cmd_backup` does not currently use them — the backup always uses the most recent snapshot as the incremental base. These flags are dead code pending cleanup.

### restore

```
dragonbackup restore <snapshot> <output> [--region r.X.Z.mca ...]
```

Reconstructs the full world directory at `output` by walking diff chains for all chunks in the snapshot manifest. `--region` (repeatable) limits restoration to specific `.mca` files.

### list

```
dragonbackup list [--verbose]
```

Prints a table of all snapshots: version, name, chunk counts (new/updated/diff/unchanged), and total stored size. `--verbose` includes the raw manifest JSON.

### verify

```
dragonbackup verify <snapshot>
```

Confirms that every blob hash referenced in the snapshot manifest exists in the store. Does not check semantic correctness, only structural completeness.

### validate

```
dragonbackup validate <snapshot> <world> [--max-errors N] [--track-tags file] [--tag-depth N]
```

Semantically validates the stored snapshot against the original world directory by restoring each chunk and comparing block-by-block. Reports hash mismatches and structural differences. More thorough than `verify`.

### info

```
dragonbackup info <snapshot>
```

Prints detailed metadata for a single snapshot.

### stats

```
dragonbackup stats
```

Prints aggregate statistics about the store: total snapshots, total chunk blobs, full vs. diff ratio, store sizes.

### dump-chunk

```
dragonbackup dump-chunk <region> <x> <z> [--from-store] [--version N] [--max-array N] [--output file] [--show-types]
```

Dumps the NBT structure of a single chunk as human-readable JSON. With `--from-store` reads from the V2 SQLite store (requires `--version`); without it reads directly from a region file. `x` and `z` are coordinates **within** the region file (0–31).

### recompress-v2

```
dragonbackup recompress-v2 [--decompress]
```

Toggles per-chunk internal compression in the SQLite database. `--decompress` strips inner compression from all full chunk blobs, making the store optimal for whole-database compressors (e.g., zstd on the `.db` file).

### migrate

```
dragonbackup migrate <source> <dest> [--to-sqlite]
```

Migrates a store between the legacy file-based format and the current SQLite format. The V1 file-based format is no longer written, but this command can import old stores.

---

## Testing & Validation

### Semantic Validation (`validate.py`)

`validate_snapshot_v2` is the primary correctness tool. It restores every chunk that was modified in a snapshot and performs a three-level comparison against the original `.mca` file:

1. **BLAKE3 fast path** — exact blob match; trivially passes.
2. **Canonical hash path** — re-hash both blobs using `hash_chunk_canonical` (Level 2 canonicalize + hash); passes if hashes match.
3. **Deep semantic comparison** — decode both blobs to block-state dicts and compare field by field, reporting per-tag differences.

An LRU cache (`_chunk_parse_cache`, 256 entries) avoids re-parsing the same compressed blob during a single run.

Use `dragonbackup validate <version> <world>` to invoke this from the CLI, or pass `--validate` to `backup` to run it automatically after creation.

### Debug and Analysis Scripts

The `tests/` directory contains standalone scripts for targeted investigation. They are not part of any automated test suite — they are hand-run tools:

| Script | Purpose |
|--------|---------|
| `test_roundtrip.py` | Full round-trip: backup → restore → compare with original |
| `test_diff_e2e.py` | End-to-end test of diff computation and application |
| `test_chunk_diff.py` | Unit-level tests for `chunk_diff.py` |
| `profile_full_backup.py` | Wall-time and SQLite query profiling for a full backup run |
| `profile_bottlenecks.py` | Detailed per-function timing via `cProfile` |
| `debug_chunk_diff.py` | Inspect a specific chunk's diff chain interactively |
| `analyze_chunk_diffs.py` | Aggregate which NBT fields change most across a snapshot pair |
| `analyze_diff_potential.py` | Estimate compression gains from diffing before implementing |
| `perf_comparison.py` | Compare backup performance across store configurations |

### Running a Quick Sanity Check

```bash
# Create a test backup
python -m dragonbackup backup "Sample Worlds/Tests/vanilla-1141/world" \
    --store tmp/test_store --name baseline

# Take a second snapshot (simulating an in-game change)
python -m dragonbackup backup "Sample Worlds/Tests/vanilla-1141/world" \
    --store tmp/test_store --name incremental --validate

# Restore and compare
python -m dragonbackup restore 2 tmp/test_restore --store tmp/test_store
```

---

## Mod Integration Plan

### Goal

Allow a running Minecraft server to automatically trigger backups without manual `/save-off` shell access. The integration is split into a thin server-side mod and the existing external Python backup process.

### Architecture

```
 Minecraft Server Process
 ┌────────────────────────────┐
 │  Thin Mod (Fabric/Forge)   │
 │  - /dragonbackup command       │
 │  - Pause saves (save-off)  │
 │  - Spawn backup process    │──── fork/exec ────► Python backup process
 │  - Resume saves (save-on)  │                     (src/dragonbackup/...)
 │  - Scheduler (optional)    │◄─── completion ─────
 └────────────────────────────┘
```

The mod is intentionally thin: it handles only the lifecycle contract (pause/resume world saves and launch the process). All backup logic stays in Python.

### Lifecycle Contract

1. Mod receives backup trigger (manual command or scheduler).
2. Mod runs `/save-off` to flush and pause chunk writes.
3. Mod waits for the server to report the save is complete.
4. Mod spawns the Python backup process (full path to `dragonbackup backup <world> --store <store>`).
5. Mod monitors the process; on completion, runs `/save-on`.
6. Mod posts completion message to the configured channel (in-game chat, RCON log, etc.).

### External Process Interface

The interface between the mod and the Python process is a subprocess call. Arguments are passed on the command line. The process exit code signals success (0) or failure (non-zero). Stdout/stderr are optionally logged by the mod.

Future iterations may add a lightweight socket or file-based status channel so the mod can stream progress updates to players (e.g., "Backup 45% complete").

### Implementation Slices

**Slice A** — Minimum viable: commands + lifecycle (no scheduler)
- `/dragonbackup start` command
- `save-off` → spawn → wait → `save-on` flow
- Success/failure message in chat

**Slice B** — Scheduler + retention
- Configurable interval scheduling
- Maximum snapshot retention count
- Automatic pruning of old snapshots

The two slices are independent. Slice A provides useful functionality without Slice B.

### Target Mod Loaders

Primary target: **Fabric** (modern, widely used for server-side mods).
Secondary: **NeoForge** or **Forge** compatibility layer.

The mod uses only server-side APIs (no client rendering) so it can be a pure server-side mod requiring no installation on players' clients.

---

## Planned Next Steps

### 1. Jump Diffs (O(log N) Chain Evaluation)

Implement power-of-2 combined diffs stored alongside the linear chain. Add `compute_jump_diffs(store, region, cx, cz)` after each backup that stores pre-computed `v0→v2`, `v0→v4`, etc. entries. Update `_get_chunk_blob_v2` to use the best available jump diff. Add a `reindex --jump-diffs` subcommand to compute jump diffs for existing stores.

### 2. Define External Process Interface / Mod Protocol

Write a spec document (`docs/mod-interface.md`) describing the exact command-line interface, exit codes, and optional status protocol between the Fabric mod and the Python process. Lock this down before writing Java code.

### 3. Build Thin Fabric Mod Prototype (Slice A)

Implement `/dragonbackup start`, the save-off/save-on lifecycle, and process spawning. Test against a live server. No scheduler yet.

### 4. Normalization Dead Code Removal

- `cli.py`: Remove dead imports (`parse_compression_choice`, `COMPRESSION_CHOICES`, `normalize_chunk_blob`); remove `normalize = NormalizeProfile.STRICT` variable; clean up `--base`/`--no-base` dead parser args.
- `snapshot_v2.py`: Remove `normalize` and `diff_normalize` parameters from `create_snapshot_v2`.
- `hashing.py`: Remove `normalize_profile` parameter from `hash_chunk_canonical`; delete dead `if normalize_profile != 'strict'` branch.
- `chunk_diff.py`: Remove `diff_normalize` parameter from `compute_nbt_diff` and `compute_chunk_diff`; delete `DIFF_IGNORE_FIELDS`.
- `validate.py`: Remove `from .normalize import NormalizeProfile`.

### 5. Partial Restoration

Add `--chunk` / `--coordinate-range` options to `restore` so operators can restore a specific region of the world without overwriting unaffected chunks. Useful for recovering a griefed area while preserving recent player builds elsewhere.

### 6. Scheduling & Retention Policies

Add a `schedule` subcommand or config file support so `dragonbackup` can be invoked by a system scheduler with an automatically-managed retention window (e.g., keep last 24 hourly + 7 daily + 4 weekly snapshots).
