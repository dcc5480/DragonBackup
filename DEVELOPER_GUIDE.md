# Developer Guide: Minecraft Chunk Backup System

This guide provides a comprehensive overview of the Minecraft world backup system, including its architecture, key algorithms, and guidance for conducting analysis and extending the system.

## Table of Contents

1. [System Overview](#system-overview)
2. [Architecture](#architecture)
3. [Core Components](#core-components)
4. [Storage Model](#storage-model)
5. [Chunk Processing Pipeline](#chunk-processing-pipeline)
6. [Diff System](#diff-system)
7. [CLI Commands](#cli-commands)
8. [Analysis Tools](#analysis-tools)
9. [Testing](#testing)
10. [Future Enhancements](#future-enhancements)

---

## System Overview

This system implements **chunk-level deduplicated backups** for Minecraft Java Edition worlds. Instead of storing complete copies of world files, it exploits the fact that most chunks remain unchanged between backups.

### Key Features

- **Content-addressable storage**: Chunks are identified by their content hash
- **Two-level normalization**: Separate profiles for hashing (deduplication) and diff computation
- **NBT-aware diffing**: Compact diffs at the field level, not byte level
- **Recursive diff chains**: Diffs can reference other diffs as base chunks
- **Cross-version support**: Works with Minecraft 1.14+ (both old `Level` and new 1.18+ formats)

### Storage Efficiency

Typical results with `--normalize aggressive`:

| Scenario | Without Diffs | With Diffs |
|----------|---------------|------------|
| Initial backup | ~42 MB | ~42 MB (baseline) |
| Minor changes | ~2.5 MB (full chunks) | ~0.6 MB (diffs) |
| Moderate changes | ~1 MB | ~0.4 MB |

---

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                        CLI (cli.py)                              │
│  backup, restore, list, info, compare, stats, verify             │
└─────────────────────────────────────────────────────────────────┘
                              │
         ┌────────────────────┼────────────────────┐
         ▼                    ▼                    ▼
┌─────────────────┐  ┌─────────────────┐  ┌─────────────────┐
│  snapshot.py    │  │   restore.py    │  │   store.py      │
│ create_snapshot │  │restore_snapshot │  │  BackupStore    │
│ list_snapshots  │  │                 │  │  ChunkStore     │
│ compare_snapshots│ │                 │  │  FileStore      │
└─────────────────┘  └─────────────────┘  │  DiffStore      │
         │                    │           └─────────────────┘
         │                    │                    │
         ▼                    ▼                    ▼
┌─────────────────────────────────────────────────────────────────┐
│                     Core Libraries                               │
├─────────────────┬─────────────────┬─────────────────────────────┤
│   region.py     │    nbt.py       │       hashing.py            │
│ RegionFile      │ parse_nbt       │  hash_chunk_canonical       │
│ ChunkData       │ serialize_nbt   │  decompress_chunk_blob      │
│ RegionFileWriter│ NBT types       │  hash_bytes                 │
├─────────────────┴─────────────────┴─────────────────────────────┤
│   normalize.py           │        chunk_diff.py                 │
│ NormalizeProfile         │  compute_chunk_diff                  │
│ normalize_chunk_nbt      │  apply_chunk_diff                    │
│ VOLATILE_FIELDS          │  serialize/deserialize_diff          │
└─────────────────────────────────────────────────────────────────┘
```

---

## Core Components

### region.py - Region File I/O

Handles Minecraft's `.mca` region file format:

```python
class RegionFile:
    def __init__(self, path: Path)
    def get_chunk(self, x: int, z: int) -> Optional[ChunkData]
    def iter_chunks(self) -> Iterator[Tuple[int, int, ChunkData]]

class ChunkData:
    compression: CompressionType  # GZIP, ZLIB, NONE, LZ4
    data: bytes                   # Raw compressed NBT
    def get_raw_blob(self) -> bytes  # Returns length + compression + data

class RegionFileWriter:
    def add_chunk(self, x: int, z: int, blob: bytes, compression: CompressionType)
    def write(self, output_path: Path)
```

**Region file format**:
- 4096 bytes: Location table (1024 × 4-byte entries)
- 4096 bytes: Timestamp table (1024 × 4-byte entries)
- Variable: Chunk data sectors (4KB aligned)

**Chunk blob format**:
- 4 bytes: Length (big-endian)
- 1 byte: Compression type (1=gzip, 2=zlib, 3=none, 4=lz4)
- N bytes: Compressed NBT data

### nbt.py - NBT Parser/Serializer

Full implementation of Minecraft's Named Binary Tag format:

```python
def parse_nbt(data: bytes, compressed: bool = True) -> Tuple[str, NBTValue]
def serialize_nbt(name: str, value: NBTValue) -> bytes
def serialize_nbt_canonical(name: str, value: NBTValue) -> bytes  # Sorted keys
```

**NBT Types**:
- Primitives: `int`, `float`, `str`, `bytes`
- Arrays: `ByteArray`, `IntArray`, `LongArray` (custom classes)
- Compounds: `dict`
- Lists: `list`

**Key insight**: `serialize_nbt_canonical` sorts compound keys alphabetically, producing deterministic output for hashing.

### normalize.py - NBT Normalization

Removes volatile fields that change without semantic meaning:

```python
class NormalizeProfile(Enum):
    STRICT = "strict"       # No changes
    STANDARD = "standard"   # Remove InhabitedTime, LastUpdate
    AGGRESSIVE = "aggressive"  # + Heightmaps, lighting, tick counts

def normalize_chunk_nbt(nbt: dict, profile: NormalizeProfile) -> dict
```

**Volatile fields removed by profile**:

| Profile | Fields Removed |
|---------|----------------|
| strict | None |
| standard | InhabitedTime, LastUpdate |
| aggressive | + Heightmaps, BlockLight, SkyLight, isLightOn, Lights, PostProcessing, etc. |

### hashing.py - Content Hashing

Uses BLAKE3 for fast, secure hashing:

```python
def hash_bytes(data: bytes) -> str  # 64-char hex
def hash_chunk_canonical(blob: bytes, normalize_profile: str) -> str
def decompress_chunk_blob(blob: bytes) -> bytes
```

**Canonical hash pipeline**:
1. Decompress chunk blob
2. Parse NBT
3. Apply normalization (removes volatile fields)
4. Serialize with sorted keys
5. BLAKE3 hash → 64-char hex

### store.py - Storage Backend

Content-addressable storage with three stores:

```python
class BackupStore:
    chunks: ChunkStore    # Full compressed chunk blobs
    files: FileStore      # Non-region files (level.dat, etc.)
    diffs: DiffStore      # Serialized chunk diffs
    snapshots_path: Path  # JSON manifests
```

**Directory layout**:
```
backup_store/
├── chunks/
│   └── ab/abc123.../abc123....chunk
├── files/
│   └── cd/cdef78.../cdef78....blob
├── diffs/
│   └── ef/efgh90.../efgh90....diff
└── snapshots/
    └── 2024-01-15T10-30-00Z.json
```

### chunk_diff.py - NBT-Aware Diffing

Computes compact diffs between chunk versions:

```python
@dataclass
class ChunkDiff:
    base_hash: str
    operations: List[Tuple[str, DiffOperation, Any]]
    compressed_size: int

def compute_chunk_diff(base_blob, target_blob, base_hash, ...) -> ChunkDiff
def apply_chunk_diff(base_blob, diff, ...) -> bytes
def serialize_diff(diff: ChunkDiff) -> bytes  # Compressed JSON
def deserialize_diff(data: bytes) -> ChunkDiff
```

**Diff operations**:
- `SET`: Set value at path
- `DELETE`: Remove key from compound
- `INSERT`: Insert into list
- `REMOVE`: Remove from list
- `REPLACE`: Replace entire subtree

**Special handling for Sections**:
Chunk sections are matched by Y-coordinate, not list index, allowing correct diffing when sections are added/removed.

---

## Storage Model

### Chunk Categories

When creating a snapshot, chunks are classified as:

| Category | Description | Storage |
|----------|-------------|---------|
| **Unchanged** | Same hash as base snapshot | Manifest: `"="` |
| **Deduplicated** | Hash exists in store | Manifest: `<hash>` |
| **Added** | New chunk (not in base) | Store: full chunk |
| **Updated** | Changed, diff not efficient | Store: full chunk |
| **Diff** | Changed, diff is efficient | Store: diff, Manifest: `"D:<hash>"` |

### Manifest Format

```json
{
  "snapshot_id": "2024-01-15T10-30-00Z",
  "name": "Before exploration",
  "minecraft_version": "1.20.4",
  "normalize_profile": "aggressive",
  "base_snapshot": "2024-01-14T...",
  "enable_diffs": true,
  "diff_normalize": "aggressive",
  "regions": {
    "region/r.0.0.mca": {
      "0,0": "=",                    // Unchanged from base
      "0,1": "abc123...",            // Full chunk hash
      "1,0": "D:def456..."           // Diff-based chunk
    }
  },
  "other_files": {
    "level.dat": "hash..."
  },
  "stats": {
    "total_chunks": 14932,
    "added_chunks": 21,
    "updated_chunks": 0,
    "diff_chunks": 2508,
    ...
  }
}
```

### Diff Chain Resolution

Diffs can reference chunks that are themselves stored as diffs:

```
chunk_v0 (full) ← diff_v1 ← diff_v2 ← diff_v3
```

Resolution is recursive with depth limit (100) to prevent infinite loops:

```python
def _restore_chunk_from_diff(store, target_hash, _depth=0):
    if _depth > 100:
        return None
    diff = deserialize_diff(store.diffs.get(target_hash))
    
    if store.chunks.has(diff.base_hash):
        base_blob = store.chunks.get(diff.base_hash)
    elif store.diffs.has(diff.base_hash):
        base_blob = _restore_chunk_from_diff(store, diff.base_hash, _depth + 1)
    
    return apply_chunk_diff(base_blob, diff)
```

---

## Chunk Processing Pipeline

### Backup Flow

```
World Directory
      │
      ▼
┌─────────────────┐
│ Scan region     │ For each .mca file
│ files           │
└─────────────────┘
      │
      ▼
┌─────────────────┐
│ Extract chunks  │ RegionFile.iter_chunks()
│ (raw blobs)     │
└─────────────────┘
      │
      ▼
┌─────────────────┐
│ Compute hash    │ hash_chunk_canonical(blob, normalize_profile)
│ (canonical)     │ → Decompress → Parse → Normalize → Serialize → Hash
└─────────────────┘
      │
      ▼
┌─────────────────┐
│ Check if new    │ store.chunks.has(hash) OR store.diffs.has(hash)?
└─────────────────┘
      │
      ├─── Exists ───► Record hash in manifest
      │
      └─── New ───►┌─────────────────┐
                   │ Has base chunk? │
                   └─────────────────┘
                         │
            ┌────────────┴────────────┐
            ▼                         ▼
   ┌─────────────────┐      ┌─────────────────┐
   │ Compute diff    │      │ Store full      │
   │ against base    │      │ chunk           │
   └─────────────────┘      └─────────────────┘
            │
            ▼
   ┌─────────────────┐
   │ Diff efficient? │ diff.compressed_size < chunk_size * threshold
   └─────────────────┘
            │
      ┌─────┴─────┐
      ▼           ▼
   Store diff   Store full chunk
   "D:<hash>"   "<hash>"
```

### Restore Flow

```
Snapshot Manifest
      │
      ▼
┌─────────────────┐
│ Resolve "="     │ Follow base_snapshot chain
│ markers         │
└─────────────────┘
      │
      ▼
For each region:
      │
      ▼
┌─────────────────┐
│ Create          │ RegionFileWriter
│ RegionFileWriter│
└─────────────────┘
      │
      ▼
For each chunk:
      │
      ├─── "D:<hash>" ──►┌─────────────────┐
      │                  │ Restore from    │
      │                  │ diff chain      │
      │                  └─────────────────┘
      │
      └─── "<hash>" ────►┌─────────────────┐
                         │ Get from        │
                         │ chunk store     │
                         └─────────────────┘
      │
      ▼
┌─────────────────┐
│ Write to region │ writer.add_chunk()
└─────────────────┘
      │
      ▼
┌─────────────────┐
│ Finalize region │ writer.write()
└─────────────────┘
```

---

## Diff System

### Two-Level Canonicalization

The system uses two independent canonicalization levels:

**Level 1 (Hashing/Deduplication)**:
- Controlled by `--normalize` flag
- Applied to produce canonical hash for deduplication
- Stored chunk is NEVER modified (original compression preserved)

**Level 2 (Diff Computation)**:
- Controlled by `--diff-normalize` flag
- Applied when computing diffs between chunks
- Ignores volatile fields that would create spurious diff operations

### Diff Normalization

When computing diffs, volatile fields can be ignored:

```python
DIFF_IGNORE_FIELDS = {
    'strict': set(),
    'standard': {'InhabitedTime', 'LastUpdate'},
    'aggressive': {
        'InhabitedTime', 'LastUpdate', 'Heightmaps',
        'BlockLight', 'SkyLight', 'block_light', 'sky_light',
        'isLightOn', 'Lights'
    }
}
```

### Section Matching

Chunk sections (vertical 16×16×16 slices) are matched by Y-coordinate, not list index:

```python
# Build Y-indexed sections map
base_sections = {s.get('Y'): s for s in base.get('Sections', [])}
target_sections = {s.get('Y'): s for s in target.get('Sections', [])}

# Compare by Y coordinate
for y in all_y_coords:
    base_section = base_sections.get(y)
    target_section = target_sections.get(y)
    # Compute diff...
```

This correctly handles:
- Sections added (new Y levels)
- Sections removed (empty Y levels)
- Sections modified (same Y, different content)

### Diff Efficiency Threshold

Diffs are only stored if smaller than the full chunk:

```python
def is_efficient(self, full_chunk_size: int, threshold: float = 0.5) -> bool:
    return self.compressed_size < full_chunk_size * threshold
```

Default threshold: 50% (diff must be less than half the full chunk size).

---

## CLI Commands

### backup

```bash
python -m mcbackup backup /path/to/world --store ./backups [options]

Options:
  --name, -n         Human-readable snapshot name
  --normalize, -N    Deduplication mode: strict|standard|aggressive
  --base, -b         Base snapshot ID for incremental
  --no-base          Disable incremental mode
  --disable-diffs    Store full chunks instead of diffs
  --diff-normalize   Diff normalization: strict|standard|aggressive
  --diff-threshold   Efficiency threshold (default: 0.5)
  --quiet, -q        Suppress output
```

### restore

```bash
python -m mcbackup restore <snapshot_id> /path/to/output --store ./backups
```

### list

```bash
python -m mcbackup list --store ./backups

ID                       Name            Profile    Chunks  Added   Upd  Diff       Size
-----------------------------------------------------------------------------------------------
2024-01-15T10-30-00Z     Initial         aggressive  14924      0     0     0   41.82MB
2024-01-16T10-30-00Z     After changes   aggressive  14932     21     0  2508    1.15MB
```

### info

```bash
python -m mcbackup info <snapshot_id> --store ./backups
```

### compare

```bash
python -m mcbackup compare <snapshot1> <snapshot2> --store ./backups
```

### stats

```bash
python -m mcbackup stats --store ./backups
```

---

## Analysis Tools

Several scripts in `tmp/` support analysis and debugging:

### analyze_chunk_diffs.py

Identifies which NBT fields differ between chunk versions after normalization:

```bash
python tmp/analyze_chunk_diffs.py
```

Output shows:
- Count of chunks that differ
- Top fields causing differences
- Sample values

Useful for tuning normalization profiles.

### analyze_palettes.py

Analyzes palette-based block storage to understand block changes:

```bash
python tmp/analyze_palettes.py
```

Decodes `BlockStates` long arrays to show actual block changes, not just palette reordering.

### analyze_diff_fast.py

Quick estimate of diff potential using zlib dictionary compression:

```bash
python tmp/analyze_diff_fast.py
```

Uses zlib with the base chunk as a dictionary to estimate how much diff compression would save.

### test_chunk_diff.py

Tests the diff computation and application pipeline:

```bash
python tmp/test_chunk_diff.py
```

### test_diff_e2e.py

End-to-end test of backup and restore with diffs:

```bash
python tmp/test_diff_e2e.py
```

---

## Testing

### Manual Testing

1. **Create test backups**:
```bash
python -m mcbackup backup "Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-0" \
    --store tmp/test_store --normalize aggressive
```

2. **Create incremental with diffs**:
```bash
python -m mcbackup backup "Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-1" \
    --store tmp/test_store --normalize aggressive --diff-normalize aggressive
```

3. **Restore and verify**:
```bash
python -m mcbackup restore <snapshot_id> tmp/restored --store tmp/test_store
```

4. **Load in Minecraft**: Open the restored world to verify it loads correctly.

### Automated Tests

```bash
python tmp/test_diff_e2e.py
python tmp/test_roundtrip_backup.py
```

---

## Future Enhancements

### Performance Improvements

1. **Parallel chunk processing**: Process multiple chunks concurrently during backup/restore
2. **Diff caching**: Cache restored diff-based chunks to avoid repeated chain resolution
3. **Incremental region scanning**: Only scan regions modified since last backup (using file timestamps)
4. **Memory-mapped region files**: Use mmap for faster region file I/O

### Compression Improvements

1. **Smarter diff base selection**: Choose the most similar chunk as diff base, not just the previous version
2. **Re-basing long diff chains**: Periodically store full chunks to limit chain depth
3. **Block-level diffing**: For chunks with few block changes, store only changed blocks
4. **Cross-snapshot deduplication**: Share diffs across unrelated snapshots with similar chunks

### Cross-Version Compatibility

1. **Version-agnostic block IDs**: Map palette entries to canonical block names for cross-version diffing
2. **Format migration**: Handle NBT structure changes between Minecraft versions
3. **Mod compatibility testing**: Verify with popular mod frameworks (Forge, Fabric)

### Usability Enhancements

1. **Web UI**: Browser-based interface for viewing and managing backups
2. **Scheduled backups**: Integration with system schedulers (cron, Windows Task Scheduler)
3. **Remote storage**: Support for S3, Google Cloud Storage, etc.
4. **Snapshot branching**: Create branches for experimental changes

### Analysis Tools

1. **Change visualization**: Generate visual diffs showing block changes on a map
2. **Storage analytics**: Detailed breakdown of what's consuming space
3. **Deduplication report**: Show which chunks are shared across snapshots

---

## Appendix: Minecraft World Structure

### Directory Layout

```
world/
├── level.dat              # World metadata
├── level.dat_old          # Backup of level.dat
├── session.lock           # Lock file (exclude from backup)
├── icon.png               # World icon
├── region/                # Overworld terrain
│   └── r.X.Z.mca
├── entities/              # Overworld entities (1.17+)
│   └── r.X.Z.mca
├── poi/                   # Points of interest
│   └── r.X.Z.mca
├── DIM-1/                 # Nether
│   ├── region/
│   ├── entities/
│   └── poi/
├── DIM1/                  # The End
│   └── ...
├── data/                  # Game data files
│   ├── raids.dat
│   ├── villages.dat
│   └── ...
├── datapacks/             # Data packs
├── playerdata/            # Per-player data
└── stats/                 # Statistics
```

### Chunk NBT Structure (1.18+)

```
{
  "DataVersion": 3578,
  "xPos": 0,
  "zPos": 0,
  "yPos": -4,
  "Status": "minecraft:full",
  "LastUpdate": 12345,
  "InhabitedTime": 6789,
  "sections": [
    {
      "Y": -4,
      "block_states": {
        "palette": [
          {"Name": "minecraft:bedrock"},
          {"Name": "minecraft:stone"}
        ],
        "data": [...]  # LongArray of packed palette indices
      },
      "biomes": {...},
      "BlockLight": [...],
      "SkyLight": [...]
    },
    ...
  ],
  "Heightmaps": {...},
  "block_entities": [...],
  "fluid_ticks": [...],
  "block_ticks": [...],
  "PostProcessing": [...],
  "structures": {...}
}
```

### Pre-1.18 Chunk Structure

```
{
  "Level": {
    "xPos": 0,
    "zPos": 0,
    "Sections": [
      {
        "Y": 0,
        "Palette": [...],
        "BlockStates": [...],
        "BlockLight": [...],
        "SkyLight": [...]
      }
    ],
    "Biomes": [...],
    "Heightmaps": {...},
    "TileEntities": [...],
    "Entities": [...],  # Entities in chunk (pre-1.17)
    ...
  },
  "DataVersion": 2586
}
```
