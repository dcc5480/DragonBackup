# NBT-Aware Chunk Diffing System

This document describes the chunk diffing system (`core/.../diff/`: `DiffEngine` computes diffs, `Level2` canonicalizes block data, `DiffApply` replays them, `DiffCodec` stores them, `ChunkDiffs` ties them together), which provides compact, semantic diffs for Minecraft NBT data with cross-version compatibility. The examples below show NBT as Python-like literals.

## Overview

The diffing system computes minimal diffs between NBT structures by:
1. Understanding the semantic meaning of Minecraft data structures
2. Matching list items by identity (UUID, Slot, coordinates) rather than index
3. Using sparse array diffs for large arrays with few changes
4. Supporting both old (pre-1.18) and new (1.18+) chunk formats

## Key Concepts

### Level 2 Canonicalization

Block data in Minecraft uses palette-based compression where each chunk section has a local palette mapping indices to block types. This means two semantically identical chunks can have completely different byte representations.

Level 2 canonicalization decodes this palette-based storage to global block IDs, enabling semantic comparison across palette changes.

```python
# Before canonicalization: different palettes = different bytes
section1['Palette'] = [{'Name': 'stone'}, {'Name': 'air'}]
section1['BlockStates'] = [0, 1, 0, 0, ...]  # stone, air, stone, stone

section2['Palette'] = [{'Name': 'air'}, {'Name': 'stone'}]  # Different order!
section2['BlockStates'] = [1, 0, 1, 1, ...]  # same blocks, different indices

# After canonicalization: both become
section['_decoded_blocks'] = ['stone', 'air', 'stone', 'stone', ...]
```

### Diff Operations

| Operation | Description |
|-----------|-------------|
| `SET` | Set a value at a path |
| `DELETE` | Remove a key or list item |
| `INSERT` | Add item to a list (set fallback) |
| `REMOVE` | Remove item from a list (set fallback) |
| `REPLACE` | Replace entire value |
| `ARRAY_PATCH` | Sparse array diff with `[(index, value), ...]` |

## List Matching Strategies

### 1. Sections by Y Coordinate

Chunk sections are matched by their `Y` (or `y`) coordinate, not list index:

```
Level.Sections[Y=3].Palette  # Section at Y=3
```

### 2. Identity-Based Matching

List items with unique identifiers are matched by identity:

| Identity Type | Keys | Example Path |
|---------------|------|--------------|
| UUID (single) | `UUID`, `uuid` | `Entities[uuid=abc123]` |
| UUID (pair) | `UUIDLeast/Most`, `uuid_least/most` | `Entities[uuid_pair=123,456]` |
| Slot | `Slot`, `slot` | `Items[slot=5]` |
| Position | `x`, `y`, `z` | `TileEntities[xyz=10,64,-5]` |

### 3. Ordered Lists of Lists

PostProcessing and similar structures are ordered lists of lists where sublists are matched by index:

```python
# Diff by index, not set-based
PostProcessing[0][2] = 99  # Change element 2 in sublist 0
```

### 4. Set-Based Fallback

Lists without identity keys use canonicalization and set operations:
- Items are serialized to canonical JSON for comparison
- `INSERT` adds new items
- `REMOVE` deletes old items

## Cross-Version Compatibility

### Key Name Aliases

The system handles both old (CamelCase) and new (snake_case) key formats:

| Old Format | New Format |
|------------|------------|
| `UUID` | `uuid` |
| `UUIDLeast` | `uuid_least` |
| `UUIDMost` | `uuid_most` |
| `Slot` | `slot` |
| `Sections` | `sections` |
| `BlockStates` | `block_states` |
| `PostProcessing` | `post_processing` |
| `TileEntities` | `block_entities` |

### Block States Format

Handles both formats:

**Old (pre-1.18):**
```
Section.Palette = [...]
Section.BlockStates = LongArray(...)
```

**New (1.18+):**
```
Section.block_states.palette = [...]
Section.block_states.data = LongArray(...)
```

### Biome Palettes (1.18+)

Section-level biome storage:
```
Section.biomes.palette = ["minecraft:plains", ...]
Section.biomes.data = LongArray(...)
```

## Array Diffing

Arrays (`IntArray`, `LongArray`, `ByteArray`) use sparse diffs when efficient:

```python
# Sparse diff format (when ≤50% elements changed)
{
    'type': 'LongArray',
    'patches': [(index, new_value), ...]
}

# Full replacement (when >50% elements changed)
REPLACE with full array
```

### Density Threshold

- Default: 50%
- If more than 50% of elements differ, full replacement is used
- Configurable via `ARRAY_DIFF_DENSITY_THRESHOLD`

## Fixed-Size Lists

Position/rotation lists are diffed element-wise:

| Key | Size | Example |
|-----|------|---------|
| `Pos` | 3 | `[x, y, z]` |
| `Motion` | 3 | `[dx, dy, dz]` |
| `Rotation` | 2 | `[yaw, pitch]` |

## Special Handling Notes

### Y Coordinate vs xyz Position

The `Y` key in Sections is handled separately from `y` in xyz coordinates:
- `Sections[Y=3]` - Section matching (checks path contains "Sections")
- `TileEntities[xyz=10,64,-5]` - Position matching (requires all three x,y,z)

### No field is ignored

Diffs are exact: replaying one rebuilds the chunk's NBT field for field, and a diff that
does not is never stored (verify-on-write). A chunk saved again with only `LastUpdate` and
`InhabitedTime` changed is not diffed at all; it keeps its stored version and the two
values are stored on their own ([store format 5](java-engine.md#chunks-saved-again-without-changes)).

## Usage Example

```java
// Diff from the chunk version a chain ends at to a new chunk blob, verified by replaying it
ChunkDiffs.ChainState chain = ChunkDiffs.replay(baseBlob, earlierDiffs);
Diff diff = ChunkDiffs.computeChunkDiff(chain, baseBlob, newBlob, null, ":" + baseVersion, stats);
if (diff == null || diff.serialized.length >= threshold * newBlob.length) {
    // store the full chunk
}

// Later: rebuild the chunk from its base and diffs (oldest first)
byte[] restored = ChunkDiffs.rebuildBlob(baseBlob, diffs);
```

## Performance Considerations

1. **Array diffing**: O(n) comparison, very fast for large arrays
2. **Identity matching**: O(n) to build identity maps, O(1) lookups
3. **Set fallback**: O(n log n) for canonicalization and hashing
4. **Serialization**: a compact msgpack layout (paths as shared pieces, numeric operation codes), compressed with raw deflate and a built-in dictionary (see [java-engine.md](java-engine.md#store-format-4))

## Future Enhancements

- XOR-based array diffing for specific high-value cases (BlockStates)
- More sophisticated biome palette re-encoding
- Version detection from `DataVersion` field for automatic key mapping
