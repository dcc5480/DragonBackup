# Minecraft World Backup Compression System

## Abstract

This project implements a **chunk-level deduplicated backup system** for Minecraft Java Edition worlds. Rather than storing complete copies of world files for each backup, we exploit the fact that most chunks remain unchanged between backups. By hashing each chunk's content and storing only unique chunks, we can achieve significant storage savings—especially for worlds with many backups over time.

The system parses Minecraft's binary region file format, extracts individual chunks, converts them to a canonical (normalized) representation, and uses content-addressable storage to deduplicate identical chunks across snapshots. This approach works across Minecraft versions and supports modded worlds.

---

## Key Concepts

### What is a Chunk?

A Minecraft world is divided into **chunks**—16×16 block columns extending from bedrock to sky limit. Chunks are the fundamental unit of world storage and loading. A typical world contains thousands of chunks, but players usually only modify a small subset during any play session.

### Region Files (.mca)

Minecraft stores chunks in **region files** (`.mca`), each containing up to 1024 chunks (a 32×32 chunk grid). The region file format is:

```
┌─────────────────────────────────────┐
│  Location Table (4096 bytes)        │  ← 1024 entries × 4 bytes each
├─────────────────────────────────────┤
│  Timestamp Table (4096 bytes)       │  ← 1024 entries × 4 bytes each
├─────────────────────────────────────┤
│  Chunk Data Sectors (variable)      │  ← Compressed chunk data
└─────────────────────────────────────┘
```

Each **location entry** (4 bytes) contains:
- **Offset** (3 bytes): Sector number where chunk data begins
- **Sector count** (1 byte): Number of 4KB sectors the chunk occupies

Each chunk's data begins with:
- **Length** (4 bytes, big-endian): Size of compressed data + 1
- **Compression type** (1 byte): 1=gzip, 2=zlib, 3=uncompressed, 4=LZ4
- **Compressed NBT data** (variable): The actual chunk content

### NBT (Named Binary Tag)

**NBT** is Minecraft's binary serialization format for structured data. It's a tree of typed, named tags similar to JSON but binary. Chunk data, player inventories, and entity data all use NBT.

Key NBT tag types:
- **Compound**: Dictionary/map of named tags (like JSON object)
- **List**: Ordered list of same-type tags (like JSON array)
- **Primitives**: Byte, Short, Int, Long, Float, Double, String
- **Arrays**: ByteArray, IntArray, LongArray

### Content-Addressable Storage & Deduplication

Instead of organizing files by name/path, **content-addressable storage** uses the hash of content as the identifier. Two identical chunks produce the same hash, so they're stored only once regardless of which world or snapshot they came from.

```
Chunk A (hash: abc123) ──┐
                         ├──► Store once as chunk_store/ab/abc123.chunk
Chunk B (hash: abc123) ──┘
```

### Canonical Representation

To maximize deduplication, we need **canonical (normalized) representations** of chunks. Two chunks that are semantically identical should hash the same, even if their binary representations differ due to:
- Different key ordering in compound tags
- Volatile metadata (timestamps, light levels)
- Version-specific formatting differences

---

## Project Phases

### Phase 0: Reversibility Validation

**Goal**: Prove we can safely round-trip chunk data before building the full system.

This is a critical foundation—if we can't perfectly restore chunks, the backup system is useless.

#### Step 0.1: Basic Round-Trip Test

Implement and verify:

| Function | Purpose |
|----------|---------|
| `extract_chunk_blob()` | Read raw compressed chunk from region file |
| `decompress()` | Decompress using appropriate algorithm |
| `parse_nbt()` | Parse binary NBT into Python data structure |
| `serialize_to_nbt()` | Convert Python structure back to binary NBT |
| `recompress()` | Compress with original compression type |

**Verification criteria**:
1. Parsed NBT trees are structurally equal before/after
2. Minecraft successfully loads restored chunks in-game
3. No data loss or corruption

#### Step 0.2: SNBT Round-Trip Test (Optional but Recommended)

Test the text serialization path:
- `serialize_to_snbt()` → `parse_snbt()` → `serialize_to_nbt()`
- Verify tree equality at each stage

---

### Phase 1: Region File Parsing & Core Infrastructure

**Goal**: Build robust parsing for all region file types.

#### Step 1.1: Region File Parser

Implement `RegionFile` class capable of:
- Parsing location and timestamp tables
- Iterating over all chunks in a region
- Extracting individual chunks by coordinate
- Handling all compression types (gzip, zlib, uncompressed, LZ4)

```python
class RegionFile:
    def __init__(self, path: Path)
    def get_chunk(self, x: int, z: int) -> Optional[ChunkData]
    def iter_chunks(self) -> Iterator[Tuple[int, int, ChunkData]]
```

#### Step 1.2: NBT Parser

Build a complete NBT parser/serializer:
- Parse all tag types
- Handle both big-endian (Java) format
- Support gzip and zlib wrapped NBT
- Preserve exact binary fidelity for non-canonical mode

#### Step 1.3: Canonical Serialization

Implement deterministic serialization:
- **Sort compound tag keys** alphabetically
- **Stable list ordering** (preserve original order)
- **Optional volatile field removal** (configurable):
  - `InhabitedTime` (time players spent in chunk)
  - `LastUpdate` (tick when chunk was last saved)
  - Light arrays (recalculated by Minecraft)
  - Heightmaps (recalculated by Minecraft)

#### Step 1.4: Hashing System

Choose **BLAKE3** for hashing (fast, secure, modern). For each chunk:

```python
canonical_bytes = serialize_canonical(chunk_nbt)
chunk_hash = blake3(canonical_bytes).hexdigest()
```

Store chunks in a content-addressable structure:
```
chunk_store/
  ab/
    abc123def456....chunk    # First 2 chars of hash as directory
  cd/
    cdef789012....chunk
```

Store the **original compressed blob** (not canonical form) to preserve exact Minecraft compatibility on restore.

---

### Phase 2: Snapshot System

**Goal**: Create and manage point-in-time snapshots.

#### Step 2.1: Snapshot Format

Define a JSON manifest for each snapshot:

```json
{
  "snapshot_id": "2024-01-15T10:30:00Z",
  "minecraft_version": "1.20.4",
  "data_version": 3700,
  "world_name": "MyWorld",
  "created_at": "2024-01-15T10:30:00Z",
  "regions": {
    "region": {
      "r.0.0.mca": {
        "0,0": "abc123...",
        "0,1": "def456...",
        ...
      }
    },
    "entities": { ... },
    "poi": { ... }
  },
  "other_files": {
    "level.dat": "hash...",
    "icon.png": "hash..."
  }
}
```

#### Step 2.2: Backup Command

```bash
python -m dragonbackup backup /path/to/world --name "Before exploration"
```

Process:
1. Scan all region files (region/, entities/, poi/)
2. For each chunk: compute hash, store if new
3. Copy non-region files (level.dat, etc.) to file store
4. Write snapshot manifest

#### Step 2.3: Non-Region File Handling

World saves contain many files beyond region data. Based on analysis of vanilla and heavily modded worlds:

| File Category | Examples | Typical Size | Handling Strategy |
|---------------|----------|--------------|-------------------|
| **World metadata** | `level.dat`, `level.dat_old` | 2KB - 160KB | Hash & store as-is |
| **Player data** | `playerdata/*.dat` | <1KB each | Hash & store as-is |
| **Game data** | `data/*.dat` (villages, raids, etc.) | <50KB each | Hash & store as-is |
| **Mod data** | `AE2/`, `buildcraft/`, `cofh/`, etc. | Variable, usually small | Hash & store as-is |
| **Mod configs** | `*.cfg`, `*.json` in world folder | <50KB each | Hash & store as-is |
| **Statistics** | `stats/*.json`, `advancements/*.json` | <1KB each | Hash & store as-is |
| **Assets** | `icon.png` | <10KB | Hash & store as-is |
| **Lock files** | `session.lock` | 3-8 bytes | Exclude or regenerate |
| **Dimension folders** | `DIM-1/`, `DIM1/`, `DIM*/` | Contains region/ subfolders | Recurse for regions |

**Key insight**: Non-region files are small enough that chunk-level deduplication is unnecessary. Simple whole-file hashing provides adequate deduplication (identical `level.dat` across backups shares storage).

**Storage structure**:
```
file_store/
  ab/
    abc123....blob    # Any non-region file, keyed by content hash
```

**Modded world considerations**:
- Many mod-specific folders and files (50+ in heavily modded packs)
- Dimension IDs can be arbitrary (e.g., `DIM_MYST34/`, `DIM_SPACESTATION10/`)
- Some mods create empty placeholder directories
- Preserve full directory structure in snapshot manifest

#### Step 2.4: Snapshot Management

- List snapshots with metadata
- Compare snapshots (show changed chunks)
- Delete snapshots (with orphan chunk cleanup)

---

### Phase 3: Entity & POI Handling

**Goal**: Extend deduplication to all region-format files.

Minecraft 1.17+ stores entities separately:
- `entities/*.mca` - Mob and item data
- `poi/*.mca` - Points of interest (villager job sites, etc.)

These use the same region format but contain different NBT structures. Our parser should handle them identically.

#### Step 3.1: Unified Region Handler

Create abstraction that handles all region types:

```python
class WorldScanner:
    def scan_dimension(self, dimension_path: Path) -> Dict[str, Dict[str, str]]:
        """Returns {region_type: {chunk_coord: hash}}"""
```

#### Step 3.2: Shared vs. Separate Stores

**Decision point**: Use one chunk store for all data types, or separate stores?

**Recommendation**: Single store with type prefix in hash or metadata. Chunks from different sources won't collide (different NBT structure), and a unified store simplifies management.

---

### Phase 4: Restoration Tool

**Goal**: Rebuild complete, playable worlds from snapshots.

#### Step 4.1: Region File Writer

Implement region file reconstruction:

```python
class RegionFileWriter:
    def __init__(self, output_path: Path)
    def add_chunk(self, x: int, z: int, compressed_blob: bytes, compression_type: int)
    def finalize(self)  # Write location/timestamp tables
```

#### Step 4.2: Restore Command

```bash
python -m dragonbackup restore snapshot_id /path/to/output
```

Process:
1. Load snapshot manifest
2. Create output directory structure
3. For each region file in manifest:
   - Create RegionFileWriter
   - Fetch each chunk blob from store
   - Write chunk to region
   - Finalize region file
4. Restore non-region files
5. Verify integrity

#### Step 4.3: Selective Restore (Enhancement)

Allow restoring specific regions or chunks:
```bash
python -m dragonbackup restore snapshot_id /output --region 0,0 --region 1,0
```

---

### Phase 5: Canonical Semantic Representation (Advanced)

**Goal**: Maximize deduplication by normalizing chunk semantics.

This phase addresses cases where chunks are logically identical but differ in non-essential ways.

#### Step 5.1: Deep Normalization

Beyond basic sorting, implement semantic normalization:

- **Block palette normalization**: Sort palette entries, remap indices
- **Biome normalization**: Consistent ordering
- **Tile entity normalization**: Sort by position, normalize NBT

#### Step 5.2: Volatile Field Handling

Create configurable profiles:

| Profile | Removes | Use Case |
|---------|---------|----------|
| `strict` | Nothing | Bit-perfect backups |
| `standard` | InhabitedTime, LastUpdate | Normal backups |
| `aggressive` | + Light, Heightmaps | Maximum deduplication |

#### Step 5.3: Version Normalization (Experimental)

Attempt to normalize across Minecraft versions:
- Map block IDs to canonical names
- Handle format changes between versions

*Note: This is complex and may not be worth the effort for most use cases.*

---

### Phase 6: Chunk Diff Storage (Optional/Experimental)

**Goal**: Store deltas between similar chunks for even greater compression.

#### Step 6.1: Block-Level Diff

For chunks that are similar but not identical:
1. Decode block state arrays to flat coordinate → block mappings
2. Compare against a base chunk
3. Store only the differences

```json
{
  "base_chunk": "abc123...",
  "changes": [
    {"x": 5, "y": 64, "z": 10, "block": "minecraft:stone"}
  ]
}
```

#### Step 6.2: Evaluation

Benchmark to determine if diff storage is worthwhile:
- Compare storage savings vs. computational overhead
- Consider restoration speed impact

---

## Implementation Order & Dependencies

```
Phase 0 ──► Phase 1 ──► Phase 2 ──► Phase 4
                │            │
                └──► Phase 3 ┘
                         │
                         ▼
                    Phase 5 (optional)
                         │
                         ▼
                    Phase 6 (experimental)
```

**Recommended order**:
1. **Phase 0**: Validate approach (1-2 days)
2. **Phase 1**: Core parsing (3-5 days)
3. **Phase 2**: Basic snapshots (2-3 days)
4. **Phase 4**: Restoration (2-3 days) — *test the full loop early*
5. **Phase 3**: Entity/POI support (1-2 days)
6. **Phase 5**: Advanced canonicalization (optional, 2-4 days)
7. **Phase 6**: Diff compression (experimental, 3-5 days)

---

## Project Structure

```
minecraft-compression/
├── src/
│   └── dragonbackup/
│       ├── __init__.py
│       ├── cli.py              # Command-line interface
│       ├── region.py           # Region file parsing/writing
│       ├── nbt.py              # NBT parser/serializer
│       ├── canonical.py        # Canonical representation
│       ├── hashing.py          # Content hashing
│       ├── store.py            # Chunk store management
│       ├── snapshot.py         # Snapshot creation/management
│       └── restore.py          # World restoration
├── tests/
│   ├── test_region.py
│   ├── test_nbt.py
│   ├── test_roundtrip.py
│   └── test_snapshot.py
├── Sample Worlds/              # Test data (gitignored)
├── PROJECT_OUTLINE.md          # This document
├── ChatGPT_Plan.txt            # Original plan
├── requirements.txt
└── README.md
```

---

## Dependencies

- **Python 3.10+**
- **blake3**: Fast cryptographic hashing
- **lz4**: LZ4 compression support (for newer Minecraft versions)
- **nbtlib** (optional): Reference implementation for NBT (or build our own)

---

## Testing Strategy

1. **Unit tests**: Individual functions (NBT parsing, region reading)
2. **Round-trip tests**: Decompress → recompress → verify equality
3. **Integration tests**: Full backup → restore → Minecraft loads world
4. **Regression tests**: Sample worlds from multiple Minecraft versions

---

## Notes & Modifications from Original Plan

1. **Added Phase 0 emphasis**: The original plan mentions reversibility validation but doesn't stress its importance. This is *critical*—we must prove round-trip fidelity before building anything else.

2. **Reordered restoration**: Moved Phase 4 (Restore) earlier in priority. Testing the full backup→restore loop early catches integration issues.

3. **Clarified storage strategy**: Store original compressed blobs, not canonical forms. This preserves exact Minecraft compatibility.

4. **Added snapshot manifest detail**: The original plan's snapshot format was minimal. Enhanced with metadata for better management.

5. **Deferred version normalization**: Cross-version normalization (Phase 5.3) is complex and may not provide enough benefit. Marked as experimental.

6. **Added project structure**: Concrete file layout for implementation clarity.

---

## Success Criteria

- [ ] Round-trip any chunk without data loss
- [ ] Minecraft loads restored worlds without errors
- [ ] Achieve >50% storage reduction for worlds with multiple backups
- [ ] Support Minecraft 1.16+ (modern chunk format)
- [ ] Backup/restore completes in reasonable time (<1 min for typical world)
