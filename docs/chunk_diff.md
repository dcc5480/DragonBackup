# Chunk diffs

How the engine diffs a changed chunk, or a changed NBT file such as `level.dat`, against
its previous version. For developers. The classes are in `core/.../diff/`: `DiffEngine`
computes diffs, `Level2` canonicalizes block and biome palettes, `DiffApply` replays diffs,
`DiffCodec` encodes them, and `ChunkDiffs` ties these together. How diffs are stored and
chained is in [java-engine.md](java-engine.md#chunk-diffs).

A diff is a list of operations, each a path into the NBT tree, a kind and a value. It is
exact: `ChunkDiffs` replays every diff as a restore will before keeping it, and keeps it
only if it rebuilds the new version byte for byte; otherwise the chunk is stored whole. No
field is ignored. A chunk saved again with only `LastUpdate` and `InhabitedTime` changed is
not diffed at all: it keeps its stored version and the two values are stored on their own
([java-engine.md](java-engine.md#chunks-saved-again-without-changes)).

## Paths

A path names a value from the root compound:

| Part | Meaning |
|---|---|
| `Level.Entities` | A key in a compound, joined by `.`. In a key, `.` and `\` are escaped as `\.` and `\\`, and the empty key (which 26.1 uses to wrap strings in mixed lists) is written `\0`. |
| `[3]` | An item of a list, by index. |
| `[Y=-3]` | A chunk section, by its `Y` (or `y`) value. |

For example `sections[Y=-3].block_states.palette[5]`.

## Operations

| Kind | Value | What it does |
|---|---|---|
| `set` | an NBT value | Sets the value at the path (a new key, a changed scalar, a new section). |
| `delete` | | Removes a key or a section. |
| `replace` | an NBT value | Replaces the value whole, with its type (a type that changed, a list or array of another length). |
| `insert` | an NBT value | Appends an item to a list. |
| `truncate` | a length | Shortens a list to that length. |
| `remove` | an NBT value | Removes the first equal item from a list. Replayed, but not written by this engine. |
| `array_patch` | changed indexes and values | Changes some elements of a byte, int or long array. |
| `block_changes` | new block hashes and the cells that take each | Changes some cells of a section's canonicalized blocks or biomes (below). |
| `order` | a permutation, or a list of section `Y`s | Puts a compound's keys, or a list's sections, in their new order where applying the other operations would not. |
| `align` | runs of old indexes | Reorders a list whose items have identities, before the items are diffed by index (below). |

A scalar whose tag type did not change is stored without its type (`UntypedInt`, a float as
a double), and applying the diff gives it the type of the value it replaces, so a diff does
not repeat what the base already says. A value whose type changed is a `replace`.

## Compounds

Keys only in the old compound are deleted, keys only in the new one set, and keys in both
diffed in turn. Applying a diff keeps the surviving keys in place and appends new ones; if
the new compound's key order differs from that, an `order` operation records it, so the
rebuilt NBT has the same key order, and therefore the same bytes.

## Lists

A list is diffed by the first of these that fits:

1. **Sections**, a list under `Sections` or `sections` whose items have `Y` or `y`: matched
   by `Y`. Sections that are gone are deleted, new ones set, the others diffed, and an
   `order` operation records the new order when it is not sorted as applying would leave
   it. Sections with the same `Y` twice are replaced whole.
2. **Fixed-size lists**, by name: `Pos` (3), `Motion` (3), `Rotation` (2), `Direction` (3),
   `Equipment` (5), `HandItems` (2), `ArmorItems` (4), `tag.in` (9). Elements are set one
   by one; a list of another length is replaced.
3. **Lists of lists by position**, `PostProcessing` (and `post_processing`): each sublist is
   diffed with the one at the same index; a list of another length is replaced.
4. **Lists of items with identities**: every item, in both lists, a compound with an
   identity of the same kind, each identity once: a `UUID` int array, `UUIDMost` and
   `UUIDLeast`, integer `x`, `y` and `z`, or `Slot`. If the items moved, an `align`
   operation records where each new item comes from (runs of old indexes, new items
   marked), then each item is diffed with its old self, and new items are set.
5. **Anything else, by position**: items at the same index are diffed (compounds) or set,
   extra new items inserted, and a shorter list truncated. Two empty lists differ only if
   their declared element type does.

## Arrays

Byte, int and long arrays of the same length get an `array_patch` when at most half of
their elements changed and the patch is smaller than the array would be (counting about 6
bytes per change, against a third of a byte per byte element or 2 bytes per int or long
element, roughly what each compresses to); otherwise, and for arrays of another length,
the array is replaced. Light arrays are the usual case.

## Block and biome palettes

From 1.13, each chunk section stores its blocks as a palette and packed indexes into it,
and the game may reorder the palette whenever it saves the section, which changes every
index without changing a block. So before diffing, `Level2` replaces each section's packed
indexes by `block_hashes`: 4096 longs, the 64-bit hash of each cell's block state. A block
edit then changes only its cells' hashes, whatever happened to the palette. The packed
array stays as an empty placeholder, so the key order is kept, and after a diff is applied
`Level2.reencode` packs it again from the palette (with the packing the chunk's
`DataVersion` uses: from 20w17a, indexes never span two longs). Biome palettes from 1.18
are handled the same way, as `biome_hashes`. Both forms of section are handled:
`Palette` and `BlockStates` before 1.18, `block_states.palette` and `block_states.data`
from 1.18.

Changed cells are a `block_changes` operation, grouped by their new hash, when at most half
of them changed; otherwise the hash array is replaced. The palette itself is diffed as a
list. Before 1.13, blocks are numeric arrays (`Blocks`, `Data`, `Add`) and are diffed as
arrays.

A hash cannot tell which of two equal palette entries a cell used. So a section whose
palette names the same block state twice, which Minecraft's upgrade of pre-1.18 chunks can
write, keeps its packed data in the diff
([java-engine.md](java-engine.md#duplicate-palette-entries)), and where different palette
entries of the two sections hash the same (practically never), the hash array is replaced
whole. Palettes in 26.1's new form are diffed in the earlier form
([java-engine.md](java-engine.md#block-palettes-261-rewrote)).

## Using the classes

```java
// Diff from the chunk version a chain ends at to a new chunk blob, checked by replaying it
ChunkDiffs.ChainState chain = ChunkDiffs.replay(baseBlob, earlierDiffs);
Diff diff = ChunkDiffs.computeChunkDiff(chain, baseBlob, newBlob, null, ":" + baseVersion, stats);
if (diff == null || diff.serialized.length >= threshold * newBlob.length) {
    // store the full chunk
}

// Later: rebuild the chunk from its base and diffs (oldest first)
byte[] restored = ChunkDiffs.rebuildBlob(baseBlob, diffs);
```

The diffs of every chunk pair, chunk and NBT file in `tests/fixtures/corpus` are checked by
`DiffTest` (`cd core && ./gradlew test`).
