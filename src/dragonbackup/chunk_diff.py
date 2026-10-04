"""
NBT-aware chunk diffing system.

This module provides Level 2 canonicalization and NBT-aware diffing for Minecraft chunks.
It can compute compact diffs between chunk versions and apply them for restoration.

Key concepts:
- Level 2 canonicalization: Decodes palette-based block storage to global block IDs
- NBT diff: Captures changes at the field level, not byte level
- Diff normalization: Optionally ignores volatile fields when computing diffs
"""

from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Dict, List, Optional, Set, Tuple, Union
import copy
import struct
import zlib

import numpy as np

from .nbt import (
    parse_nbt, serialize_nbt, NBTValue,
    IntArray, LongArray, ByteArray,
    EmptyList, RawString, SCALAR_TYPES, SCALAR_CLASSES, nbt_equals,
    decompress_nbt_container, compress_nbt_container,
)
import xxhash


def _xxhash64(data: bytes) -> int:
    """Compute xxhash64, returning signed int64 for NBT compatibility."""
    h = xxhash.xxh64(data).intdigest()
    # Convert to signed int64
    if h >= (1 << 63):
        h -= (1 << 64)
    return h


class DiffOperation(Enum):
    """Types of diff operations."""
    SET = "set"           # Set a value at a path
    DELETE = "delete"     # Delete a key from a compound
    INSERT = "insert"     # Insert into a list at index
    REMOVE = "remove"     # Remove from a list by value (legacy, avoid for positional)
    REPLACE = "replace"   # Replace entire value (for large changes)
    ARRAY_PATCH = "array_patch"  # Sparse array diff: [(index, value), ...]
    BLOCK_CHANGES = "block_changes"  # Compact block diff: {block_state_key: [indices...]}
    TRUNCATE = "truncate"  # Truncate list to specified length (for positional diffing)
    ORDER = "order"        # Reorder compound keys ({'keys': [...]}) or sections ({'ys': [...]})
    ALIGN = "align"        # Rebuild a list from old items matched by identity ({'runs': [...]})


# Keys this module adds to parsed NBT while working on it. Everything else, including
# mod keys that happen to start with "_", is real data and must be diffed.
_INTERNAL_KEYS = frozenset({
    '_block_hash_collision', '_biome_hash_collision',
    '_hash_to_block', '_hash_to_biome', '_biome_format',
})

# First data version (20w17a, 1.16) whose block-state storage never splits an entry
# across two longs. Earlier palettes pack entries continuously across long boundaries.
PADDED_PACKING_DATA_VERSION = 2529


def _uses_padded_packing(nbt_data: Dict[str, Any]) -> bool:
    """Whether section-level BlockStates in this chunk use padded packing (1.16-1.17).
    The 1.18+ block_states/biomes compounds are always padded."""
    data_version = nbt_data.get('DataVersion') if isinstance(nbt_data, dict) else None
    try:
        return data_version is not None and int(data_version) >= PADDED_PACKING_DATA_VERSION
    except (TypeError, ValueError):
        return False


def _untyped(value: Any) -> Any:
    """Strip the NBT tag type from a scalar whose type is unchanged. apply_nbt_diff
    restores the type from the value being replaced, which keeps diffs small."""
    cls = type(value)
    if cls in SCALAR_TYPES:
        return float(value) if issubclass(cls, float) else int(value)
    return value


def _coerce_like(existing: Any, value: Any) -> Any:
    """Give an untyped scalar from a diff the tag type of the value it replaces."""
    if type(value) in (int, float):
        cls = type(existing)
        if cls in SCALAR_TYPES:
            return cls(value)
    return value


@dataclass
class ChunkDiff:
    """Represents the diff between two chunk versions."""
    base_hash: str                    # Hash of the base chunk
    operations: List[Tuple[str, DiffOperation, Any]]  # (path, op, value)
    compressed_size: int = 0          # Size when serialized and compressed
    serialized: Optional[bytes] = None  # Cached serialized form
    file_meta: Optional[Dict[str, Any]] = None  # NBT files: root name and container of the result
    compact: bool = True              # stored in the compact layout (store format 4); see exact_palettes

    def is_efficient(self, full_chunk_size: int, threshold: float = 0.5) -> bool:
        """Check if using this diff is more efficient than storing full chunk."""
        return self.compressed_size < full_chunk_size * threshold


@dataclass
class YIndexedSection:
    """Marker for Y-indexed section access in diff paths."""
    y: int


@dataclass
class IdentityIndexedItem:
    """Marker for identity-based list item access in diff paths."""
    id_type: str  # 'uuid', 'uuid_pair', 'slot', 'xyz'
    id_value: Any  # The identity value (single value or tuple)


@dataclass 
class DecodedSection:
    """A chunk section with decoded block data."""
    y: int
    blocks: List[str]  # 4096 global block IDs (e.g., "minecraft:stone")
    block_properties: List[Optional[Dict[str, str]]]  # Properties for each block
    block_light: Optional[bytes] = None
    sky_light: Optional[bytes] = None
    
    
# Fixed-size position/rotation lists that should be diffed element-wise (case-insensitive)
# Maps lowercase key name (or path suffix like "tag.in") to expected length
FIXED_SIZE_LISTS: Dict[str, int] = {
    'pos': 3,        # Entity position [x, y, z]
    'motion': 3,     # Entity motion [dx, dy, dz]
    'rotation': 2,   # Entity rotation [yaw, pitch]
    'direction': 3,  # Entity direction vector [x, y, z]
    'equipment': 5,  # Entity equipment [held, boots, legs, chest, head] (1.7.10 format)
    'handitems': 2,  # Entity hand items [main, off] (1.9+ format)
    'armoritems': 4, # Entity armor [boots, legs, chest, head] (1.9+ format)
    'tag.in': 9,     # Crafting/machine input slots (modded)
}

# Density threshold for array diffing - if more than this fraction differs, replace whole array
ARRAY_DIFF_DENSITY_THRESHOLD = 0.5

# Note: Set-based diffing was removed due to issues with items that appear
# identical by identity (same id, Slot) but differ in other fields (recipeType).
# All list diffing now uses positional approach.


EMPTY_KEY_ESCAPE = '\\0'


def _escape_key(key: str) -> str:
    """Escape dots and backslashes in a key for use in diff paths.
    
    Keys in modded Minecraft NBT can contain dots (e.g., 'tile.denseores:block0').
    We escape dots as \\. and backslashes as \\\\ to avoid path separator conflicts.
    """
    if key == '':
        # The empty key (Minecraft 26.1 wraps strings in mixed lists as {'': value}) is
        # written \\0; a backslash in a key is always escaped, so \\0 is never ambiguous.
        return EMPTY_KEY_ESCAPE
    # Escape backslashes first, then dots
    return key.replace('\\', '\\\\').replace('.', '\\.')


def _unescape_key(key: str) -> str:
    """Unescape a key from a diff path.
    
    Reverses the escaping done by _escape_key.
    """
    result = []
    i = 0
    while i < len(key):
        if key[i] == '\\' and i + 1 < len(key):
            next_char = key[i + 1]
            if next_char == '.':
                result.append('.')
                i += 2
            elif next_char == '\\':
                result.append('\\')
                i += 2
            else:
                result.append(key[i])
                i += 1
        else:
            result.append(key[i])
            i += 1
    return ''.join(result)


def _build_path(parent: str, key: str) -> str:
    """Build a diff path by appending an escaped key to a parent path."""
    escaped = _escape_key(key)
    return f"{parent}.{escaped}" if parent else escaped

# Key name mappings for cross-version compatibility (old format -> new format)
# Both formats should be checked when looking up keys
KEY_ALIASES: Dict[str, str] = {
    # UUIDs
    'UUID': 'uuid',
    'UUIDLeast': 'uuid_least',
    'UUIDMost': 'uuid_most',
    # Common keys
    'Slot': 'slot',
    'Sections': 'sections',
    'BlockStates': 'block_states',
    'PostProcessing': 'post_processing',
    'TileEntities': 'block_entities',
    'Entities': 'entities',
    # Coordinates (these remain lowercase in both)
}

# Keys that can uniquely identify items in lists, in priority order
# Each entry is (key_variants, is_composite) where is_composite means multiple keys form the ID
LIST_IDENTITY_KEYS: List[Tuple[Tuple[str, ...], bool]] = [
    # UUID - single key (both formats)
    (('UUID', 'uuid'), False),
    # UUID as two longs (older format)
    (('UUIDLeast', 'UUIDMost', 'uuid_least', 'uuid_most'), True),
    # Slot for inventory items
    (('Slot', 'slot'), False),
    # Position coordinates for tile entities, etc.
    (('x', 'y', 'z'), True),
]

# Paths that contain ordered lists of lists (match sublists by index)
ORDERED_LIST_OF_LISTS_PATHS: Set[str] = {
    'postprocessing',
    'post_processing',
}



def _decode_palette_indices_array(data: Union[List[int], LongArray], bits_per_entry: int,
                                  entry_count: int, padded: bool = False) -> np.ndarray:
    """Vectorized palette index decode; returns a uint64 array of up to entry_count values.

    When padded is True, each 64-bit long stores floor(64 / bits_per_entry)
    values and the remaining high bits are unused (Minecraft 1.16+). Otherwise
    entries are packed continuously and may span two longs (1.13-1.15).
    """
    raw = data.data if hasattr(data, 'data') else data
    if raw is None or len(raw) == 0 or bits_per_entry <= 0 or entry_count <= 0:
        return np.zeros(0, dtype=np.uint64)

    arr = np.asarray(raw, dtype=np.int64).view(np.uint64)
    mask = np.uint64((1 << bits_per_entry) - 1)

    if padded:
        values_per_long = max(1, 64 // bits_per_entry)
        shifts = (np.arange(values_per_long, dtype=np.uint64) * np.uint64(bits_per_entry))
        values = ((arr[:, None] >> shifts[None, :]) & mask).reshape(-1)
        return values[:entry_count]

    count = min(entry_count, (len(arr) * 64) // bits_per_entry)
    bit_pos = np.arange(count, dtype=np.uint64) * np.uint64(bits_per_entry)
    long_idx = (bit_pos >> np.uint64(6)).astype(np.int64)
    offset = bit_pos & np.uint64(63)
    values = arr[long_idx] >> offset
    spans = (offset + np.uint64(bits_per_entry)) > np.uint64(64)
    if spans.any():
        next_idx = np.minimum(long_idx + 1, len(arr) - 1)
        high = arr[next_idx] << (np.uint64(64) - np.where(spans, offset, np.uint64(1)))
        high = np.where(spans & (long_idx + 1 < len(arr)), high, np.uint64(0))
        values = values | high
    return values & mask


def _decode_palette_indices(data: Union[List[int], LongArray], bits_per_entry: int,
                            entry_count: int, padded: bool = False) -> List[int]:
    """Decode palette indices from a LongArray (list form of _decode_palette_indices_array)."""
    return _decode_palette_indices_array(data, bits_per_entry, entry_count, padded).tolist()


def _pack_palette_indices(indices: List[int], bits_per_entry: int,
                          padded: bool = False) -> LongArray:
    """Pack palette indices into a LongArray.

    When padded is True, each 64-bit long stores floor(64 / bits_per_entry)
    values and the remaining high bits are left unused.
    """
    if indices is None or len(indices) == 0:
        return LongArray([0])

    values = np.asarray(indices, dtype=np.uint64) & np.uint64((1 << bits_per_entry) - 1)
    bits = np.uint64(bits_per_entry)

    if padded:
        values_per_long = max(1, 64 // bits_per_entry)
        n_longs = -(-len(values) // values_per_long)
        padded_values = np.zeros(n_longs * values_per_long, dtype=np.uint64)
        padded_values[:len(values)] = values
        shifts = np.arange(values_per_long, dtype=np.uint64) * bits
        longs = np.bitwise_or.reduce(padded_values.reshape(n_longs, values_per_long) << shifts[None, :], axis=1)
        return LongArray(longs.view(np.int64).tolist())

    total_bits = len(values) * bits_per_entry
    n_longs = -(-total_bits // 64)
    bit_pos = np.arange(len(values), dtype=np.uint64) * bits
    long_idx = (bit_pos >> np.uint64(6)).astype(np.int64)
    offset = bit_pos & np.uint64(63)
    longs = np.zeros(n_longs, dtype=np.uint64)
    np.bitwise_or.at(longs, long_idx, values << offset)
    spans = (offset + bits) > np.uint64(64)
    if spans.any():
        high = values[spans] >> (np.uint64(64) - offset[spans])
        np.bitwise_or.at(longs, long_idx[spans] + 1, high)
    return LongArray(longs.view(np.int64).tolist())


def decode_block_states(palette: List[Dict], block_states: LongArray,
                        padded: bool = False) -> List[Dict]:
    """
    Decode palette-indexed BlockStates to a list of block state entries.
    
    Args:
        palette: List of block state compounds with 'Name' and optional 'Properties'
        block_states: LongArray of bit-packed palette indices
        
    Returns:
        List of 4096 block state dicts, each with 'Name' and optional 'Properties'
    """
    if not palette or not block_states:
        return []
    
    palette_size = len(palette)
    bits_per_block = max(4, (palette_size - 1).bit_length())
    blocks = []
    for value in _decode_palette_indices(block_states, bits_per_block, 4096, padded=padded):
        if value < palette_size:
            blocks.append(dict(palette[value]))
        else:
            blocks.append({'Name': 'minecraft:air'})
    return blocks


def encode_block_states(blocks: List[Dict]) -> Tuple[List[Dict], LongArray]:
    """
    Encode block state entries back to palette + BlockStates.
    
    Args:
        blocks: List of 4096 block state dicts with 'Name' and optional 'Properties'
        
    Returns:
        Tuple of (palette, block_states_long_array)
        
    Note: Palette is sorted alphabetically by Name then Properties to ensure
    consistent ordering across re-encoding. This is critical for diff chains
    where intermediate states are reconstructed via _reencode_blocks.
    """
    if not blocks:
        # Return minimal air-only palette for empty input
        return [{'Name': 'minecraft:air'}], LongArray([0])
    
    # First pass: collect unique block states
    unique_entries = {}
    for entry in blocks:
        if not isinstance(entry, dict):
            entry = {'Name': 'minecraft:air'}
        block_name = entry.get('Name', 'minecraft:air')
        props = entry.get('Properties')
        
        # Create hashable key for deduplication
        key = (block_name, tuple(sorted(props.items())) if props else None)
        
        if key not in unique_entries:
            unique_entries[key] = entry
    
    # Sort palette entries alphabetically by Name, then by Properties
    def palette_sort_key(key_entry):
        key, entry = key_entry
        name = key[0]
        props = key[1] if key[1] else ()
        return (name, props)
    
    sorted_entries = sorted(unique_entries.items(), key=palette_sort_key)
    
    # Build palette and index mapping
    palette = []
    palette_map = {}
    for i, (key, entry) in enumerate(sorted_entries):
        palette.append(entry)
        palette_map[key] = i
    
    # Second pass: build indices
    indices = []
    for entry in blocks:
        if not isinstance(entry, dict):
            entry = {'Name': 'minecraft:air'}
        block_name = entry.get('Name', 'minecraft:air')
        props = entry.get('Properties')
        key = (block_name, tuple(sorted(props.items())) if props else None)
        indices.append(palette_map[key])
    
    palette_size = len(palette)
    bits_per_block = max(4, (palette_size - 1).bit_length())
    
    def to_signed(val):
        """Convert unsigned 64-bit to signed 64-bit."""
        if val >= (1 << 63):
            return val - (1 << 64)
        return val
    
    # Pack indices into longs, handling spanning across long boundaries
    # This mirrors the decode logic which reads indices that span longs
    longs = []
    current_long = 0
    bits_used = 0
    
    for index in indices:
        if bits_used + bits_per_block <= 64:
            # Index fits entirely in current long
            current_long |= (index << bits_used)
            bits_used += bits_per_block
        else:
            # Index spans across two longs
            bits_in_first = 64 - bits_used
            bits_in_second = bits_per_block - bits_in_first
            
            # Put lower bits in current long
            current_long |= (index & ((1 << bits_in_first) - 1)) << bits_used
            longs.append(to_signed(current_long))
            
            # Put upper bits in next long
            current_long = index >> bits_in_first
            bits_used = bits_in_second
        
        # Flush when long is full
        if bits_used == 64:
            longs.append(to_signed(current_long))
            current_long = 0
            bits_used = 0
    
    if bits_used > 0:
        longs.append(to_signed(current_long))
    
    return palette, LongArray(longs)


def _encode_block_states_with_palette(blocks: List[Dict], palette: List[Dict]) -> LongArray:
    """
    Encode block state entries back to BlockStates using an EXISTING palette.
    
    This preserves the original palette ordering by looking up each block
    in the provided palette rather than building a new one.
    
    Args:
        blocks: List of 4096 block state dicts with 'Name' and optional 'Properties'
        palette: Existing palette to use for encoding
        
    Returns:
        LongArray of bit-packed palette indices
    """
    if not blocks or not palette:
        return LongArray([0])
    
    # Build lookup map from palette entries to indices
    palette_map = {}
    for i, entry in enumerate(palette):
        block_name = entry.get('Name', 'minecraft:air')
        props = entry.get('Properties')
        key = (block_name, tuple(sorted(props.items())) if props else None)
        if key not in palette_map:
            palette_map[key] = i
    
    # Convert blocks to palette indices
    indices = []
    for entry in blocks:
        if not isinstance(entry, dict):
            entry = {'Name': 'minecraft:air'}
        block_name = entry.get('Name', 'minecraft:air')
        props = entry.get('Properties')
        key = (block_name, tuple(sorted(props.items())) if props else None)
        
        if key in palette_map:
            indices.append(palette_map[key])
        else:
            # Block not in palette - use air (index 0 typically)
            # This shouldn't happen if diffs are applied correctly
            indices.append(0)
    
    # Pack indices into LongArray
    palette_size = len(palette)
    bits_per_block = max(4, (palette_size - 1).bit_length())
    
    def to_signed(val):
        if val >= (1 << 63):
            return val - (1 << 64)
        return val
    
    longs = []
    current_long = 0
    bits_used = 0
    
    for index in indices:
        if bits_used + bits_per_block <= 64:
            current_long |= (index << bits_used)
            bits_used += bits_per_block
        else:
            bits_in_first = 64 - bits_used
            bits_in_second = bits_per_block - bits_in_first
            current_long |= (index & ((1 << bits_in_first) - 1)) << bits_used
            longs.append(to_signed(current_long))
            current_long = index >> bits_in_first
            bits_used = bits_in_second
        
        if bits_used == 64:
            longs.append(to_signed(current_long))
            current_long = 0
            bits_used = 0
    
    if bits_used > 0:
        longs.append(to_signed(current_long))
    
    return LongArray(longs)


def _encode_biome_data_with_palette(biomes: List[str], palette: List[str]) -> LongArray:
    """
    Encode biome entries back to packed data using an EXISTING palette.
    
    Args:
        biomes: List of 64 biome strings
        palette: Existing biome palette to use for encoding
        
    Returns:
        LongArray of bit-packed palette indices
    """
    if not biomes or not palette:
        return LongArray([0])
    
    # Build lookup map from palette entries to indices
    palette_map = {b: i for i, b in enumerate(palette)}
    
    # Convert biomes to palette indices
    indices = []
    for biome in biomes:
        if biome in palette_map:
            indices.append(palette_map[biome])
        else:
            # Biome not in palette - use first entry
            indices.append(0)
    
    # Pack indices into LongArray
    palette_size = len(palette)
    bits_per_entry = max(1, (palette_size - 1).bit_length())
    
    def to_signed(val):
        if val >= (1 << 63):
            return val - (1 << 64)
        return val
    
    longs = []
    current_long = 0
    bits_used = 0
    
    for index in indices:
        if bits_used + bits_per_entry <= 64:
            current_long |= (index << bits_used)
            bits_used += bits_per_entry
        else:
            bits_in_first = 64 - bits_used
            bits_in_second = bits_per_entry - bits_in_first
            current_long |= (index & ((1 << bits_in_first) - 1)) << bits_used
            longs.append(to_signed(current_long))
            current_long = index >> bits_in_first
            bits_used = bits_in_second
        
        if bits_used == 64:
            longs.append(to_signed(current_long))
            current_long = 0
            bits_used = 0
    
    if bits_used > 0:
        longs.append(to_signed(current_long))
    
    return LongArray(longs)


def _pack_block_indices(indices: List[int], palette_size: int,
                        padded: bool = False) -> LongArray:
    """Pack palette indices into a LongArray for BlockStates."""
    bits_per_block = max(4, (palette_size - 1).bit_length())
    return _pack_palette_indices(indices, bits_per_block, padded=padded)


def _pack_biome_indices(indices: List[int], palette_size: int,
                        padded: bool = False) -> LongArray:
    """Pack palette indices into a LongArray for biome data."""
    bits_per_entry = max(1, (palette_size - 1).bit_length())
    return _pack_palette_indices(indices, bits_per_entry, padded=padded)


def _hash_biome(biome: str) -> int:
    """Hash a biome string to a 64-bit integer using xxhash64."""
    return _xxhash64(biome.encode('utf-8'))


def _hash_block_state(entry: Union[Dict, str]) -> int:
    """
    Hash a block state entry to a 64-bit integer using xxhash64.

    Minecraft 26.1 writes block states as {id, properties} rather than {Name, Properties},
    and one without properties as just its name (a string); a list that mixes strings and
    compounds stores each string wrapped as {'': name}. All forms of the same block state
    hash alike.
    """
    if isinstance(entry, dict) and len(entry) == 1 and '' in entry:
        entry = entry['']
    if isinstance(entry, str):
        return _xxhash64(entry.encode('utf-8'))
    # Create canonical string representation
    name = entry.get('Name', entry.get('id', 'minecraft:air'))
    props = entry.get('Properties', entry.get('properties'))
    
    if props:
        # Sort properties for consistent ordering
        prop_str = ','.join(f"{k}={v}" for k, v in sorted(props.items()))
        canonical = f"{name}[{prop_str}]"
    else:
        canonical = name
    
    return _xxhash64(canonical.encode('utf-8'))


def decode_block_states_hashed(palette: List[Dict], block_states: LongArray,
                                check_collision: bool = False,
                                padded: bool = False) -> Tuple[LongArray, bool]:
    """
    Decode palette-indexed BlockStates to a LongArray of block state hashes.
    
    This is much faster than decode_block_states because:
    - We hash each palette entry once (not 4096 times)
    - We store 64-bit integers instead of creating 4096 dict objects
    - Diffing compares integers instead of dicts
    - Uses numpy for bulk unsigned conversion
    
    Args:
        palette: List of block state compounds with 'Name' and optional 'Properties'
        block_states: LongArray of bit-packed palette indices
        check_collision: If True, detect hash collisions within the palette
        
    Returns:
        Tuple of (LongArray of 4096 block state hashes, has_collision bool)
        has_collision is True if two different palette entries hash to the same value
    """
    if not palette or not block_states:
        return LongArray([]), False
    
    data = block_states.data if hasattr(block_states, 'data') else block_states
    if not data:
        return LongArray([]), False
    
    # Pre-compute hash for each palette entry (done once, not 4096 times)
    palette_hashes = [_hash_block_state(entry) for entry in palette]
    air_hash = _hash_block_state({'Name': 'minecraft:air'})
    
    # Check for collisions within palette: if unique hashes < palette size, collision exists
    has_collision = False
    if check_collision and len(set(palette_hashes)) < len(palette_hashes):
        has_collision = True
    
    palette_size = len(palette)
    bits_per_block = max(4, (palette_size - 1).bit_length())
    indices = _decode_palette_indices_array(block_states, bits_per_block, 4096, padded=padded).astype(np.int64)
    if len(indices) < 4096:
        indices = np.pad(indices, (0, 4096 - len(indices)), constant_values=0)
    indices = np.where(indices < palette_size, indices, 0)
    
    # Map indices to hashes using numpy advanced indexing
    palette_hashes_arr = np.array(palette_hashes, dtype=np.int64)
    hashes_arr = palette_hashes_arr[indices.astype(np.intp)]
    
    # Use numpy's native tolist() - much faster than list comprehension
    return LongArray(hashes_arr.tolist()), has_collision


def _is_fixed_size_list_key(key: str) -> bool:
    """Check if a key name refers to a fixed-size ordered list (Pos, Motion, Rotation).
    
    These lists are order-dependent and should NOT be sorted.
    """
    if not key:
        return False
    return key.lower() in FIXED_SIZE_LISTS


def _sort_list_items(items: List[Any]) -> List[Any]:
    """Sort a list of items for consistent hashing.
    
    Items are sorted by identity keys if available, otherwise by canonical representation.
    """
    def sort_key(item):
        if not isinstance(item, dict):
            # For primitives, sort by type then value
            return (0, type(item).__name__, str(item))
        # Try xyz coordinates
        x = item.get('x')
        y = item.get('y')
        z = item.get('z')
        if x is not None and y is not None and z is not None:
            return (1, x, y, z)
        # Try UUID
        uuid = item.get('UUID', item.get('uuid'))
        if uuid is not None:
            return (2, str(uuid))
        # Try UUIDLeast/UUIDMost
        least = item.get('UUIDLeast', item.get('uuid_least'))
        most = item.get('UUIDMost', item.get('uuid_most'))
        if least is not None and most is not None:
            return (3, most, least)
        # Try Slot
        slot = item.get('Slot', item.get('slot'))
        if slot is not None:
            return (4, slot)
        # Try Y coordinate (for Sections)
        y_coord = item.get('Y')
        if y_coord is not None:
            return (5, y_coord)
        # Fallback to canonical string representation
        return (6, str(sorted(item.items())))
    
    return sorted(items, key=sort_key)


def _canonicalize_nbt_for_hash(data: Any, key: str = '', sort_lists: bool = True) -> Any:
    """Recursively canonicalize NBT data for consistent hashing.
    
    - Sorts Sections by Y coordinate (required for consistent chunk hashing)
    - PostProcessing: parent is fixed-size, sublists may be sorted
    - Other lists: sorted only if sort_lists=True
    - Fixed-size lists (Pos, Motion, Rotation): never sorted
    - Normalizes -0.0 to 0.0 for consistent hashing
    
    Args:
        data: NBT data (dict, list, or primitive)
        key: The key name this data is associated with (for detecting fixed-size lists)
        sort_lists: Whether to sort general lists (False for positional diffing mode)
    
    Returns:
        Canonicalized data
    """
    if isinstance(data, dict):
        # Recursively canonicalize all values
        return {k: _canonicalize_nbt_for_hash(v, k, sort_lists) for k, v in data.items()}
    
    elif isinstance(data, list):
        if len(data) == 0:
            return data
        
        # Special case: PostProcessing - parent is fixed (order-dependent by Y coordinate),
        # but each sublist is order-independent and may be sorted
        if key.lower() == 'postprocessing' and sort_lists:
            # Don't sort the parent list, but sort each sublist
            return [_sort_list_items(sublist) if isinstance(sublist, list) else sublist 
                    for sublist in data]
        
        # Fixed-size ordered lists (Pos, Motion, Rotation) - always preserve order
        if _is_fixed_size_list_key(key):
            # Still need to recursively process items (though these are usually primitives)
            return [_canonicalize_nbt_for_hash(item, '', sort_lists) for item in data]
        
        # Sections sorting disabled - positional diffing preserves order
        # if key.lower() == 'sections' and len(data) > 0 and isinstance(data[0], dict):
        #     canonicalized_items = [_canonicalize_nbt_for_hash(item, '', sort_lists) for item in data]
        #     return sorted(canonicalized_items, key=lambda x: x.get('Y', 0) if isinstance(x, dict) else 0)
        
        # All other lists - sort only if sort_lists is True
        canonicalized_items = [_canonicalize_nbt_for_hash(item, '', sort_lists) for item in data]
        if sort_lists:
            return _sort_list_items(canonicalized_items)
        return canonicalized_items
    
    else:
        # Primitives - normalize negative zero to positive zero
        # IEEE 754: -0.0 == 0.0 in Python but serialize to different bytes
        if isinstance(data, float) and data == 0.0:
            return 0.0  # Ensures -0.0 becomes 0.0
        return data


def _shallow_copy_chunk_for_section_modification(nbt_data: Dict[str, Any]) -> Dict[str, Any]:
    """
    Create a shallow copy of chunk NBT, deep-copying only sections.
    
    This is O(num_sections) instead of O(full_nbt_size) like copy.deepcopy.
    Used by canonicalization functions that only modify section contents.
    
    Structure copied:
    - Root dict: shallow copy
    - Level dict: shallow copy  
    - Sections list: shallow copy
    - Each section: deep copy (since they get modified)
    - Everything else: shared by reference
    """
    result = dict(nbt_data)  # Shallow copy root
    
    # Handle both old format (Level compound) and new format (flat)
    if 'Level' in result:
        result['Level'] = dict(result['Level'])  # Shallow copy Level
        level = result['Level']
    else:
        level = result
    
    # Find and copy sections
    sections_key = 'Sections' if 'Sections' in level else 'sections'
    if sections_key in level:
        # Deep copy each section individually
        level[sections_key] = [copy.deepcopy(s) for s in level[sections_key]]
    
    return result


def _shallow_copy_chunk_structure(nbt_data: Dict[str, Any]) -> Dict[str, Any]:
    """Create a shallow chunk copy when no section contents will be modified."""
    result = dict(nbt_data)

    if 'Level' in result:
        result['Level'] = dict(result['Level'])
        level = result['Level']
    else:
        level = result

    sections_key = 'Sections' if 'Sections' in level else 'sections'
    if sections_key in level and isinstance(level[sections_key], list):
        level[sections_key] = list(level[sections_key])

    return result


def _chunk_uses_level2_storage(nbt_data: Dict[str, Any]) -> bool:
    """Return True when a chunk contains palette-backed block or biome data."""
    if not isinstance(nbt_data, dict):
        return False

    level = nbt_data.get('Level', nbt_data)
    if not isinstance(level, dict):
        return False

    sections = level.get('Sections', level.get('sections', []))
    if not isinstance(sections, list):
        return False

    for section in sections:
        if not isinstance(section, dict):
            continue

        palette = section.get('Palette', section.get('palette', []))
        block_states = section.get('BlockStates')
        if palette and block_states:
            return True

        block_states_compound = section.get('block_states')
        if isinstance(block_states_compound, dict):
            if block_states_compound.get('palette') and block_states_compound.get('data'):
                return True

        biomes = section.get('biomes')
        if isinstance(biomes, dict) and biomes.get('palette') and biomes.get('data'):
            return True

    return False


def _copy_chunk_for_read_only_level2_skip(
    nbt_data: Dict[str, Any],
    deepcopy: Union[bool, str] = False,
) -> Dict[str, Any]:
    """Copy chunk NBT for callers that requested preservation but will not mutate sections."""
    if deepcopy is True:
        return copy.deepcopy(nbt_data)
    if deepcopy == 'shallow':
        return _shallow_copy_chunk_structure(nbt_data)
    return nbt_data


def _copy_chunk_for_section_modification(
    nbt_data: Dict[str, Any],
    deepcopy: Union[bool, str] = False,
) -> Dict[str, Any]:
    """Copy chunk NBT according to the requested copy mode.

    Supported modes:
    - False: mutate in place
    - 'shallow': shallow copy the chunk and deep-copy only sections
    - True: full deepcopy of the chunk
    """
    if deepcopy is True:
        return copy.deepcopy(nbt_data)
    if deepcopy == 'shallow':
        return _shallow_copy_chunk_for_section_modification(nbt_data)
    return nbt_data


def canonicalize_chunk_level2_for_hash(nbt_data: Dict[str, Any], deepcopy: Union[bool, str] = False) -> Dict[str, Any]:
    """
    Apply Level 2 canonicalization using hashes for FAST change detection.
    
    This is optimized for hashing/comparison only - NOT for diffing.
    Each block position is replaced with a 64-bit hash of the block state.
    
    Note: By default, this modifies nbt_data in place for performance.
    All current callers use the pattern `nbt = func(nbt)` so the original is discarded.
    Copy modes:
    - False: modify in place
    - 'shallow': copy only the root/level/sections structure
    - True: full deepcopy
    
    Benefits:
    - Hash each palette entry once (not 4096 times)
    - Store 4096 integers instead of 4096 dict objects
    - Integer comparison is much faster than dict comparison
    
    Note: List sorting is disabled since we use positional diffing which
    preserves list order. Sorting was causing hash mismatches for chunks
    with TileEntities that sorted to different positions.
    """
    if not _chunk_uses_level2_storage(nbt_data):
        return _canonicalize_nbt_for_hash(nbt_data, sort_lists=False)

    result = _copy_chunk_for_section_modification(nbt_data, deepcopy)
    
    level = result.get('Level', result)
    sections = level.get('Sections', level.get('sections', []))
    padded_legacy = _uses_padded_packing(nbt_data)
    
    # Process sections to decode BlockStates with ORIGINAL Palette order
    # (Palette is an index lookup table - sorting it would break BlockStates indices)
    for section in sections:
        palette = section.get('Palette', section.get('palette', []))
        block_states = section.get('BlockStates')
        
        if not block_states and 'block_states' in section:
            bs_compound = section['block_states']
            if isinstance(bs_compound, dict):
                palette = bs_compound.get('palette', [])
                block_states = bs_compound.get('data')
        
        if palette and block_states:
            is_new_format = 'block_states' in section and isinstance(section.get('block_states'), dict)
            # Replace with hash-based representation (no collision check needed for hashing)
            hashed_blocks, _ = decode_block_states_hashed(palette, block_states, padded=is_new_format or padded_legacy)
            section['decoded_blocks'] = hashed_blocks
            # Remove originals (not needed for hashing)
            for key in ['block_states', 'BlockStates', 'Palette', 'palette']:
                section.pop(key, None)
        
        # Handle biomes similarly
        biomes = section.get('biomes')
        if isinstance(biomes, dict) and 'palette' in biomes and 'data' in biomes:
            biome_palette = biomes['palette']
            biome_data = biomes['data']
            if biome_palette and biome_data:
                # Hash biomes too (no collision check needed for hashing)
                biome_hashes, _ = _decode_biome_hashed(biome_palette, biome_data, padded=True)
                section['decoded_biomes'] = biome_hashes
                del section['biomes']
    
    # Apply canonicalization without list sorting (positional diffing preserves order)
    result = _canonicalize_nbt_for_hash(result, sort_lists=False)
    
    return result


def exact_palettes(diffs) -> bool:
    """Whether a diff chain replays with exact palettes: only when every diff in it is in the
    store format 4 layout. Older diffs were computed (and verified) without them, and must
    replay exactly as they were written."""
    return all(getattr(d, 'compact', True) for d in diffs)


def canonicalize_chunk_level2(nbt_data: Dict[str, Any], deepcopy: Union[bool, str] = False,
                              exact_palettes: bool = False) -> Dict[str, Any]:
    """
    Apply Level 2 canonicalization for block/biome comparison.

    exact_palettes: a palette that names the same block state or biome twice (Minecraft's
    upgrade of pre-1.18 chunks can write one) cannot be rebuilt from hashes, which do not say
    which of the two entries a cell used; with exact_palettes such a section keeps its packed
    data instead (store format 4 chains; see exact_palettes()).
    
    Note: By default, this modifies nbt_data in place for performance.
    All current callers use the pattern `nbt = func(nbt)` so the original is discarded.
    Copy modes:
    - False: modify in place
    - 'shallow': copy only the root/level/sections structure
    - True: full deepcopy
    
    This uses a HYBRID approach:
    - block_hashes: LongArray of 4096 hashes for efficient comparison
    - Palette kept intact: diffed positionally like any other list
    
    The key insight is that Palette changes are rare (only when new block types
    appear), while BlockStates changes are common. Using hashes for BlockStates
    comparison is efficient, and keeping Palette intact avoids ordering issues.
    
    For blocks:
    - Old format (pre-1.18): Palette + BlockStates at section level
    - New format (1.18+): block_states compound with palette + data
    
    For biomes (1.18+ only):
    - biomes compound with palette + data
    """
    if not _chunk_uses_level2_storage(nbt_data):
        return _copy_chunk_for_read_only_level2_skip(nbt_data, deepcopy)

    result = _copy_chunk_for_section_modification(nbt_data, deepcopy)
    
    level = result.get('Level', result)
    sections = level.get('Sections', level.get('sections', []))
    padded_legacy = _uses_padded_packing(nbt_data)
    
    for section in sections:
        # Try old format first: BlockStates/Palette at section level
        palette = section.get('Palette', section.get('palette', []))
        block_states_data = section.get('BlockStates')
        is_new_format = False
        
        # New format (1.18+): block_states is a compound with palette and data
        if not block_states_data and 'block_states' in section:
            bs_compound = section['block_states']
            if isinstance(bs_compound, dict):
                palette = bs_compound.get('palette', [])
                block_states_data = bs_compound.get('data')
                is_new_format = True
        
        if palette and block_states_data:
            # Convert BlockStates to hashes for efficient comparison
            # Enable collision detection - if collision found, diff will use REPLACE
            hashed_blocks, has_block_collision = decode_block_states_hashed(
                palette, block_states_data, check_collision=True, padded=is_new_format or padded_legacy)
            if not (has_block_collision and exact_palettes):
                section['block_hashes'] = hashed_blocks
                if has_block_collision:
                    section['_block_hash_collision'] = True

                # Keep Palette as-is (will be diffed positionally). Replace the packed array
                # with an empty placeholder instead of deleting it so the key keeps its
                # position; _reencode_blocks fills it back in.
                if is_new_format:
                    if 'data' in section['block_states']:
                        section['block_states']['data'] = LongArray([])
                else:
                    if 'BlockStates' in section:
                        section['BlockStates'] = LongArray([])
        
        # Handle biome palettes (1.18+ only)
        biomes = section.get('biomes')
        if isinstance(biomes, dict) and 'palette' in biomes and 'data' in biomes:
            biome_palette = biomes['palette']
            biome_data = biomes['data']
            if biome_palette and biome_data:
                # Convert biome data to hashes for efficient comparison
                # Enable collision detection
                biome_hashes, has_biome_collision = _decode_biome_hashed(
                    biome_palette, biome_data, check_collision=True, padded=True)
                if not (has_biome_collision and exact_palettes):
                    section['biome_hashes'] = biome_hashes
                    if has_biome_collision:
                        section['_biome_hash_collision'] = True

                    # Keep palette as-is; placeholder keeps the data key's position
                    section['biomes']['data'] = LongArray([])
    
    return result


def _decode_biome_palette(palette: List[str], data: LongArray,
                          padded: bool = False) -> List[str]:
    """
    Decode palette-indexed biome data.
    
    Biomes are stored as 4x4x4 sections (64 biomes per section).
    """
    if not palette or not data:
        return []
    
    palette_size = len(palette)
    bits_per_biome = max(1, (palette_size - 1).bit_length())
    biomes = []
    for value in _decode_palette_indices(data, bits_per_biome, 64, padded=padded):
        if value < palette_size:
            biomes.append(palette[value])
        else:
            biomes.append('minecraft:plains')  # Default biome
    return biomes


def _decode_biome_hashed(palette: List[str], data: LongArray,
                          check_collision: bool = False,
                          padded: bool = False) -> Tuple[LongArray, bool]:
    """
    Decode palette-indexed biome data to hashes for fast comparison.
    
    Similar to _decode_biome_palette but returns 64-bit hashes instead of strings.
    
    Args:
        palette: List of biome name strings
        data: LongArray of bit-packed palette indices
        check_collision: If True, detect hash collisions within the palette
        
    Returns:
        Tuple of (LongArray of 64 biome hashes, has_collision bool)
        has_collision is True if two different palette entries hash to the same value
    """
    if not palette or not data:
        return LongArray([]), False
    
    arr = data.data if hasattr(data, 'data') else data
    if not arr:
        return LongArray([]), False
    
    # Pre-compute hashes for palette using the module-level FNV-1a hash
    palette_hashes = [_hash_biome(b) for b in palette]
    default_hash = _hash_biome('minecraft:plains')
    
    # Check for collisions within palette
    has_collision = False
    if check_collision and len(set(palette_hashes)) < len(palette_hashes):
        has_collision = True
    
    palette_size = len(palette)
    bits_per_biome = max(1, (palette_size - 1).bit_length())
    
    hashes = []
    indices = _decode_palette_indices(data, bits_per_biome, 64, padded=padded)
    for value in indices:
        hashes.append(palette_hashes[value] if value < palette_size else default_hash)
    while len(hashes) < 64:
        hashes.append(default_hash)
    
    return LongArray(hashes), has_collision


def _get_key_ci(d: Dict, *keys: str) -> Optional[Any]:
    """Get a value from dict using case-insensitive key matching."""
    if not isinstance(d, dict):
        return None
    for key in keys:
        if key in d:
            return d[key]
        # Try lowercase
        lower_key = key.lower()
        if lower_key in d:
            return d[lower_key]
        # Try the alias (old format -> new format)
        if key in KEY_ALIASES and KEY_ALIASES[key] in d:
            return d[KEY_ALIASES[key]]
        # Try reverse alias lookup (new format -> old format)
        for old_key, new_key in KEY_ALIASES.items():
            if key.lower() == new_key.lower() and old_key in d:
                return d[old_key]
    return None


def _has_key_ci(d: Dict, *keys: str) -> bool:
    """Check if dict has any of the keys (case-insensitive)."""
    return _get_key_ci(d, *keys) is not None


def _get_item_identity(item: Dict) -> Optional[Tuple[str, Any]]:
    """
    Extract a unique identity from a list item for matching.
    Returns (identity_type, identity_value) or None if no identity found.
    """
    if not isinstance(item, dict):
        return None
    
    for key_variants, is_composite in LIST_IDENTITY_KEYS:
        if is_composite:
            # Need all keys present to form composite identity
            if key_variants == ('UUIDLeast', 'UUIDMost', 'uuid_least', 'uuid_most'):
                # UUID as two longs
                least = _get_key_ci(item, 'UUIDLeast', 'uuid_least')
                most = _get_key_ci(item, 'UUIDMost', 'uuid_most')
                if least is not None and most is not None:
                    return ('uuid_pair', (least, most))
            elif key_variants == ('x', 'y', 'z'):
                # Position coordinates
                x = _get_key_ci(item, 'x')
                y = _get_key_ci(item, 'y')
                z = _get_key_ci(item, 'z')
                if x is not None and y is not None and z is not None:
                    return ('xyz', (x, y, z))
        else:
            # Single key identity
            for key in key_variants:
                val = _get_key_ci(item, key)
                if val is not None:
                    return (key.lower(), val)
    
    return None


def _canonicalize_for_hash(item: Any) -> str:
    """
    Canonicalize an NBT value to a string for hashing/comparison.
    Handles dicts with different key orderings.
    """
    import json
    
    def _convert(obj):
        if isinstance(obj, dict):
            # Sort keys for consistent ordering
            return {k: _convert(v) for k, v in sorted(obj.items())}
        elif isinstance(obj, list):
            return [_convert(v) for v in obj]
        elif isinstance(obj, (IntArray, LongArray, ByteArray)):
            data = obj.data if hasattr(obj, 'data') else obj
            return {'_array_type': type(obj).__name__, '_data': list(data)}
        elif isinstance(obj, bytes):
            return {'_bytes': list(obj)}
        else:
            return obj
    
    return json.dumps(_convert(item), sort_keys=True, separators=(',', ':'))


def _is_ordered_list_of_lists(path: str) -> bool:
    """Check if path refers to an ordered list of lists like PostProcessing."""
    if not path:
        return False
    last_key = path.rsplit('.', 1)[-1].lower()
    if '[' in last_key:
        last_key = last_key.split('[', 1)[0]
    return last_key in ORDERED_LIST_OF_LISTS_PATHS


# Sentinel to indicate duplicate identities were found (fall back to REPLACE)
_DUPLICATE_IDENTITY = object()


def _diff_list_by_identity(
    old_list: List[Dict],
    new_list: List[Dict],
    path: str
) -> Optional[List[Tuple[str, DiffOperation, Any]]]:
    """
    Diff lists by matching items using identity keys (UUID, Slot, xyz).
    
    Returns:
        - operations list if identity matching works
        - _DUPLICATE_IDENTITY sentinel if duplicate identities found (caller should REPLACE)
        - None if items don't have identity keys
    """
    # Build identity maps, checking for duplicates
    old_by_id = {}
    new_by_id = {}
    has_duplicate = False
    
    for i, item in enumerate(old_list):
        identity = _get_item_identity(item)
        if identity is None:
            return None  # Can't use identity matching
        if identity in old_by_id:
            has_duplicate = True
        old_by_id[identity] = (i, item)
    
    for i, item in enumerate(new_list):
        identity = _get_item_identity(item)
        if identity is None:
            return None  # Can't use identity matching
        if identity in new_by_id:
            has_duplicate = True
        new_by_id[identity] = (i, item)
    
    if has_duplicate:
        return _DUPLICATE_IDENTITY  # Caller should fall back to REPLACE
    
    operations = []
    old_ids = set(old_by_id.keys())
    new_ids = set(new_by_id.keys())
    
    # Items removed
    for identity in old_ids - new_ids:
        id_type, id_val = identity
        if isinstance(id_val, tuple):
            id_str = ','.join(str(v) for v in id_val)
        else:
            id_str = str(id_val)
        operations.append((f"{path}[{id_type}={id_str}]", DiffOperation.DELETE, None))
    
    # Items added
    for identity in new_ids - old_ids:
        id_type, id_val = identity
        if isinstance(id_val, tuple):
            id_str = ','.join(str(v) for v in id_val)
        else:
            id_str = str(id_val)
        _, item = new_by_id[identity]
        operations.append((f"{path}[{id_type}={id_str}]", DiffOperation.SET, item))
    
    # Items in both - diff them
    for identity in old_ids & new_ids:
        id_type, id_val = identity
        if isinstance(id_val, tuple):
            id_str = ','.join(str(v) for v in id_val)
        else:
            id_str = str(id_val)
        _, old_item = old_by_id[identity]
        _, new_item = new_by_id[identity]
        item_path = f"{path}[{id_type}={id_str}]"
        child_ops = compute_nbt_diff(old_item, new_item, item_path)
        operations.extend(child_ops)
    
    return operations


def _diff_list_set_fallback(
    old_list: List,
    new_list: List,
    path: str
) -> Optional[List[Tuple[str, DiffOperation, Any]]]:
    """
    Fallback set diff for lists without identity keys.
    Canonicalizes items and computes add/remove operations.
    
    Returns None if duplicates are detected (caller should use positional diff).
    """
    # Check for duplicates by comparing list length to set size
    old_hashes = [_canonicalize_for_hash(item) for item in old_list]
    new_hashes = [_canonicalize_for_hash(item) for item in new_list]
    
    if len(old_hashes) != len(set(old_hashes)) or len(new_hashes) != len(set(new_hashes)):
        # Duplicates exist - set operations won't preserve them correctly
        return None
    
    old_canonical = {h: item for h, item in zip(old_hashes, old_list)}
    new_canonical = {h: item for h, item in zip(new_hashes, new_list)}
    
    old_set = set(old_hashes)
    new_set = set(new_hashes)
    
    operations = []
    
    # Items removed
    for h in old_set - new_set:
        operations.append((path, DiffOperation.REMOVE, old_canonical[h]))
    
    # Items added
    for h in new_set - old_set:
        operations.append((path, DiffOperation.INSERT, new_canonical[h]))
    
    return operations


def _diff_list_positional(
    old_list: List,
    new_list: List,
    path: str
) -> List[Tuple[str, DiffOperation, Any]]:
    """
    Diff lists by position (index). Handles duplicates and order correctly.
    """
    operations = []
    min_len = min(len(old_list), len(new_list))
    
    # Diff common elements
    for i in range(min_len):
        old_item = old_list[i]
        new_item = new_list[i]
        if old_item is not new_item and not nbt_equals(old_item, new_item):
            child_path = f"{path}[{i}]"
            if isinstance(old_item, dict) and isinstance(new_item, dict):
                child_ops = compute_nbt_diff(old_item, new_item, child_path)
                operations.extend(child_ops)
            elif type(old_item) is type(new_item):
                operations.append((child_path, DiffOperation.SET, _untyped(new_item)))
            else:
                operations.append((child_path, DiffOperation.REPLACE, new_item))
    
    # Handle length differences
    if len(new_list) > len(old_list):
        # Items added at end - INSERT appends to the list at path
        for i in range(len(old_list), len(new_list)):
            operations.append((path, DiffOperation.INSERT, new_list[i]))
    elif len(old_list) > len(new_list):
        # Items removed from end - truncate the list to new length
        # Using TRUNCATE instead of REMOVE-by-value to avoid removing wrong items
        # when SET operations create duplicate values
        operations.append((path, DiffOperation.TRUNCATE, len(new_list)))
    
    return operations


def _list_item_identity(item: Any):
    """A hashable identity for list items that have one, else None."""
    if not isinstance(item, dict):
        return None
    uuid = item.get('UUID')
    if isinstance(uuid, IntArray):
        return ('uuid', tuple(uuid.data))
    most, least = item.get('UUIDMost'), item.get('UUIDLeast')
    if isinstance(most, int) and isinstance(least, int):
        return ('uuid', int(most), int(least))
    x, y, z = item.get('x'), item.get('y'), item.get('z')
    if isinstance(x, int) and isinstance(y, int) and isinstance(z, int) and not isinstance(x, bool):
        return ('pos', int(x), int(y), int(z))
    slot = item.get('Slot')
    if isinstance(slot, int):
        return ('slot', int(slot))
    return None


def _align_list_by_identity(old_list: List, new_list: List):
    """Match new list items to old ones by identity.

    Returns (src, runs) where src[i] is the old index of new item i (-1 if new) and runs is
    its run-length encoding, or None when positional diffing should be used instead
    (items without identities, duplicate identities, or nothing moved).
    """
    if not old_list or not new_list or not isinstance(old_list[0], dict):
        return None
    old_ids = [_list_item_identity(item) for item in old_list]
    if None in old_ids or len(set(old_ids)) != len(old_ids):
        return None
    new_ids = [_list_item_identity(item) for item in new_list]
    if None in new_ids or len(set(new_ids)) != len(new_ids):
        return None
    kinds = {i[0] for i in old_ids} | {i[0] for i in new_ids}
    if len(kinds) != 1:
        return None
    position = {identity: index for index, identity in enumerate(old_ids)}
    src = [position.get(identity, -1) for identity in new_ids]
    if src == list(range(len(src))) and len(old_list) == len(new_list):
        return None  # same items in the same places: positional diff is already ideal
    runs: List[int] = []
    for index in src:
        if runs and ((index < 0 and runs[-2] < 0) or (index >= 0 and runs[-2] >= 0 and runs[-2] + runs[-1] == index)):
            runs[-1] += 1
        else:
            runs += [index, 1]
    return src, runs


def _apply_align(target: List, value: Dict[str, List[int]]) -> None:
    """Rebuild a list from its old items per an ALIGN op; new slots get placeholders that
    the following SET operations fill in."""
    runs = value['runs']
    rebuilt = []
    for start, length in zip(runs[::2], runs[1::2]):
        if start < 0:
            rebuilt.extend({} for _ in range(length))
        else:
            rebuilt.extend(target[start:start + length])
    target[:] = rebuilt


def _is_sections_list(path: str, items: List) -> bool:
    """Check if this list is a Sections array (contains dicts with 'Y' keys)."""
    if not items:
        return False
    if 'Sections' not in path and 'sections' not in path:
        return False
    return isinstance(items[0], dict) and ('Y' in items[0] or 'y' in items[0])


def _diff_sections(
    old_sections: List[Dict],
    new_sections: List[Dict],
    path: str,
    old_sections_original: Optional[List[Dict]] = None,
    new_sections_original: Optional[List[Dict]] = None
) -> List[Tuple[str, DiffOperation, Any]]:
    """
    Diff sections by matching on Y coordinate instead of list index.
    
    Args:
        old_sections: Canonicalized old sections (for diffing)
        new_sections: Canonicalized new sections (for diffing)
        path: Current path
        old_sections_original: Original old sections (before canonicalization)
        new_sections_original: Original new sections (before canonicalization)
    """
    operations = []
    
    # Build maps by Y coordinate
    def get_y(section):
        return section.get('Y', section.get('y'))
    
    old_by_y = {get_y(s): s for s in old_sections}
    new_by_y = {get_y(s): s for s in new_sections}
    
    # Build original section maps if provided
    old_by_y_orig = None
    new_by_y_orig = None
    if old_sections_original:
        old_by_y_orig = {get_y(s): s for s in old_sections_original}
    if new_sections_original:
        new_by_y_orig = {get_y(s): s for s in new_sections_original}
    
    old_order = [get_y(s) for s in old_sections]
    new_order = [get_y(s) for s in new_sections]
    if len(set(old_order)) != len(old_order) or len(set(new_order)) != len(new_order):
        # Duplicate or missing Y values cannot be addressed by Y; replace the list.
        return [(path, DiffOperation.REPLACE, new_sections_original or new_sections)]

    # Sections removed
    for y in old_order:
        if y not in new_by_y:
            operations.append((f"{path}[Y={y}]", DiffOperation.DELETE, None))

    # Sections added - use original data if available
    for y in new_order:
        if y not in old_by_y:
            # Use original section data (without block_hashes) for whole section operations
            section_data = new_by_y_orig[y] if new_by_y_orig else new_by_y[y]
            operations.append((f"{path}[Y={y}]", DiffOperation.SET, section_data))

    # Sections that exist in both - diff them using canonicalized versions
    for y in new_order:
        if y in old_by_y:
            section_path = f"{path}[Y={y}]"
            child_ops = compute_nbt_diff(old_by_y[y], new_by_y[y], section_path)
            operations.extend(child_ops)

    # apply_nbt_diff keeps surviving sections in place and inserts new ones in
    # Y-sorted position; record the real order if that prediction is wrong.
    predicted = [y for y in old_order if y in new_by_y]
    for y in new_order:
        if y not in old_by_y:
            insert_pos = len(predicted)
            for i, existing_y in enumerate(predicted):
                if existing_y is not None and existing_y > y:
                    insert_pos = i
                    break
            predicted.insert(insert_pos, y)
    if predicted != new_order:
        operations.append((path, DiffOperation.ORDER, {'ys': [int(y) for y in new_order]}))

    return operations


def _is_fixed_size_list(path: str, lst: list) -> Optional[int]:
    """
    Check if path refers to a fixed-size list like Pos, Motion, Rotation.
    Returns expected length if it is, None otherwise.
    Case-insensitive matching. Supports path suffixes like "tag.in".
    """
    if not path:
        return None
    
    # Remove any array index suffixes like [0] from the path for matching
    clean_path = path.lower()
    while '[' in clean_path:
        start = clean_path.find('[')
        end = clean_path.find(']', start)
        if end == -1:
            break
        clean_path = clean_path[:start] + clean_path[end+1:]
    
    # Check for path suffix matches (e.g., "tag.in" matches "...patterns.#5.tag.in")
    for pattern, length in FIXED_SIZE_LISTS.items():
        if clean_path == pattern or clean_path.endswith('.' + pattern):
            return length
    
    return None


def _values_equal(a: Any, b: Any) -> bool:
    """
    Exact value comparison: tag type, float bit pattern (-0.0, NaN), and for
    compounds key order must all match, since restores must be byte-identical.
    """
    return nbt_equals(a, b)


def _diff_array(
    old_array: Union[IntArray, LongArray, ByteArray],
    new_array: Union[IntArray, LongArray, ByteArray],
    threshold: float = ARRAY_DIFF_DENSITY_THRESHOLD
) -> Optional[List[Tuple[int, Any]]]:
    """
    Compute sparse diff for arrays with same length.
    
    Uses NumPy for fast vectorized comparison.
    
    Returns list of (index, new_value) tuples if sparse enough,
    or None if too dense (should use full replacement).
    """
    old_data = old_array.data if hasattr(old_array, 'data') else old_array
    new_data = new_array.data if hasattr(new_array, 'data') else new_array
    
    # Different lengths - can't do sparse diff
    if len(old_data) != len(new_data):
        return None
    
    if len(old_data) == 0:
        return []
    
    # Use NumPy for fast comparison
    # Detect dtype from array type and handle bytes vs list
    if isinstance(old_array, ByteArray):
        # ByteArray.data is raw bytes - use frombuffer
        old_arr = np.frombuffer(old_data, dtype=np.int8)
        new_arr = np.frombuffer(new_data, dtype=np.int8)
    elif isinstance(old_array, IntArray):
        old_arr = np.asarray(old_data, dtype=np.int32)
        new_arr = np.asarray(new_data, dtype=np.int32)
    else:  # LongArray
        old_arr = np.asarray(old_data, dtype=np.int64)
        new_arr = np.asarray(new_data, dtype=np.int64)
    
    # Fast vectorized comparison
    diff_mask = old_arr != new_arr
    changed_count = np.count_nonzero(diff_mask)
    
    # Check density first before building the list
    if changed_count / len(old_data) > threshold:
        return None  # Too dense, use full replacement
    
    if changed_count == 0:
        return []
    
    # Get changed indices and values
    changed_indices = np.where(diff_mask)[0]
    changed_values = new_arr[diff_mask]
    
    # Convert to Python list for faster iteration (avoids numpy scalar overhead)
    # tolist() converts numpy types to native Python ints, which msgpack encodes efficiently
    # msgpack uses variable-length encoding: 1 byte for 0-127, 2 for 128-255, 3 for 256-65535
    changes = np.stack((changed_indices, changed_values), axis=-1).tolist()
    
    # Convert to tuples for API consistency
    return [tuple(c) for c in changes]


def _diff_fixed_list(
    old_list: list,
    new_list: list,
    path: str
) -> List[Tuple[str, DiffOperation, Any]]:
    """
    Diff a fixed-size list (like Pos, Motion, Rotation) element-wise.
    """
    operations = []
    
    # If lengths differ, replace entirely
    if len(old_list) != len(new_list):
        return [(path, DiffOperation.REPLACE, new_list)]
    
    for i, (old_val, new_val) in enumerate(zip(old_list, new_list)):
        if not _values_equal(old_val, new_val):
            value = _untyped(new_val) if type(old_val) is type(new_val) else new_val
            operations.append((f"{path}[{i}]", DiffOperation.SET, value))
    
    return operations


def _compute_block_changes(
    old_hashes: LongArray,
    new_hashes: LongArray,
    path: str
) -> Optional[Tuple[str, DiffOperation, Any]]:
    """
    Compute compact block changes between two hash arrays.
    
    Uses NumPy for fast vectorized comparison of arrays.
    
    Returns BLOCK_CHANGES operation with format:
    {
        'changes': {hash_str: [indices...]}
    }
    
    Note: hash_to_block is NOT stored in the diff anymore.
    Palette is kept and diffed separately using set-based diffs.
    _hash_to_block is rebuilt from Palette during reconstruction.
    
    This is much more compact than ARRAY_PATCH because:
    - Each unique block hash is stored once
    - Only changed positions are recorded
    """
    old_data = old_hashes.data if hasattr(old_hashes, 'data') else old_hashes
    new_data = new_hashes.data if hasattr(new_hashes, 'data') else new_hashes
    
    if len(old_data) != len(new_data):
        return None  # Different sizes, fall back to REPLACE
    
    # Convert to NumPy arrays for fast vectorized comparison
    old_arr = np.asarray(old_data, dtype=np.int64)
    new_arr = np.asarray(new_data, dtype=np.int64)
    
    # Fast vectorized comparison - find all changed indices
    diff_mask = old_arr != new_arr
    changed_count = np.count_nonzero(diff_mask)
    
    if changed_count == 0:
        return None  # No changes
    
    # If too many changes, might be more efficient to just replace
    if changed_count > len(old_data) * 0.5:
        return None  # Fall back to REPLACE
    
    # Get indices where changes occurred
    changed_indices = np.where(diff_mask)[0]
    changed_new_values = new_arr[diff_mask]
    
    # Convert to Python list for faster iteration (avoids numpy scalar overhead)
    changes_list = np.stack((changed_indices, changed_new_values), axis=-1).tolist()
    
    # Group by new hash value
    changes_by_hash = {}  # hash -> [indices]
    for idx, new_h in changes_list:
        if new_h not in changes_by_hash:
            changes_by_hash[new_h] = []
        changes_by_hash[new_h].append(idx)
    
    # Build the compact diff
    # Convert hash keys to strings for JSON serialization
    changes = {}
    
    for h, indices in changes_by_hash.items():
        h_str = str(h)
        changes[h_str] = indices
    
    # Note: hash_to_block is NOT stored in the diff anymore.
    # Palette is kept and diffed separately using set-based diffs.
    # _hash_to_block is rebuilt from Palette during reconstruction.
    # This is more storage efficient than storing all mappings in every diff.
    
    return (path, DiffOperation.BLOCK_CHANGES, {
        'changes': changes
    })


def _has_cross_palette_collision(old_section: Dict, new_section: Dict, hash_key: str) -> bool:
    """
    Check if there are hash collisions between two palettes.
    
    A cross-palette collision occurs when the same hash value exists in both
    palettes but represents different blocks/biomes. This would cause incorrect
    diff application.
    
    Args:
        old_section: Section dict from old chunk (contains palette)
        new_section: Section dict from new chunk (contains palette)
        hash_key: 'block_hashes' or 'biome_hashes'
        
    Returns:
        True if a collision exists, False otherwise
    """
    if hash_key == 'block_hashes':
        # Get palettes for blocks
        old_palette = _get_block_palette(old_section)
        new_palette = _get_block_palette(new_section)
        if not old_palette or not new_palette:
            return False
        
        # Build hash->block mappings
        old_hash_to_block = {_hash_block_state(entry): entry for entry in old_palette}
        new_hash_to_block = {_hash_block_state(entry): entry for entry in new_palette}
        
        # Check for collisions: same hash, different block
        for h, old_block in old_hash_to_block.items():
            if h in new_hash_to_block:
                new_block = new_hash_to_block[h]
                # Compare blocks - if different, we have a collision
                if old_block != new_block:
                    return True
        return False
        
    elif hash_key == 'biome_hashes':
        # Get palettes for biomes
        old_biomes = old_section.get('biomes', {})
        new_biomes = new_section.get('biomes', {})
        old_palette = old_biomes.get('palette', []) if isinstance(old_biomes, dict) else []
        new_palette = new_biomes.get('palette', []) if isinstance(new_biomes, dict) else []
        
        if not old_palette or not new_palette:
            return False
        
        # Build hash->biome mappings
        old_hash_to_biome = {_hash_biome(b): b for b in old_palette}
        new_hash_to_biome = {_hash_biome(b): b for b in new_palette}
        
        # Check for collisions
        for h, old_biome in old_hash_to_biome.items():
            if h in new_hash_to_biome:
                if old_biome != new_hash_to_biome[h]:
                    return True
        return False
    
    return False


def _get_block_palette(section: Dict) -> List[Dict]:
    """Get the block palette from a section, handling both old and new formats."""
    # Try old format first
    palette = section.get('Palette', section.get('palette', []))
    if palette:
        return palette
    
    # Try new format (1.18+)
    block_states = section.get('block_states')
    if isinstance(block_states, dict):
        return block_states.get('palette', [])
    
    return []


def compute_nbt_diff(
    old_nbt: Dict[str, Any],
    new_nbt: Dict[str, Any],
    path: str = '',
    old_nbt_original: Optional[Dict[str, Any]] = None,
    new_nbt_original: Optional[Dict[str, Any]] = None
) -> List[Tuple[str, DiffOperation, Any]]:
    """
    Compute NBT-aware diff between two chunk NBT structures.
    
    Args:
        old_nbt: Canonicalized old chunk NBT data (for diffing)
        new_nbt: Canonicalized new chunk NBT data (for diffing)
        path: Current path in the NBT tree (for recursion)
        old_nbt_original: Original old NBT (before canonicalization)
        new_nbt_original: Original new NBT (before canonicalization)
        
    Returns:
        List of (path, operation, value) tuples
    """
    operations = []
    
    if type(old_nbt) != type(new_nbt):
        operations.append((path, DiffOperation.REPLACE, new_nbt))
        return operations
    
    if isinstance(old_nbt, dict):
        # Iterate in dict order (not set order) so apply reproduces key order.
        for key in old_nbt:
            if key not in new_nbt and key not in _INTERNAL_KEYS:
                operations.append((_build_path(path, key), DiffOperation.DELETE, None))

        for key in new_nbt:
            if key not in old_nbt and key not in _INTERNAL_KEYS:
                operations.append((_build_path(path, key), DiffOperation.SET, new_nbt[key]))

        # apply_nbt_diff keeps surviving keys in place and appends new ones; record the
        # real order if the new compound differs from that.
        predicted = [k for k in old_nbt if k in new_nbt and k not in _INTERNAL_KEYS]
        predicted += [k for k in new_nbt if k not in old_nbt and k not in _INTERNAL_KEYS]
        actual = [k for k in new_nbt if k not in _INTERNAL_KEYS]
        if predicted != actual:
            # Store a permutation of the predicted order (small ints), not key names.
            position = {k: i for i, k in enumerate(predicted)}
            operations.append((path, DiffOperation.ORDER, _encode_permutation([position[k] for k in actual])))

        for key in new_nbt:
            if key not in old_nbt or key in _INTERNAL_KEYS:
                continue
            
            child_path = _build_path(path, key)
            
            # Special handling for block_hashes and biome_hashes - use compact format
            if key in ('block_hashes', 'biome_hashes'):
                old_arr = old_nbt[key]
                new_arr = new_nbt[key]
                if isinstance(old_arr, LongArray) and isinstance(new_arr, LongArray):
                    # Check for hash collisions - if either side has a collision, use REPLACE
                    # to ensure correctness (collisions are extremely rare with 64-bit hashes)
                    collision_key = '_block_hash_collision' if key == 'block_hashes' else '_biome_hash_collision'
                    has_collision = old_nbt.get(collision_key) or new_nbt.get(collision_key)
                    
                    if has_collision:
                        # Hash collision detected - fall back to REPLACE for safety
                        if old_arr.data != new_arr.data:
                            operations.append((child_path, DiffOperation.REPLACE, new_arr))
                        continue
                    
                    # Also check for cross-palette collisions: hashes that exist in both
                    # but could represent different blocks
                    if _has_cross_palette_collision(old_nbt, new_nbt, key):
                        if old_arr.data != new_arr.data:
                            operations.append((child_path, DiffOperation.REPLACE, new_arr))
                        continue
                    
                    block_change = _compute_block_changes(old_arr, new_arr, child_path)
                    if block_change:
                        operations.append(block_change)
                    elif old_arr.data != new_arr.data:
                        # Fall back to REPLACE if compact format not efficient
                        operations.append((child_path, DiffOperation.REPLACE, new_arr))
                    continue
            
            # Pass through original NBT for nested diffs (but only at top level)
            child_old_orig = old_nbt_original.get(key) if isinstance(old_nbt_original, dict) and key in old_nbt_original else None
            child_new_orig = new_nbt_original.get(key) if isinstance(new_nbt_original, dict) and key in new_nbt_original else None
            child_ops = compute_nbt_diff(old_nbt[key], new_nbt[key], child_path, child_old_orig, child_new_orig)
            operations.extend(child_ops)
    
    elif isinstance(old_nbt, list):
        # Sections identity-based diffing disabled - use positional like all other lists
        # This preserves order and eliminates need for sorting during canonicalization
        if _is_sections_list(path, old_nbt) or _is_sections_list(path, new_nbt):
            # Extract original sections if available
            old_sections_orig = None
            new_sections_orig = None
            if old_nbt_original and isinstance(old_nbt_original, dict):
                level_orig = old_nbt_original.get('Level', old_nbt_original)
                old_sections_orig = level_orig.get('Sections', level_orig.get('sections'))
            if new_nbt_original and isinstance(new_nbt_original, dict):
                level_orig = new_nbt_original.get('Level', new_nbt_original)
                new_sections_orig = level_orig.get('Sections', level_orig.get('sections'))
            
            return _diff_sections(old_nbt, new_nbt, path, old_sections_orig, new_sections_orig)
        
        # Check for fixed-size lists (Pos, Motion, Rotation) - case insensitive
        fixed_len = _is_fixed_size_list(path, old_nbt)
        if fixed_len is not None:
            return _diff_fixed_list(old_nbt, new_nbt, path)
        
        # Check for ordered list of lists (PostProcessing) - match sublists by index
        if _is_ordered_list_of_lists(path):
            # Same-length: diff sublists by index
            if len(old_nbt) == len(new_nbt):
                for i, (old_sub, new_sub) in enumerate(zip(old_nbt, new_nbt)):
                    child_path = f"{path}[{i}]"
                    child_ops = compute_nbt_diff(old_sub, new_sub, child_path)
                    operations.extend(child_ops)
                return operations
            else:
                # Different lengths - replace entire structure
                operations.append((path, DiffOperation.REPLACE, new_nbt))
                return operations
        
        # Identity-based list matching disabled for testing
        # TODO: Re-enable after confirming it's not causing issues
        # if old_nbt and new_nbt and isinstance(old_nbt[0], dict) and isinstance(new_nbt[0], dict):
        #     identity_ops = _diff_list_by_identity(old_nbt, new_nbt, path)
        #     if identity_ops is _DUPLICATE_IDENTITY:
        #         # Duplicate identities found - fall back to positional diffing
        #         pos_ops = _diff_list_positional(old_nbt, new_nbt, path)
        #         operations.extend(pos_ops)
        #         return operations
        #     elif identity_ops is not None:
        #         return identity_ops
        
        # Identity alignment: when every item carries a unique identity (UUID, block
        # position, inventory slot), match items by identity so an insertion or removal
        # does not turn into field-by-field diffs of unrelated neighbours.
        alignment = _align_list_by_identity(old_nbt, new_nbt)
        if alignment is not None:
            src, runs = alignment
            operations.append((path, DiffOperation.ALIGN, {'runs': runs}))
            for i, old_index in enumerate(src):
                child_path = f"{path}[{i}]"
                if old_index < 0:
                    operations.append((child_path, DiffOperation.SET, new_nbt[i]))
                else:
                    operations.extend(compute_nbt_diff(old_nbt[old_index], new_nbt[i], child_path))
            return operations

        # Positional list diffing:
        # All lists use positional diffing to preserve order and handle duplicates correctly
        if old_nbt and new_nbt:
            if len(old_nbt) == len(new_nbt):
                # Same size - use positional diffing (order-preserving)
                pos_ops = _diff_list_positional(old_nbt, new_nbt, path)
                operations.extend(pos_ops)
            else:
                # Different sizes - use positional diffing
                pos_ops = _diff_list_positional(old_nbt, new_nbt, path)
                operations.extend(pos_ops)
        elif not old_nbt and not new_nbt:
            if getattr(old_nbt, 'elem_type', 0) != getattr(new_nbt, 'elem_type', 0):
                operations.append((path, DiffOperation.REPLACE, new_nbt))
        else:
            # One is empty - replace
            operations.append((path, DiffOperation.REPLACE, new_nbt))
    
    elif isinstance(old_nbt, (IntArray, LongArray, ByteArray)):
        old_data = old_nbt.data if hasattr(old_nbt, 'data') else old_nbt
        new_data = new_nbt.data if hasattr(new_nbt, 'data') else new_nbt
        if old_data != new_data:
            # Try sparse array diff first
            sparse_diff = _diff_array(old_nbt, new_nbt)
            if sparse_diff is not None:
                # Check if patch is actually more efficient than replacement
                # msgpack binary format is much more efficient than JSON
                array_type = type(old_nbt).__name__
                patch_value = {'type': array_type, 'patches': sparse_diff}
                
                # Estimate serialized sizes for msgpack (rough approximation)
                # msgpack stores integers efficiently in binary format:
                # - Small integers (0-127): 1 byte
                # - Larger integers: 2-5 bytes depending on size
                # - Array indices are typically small, values vary
                # Conservative estimate: ~3-4 bytes per patch entry on average
                patch_size_estimate = len(sparse_diff) * 6
                
                # Replacement: full array stored as binary, highly compressible
                # ByteArray: stored as raw bytes (very efficient)
                # IntArray/LongArray: stored as msgpack array (efficient but larger)
                if isinstance(old_nbt, ByteArray):
                    replace_size_estimate = len(new_data) // 3  # Bytes compress well
                else:
                    replace_size_estimate = len(new_data) * 2  # Int/Long arrays less compressible
                
                if patch_size_estimate < replace_size_estimate:
                    operations.append((path, DiffOperation.ARRAY_PATCH, patch_value))
                else:
                    # Patch overhead too high - use replacement
                    operations.append((path, DiffOperation.REPLACE, new_nbt))
            else:
                # Too dense - full replacement
                operations.append((path, DiffOperation.REPLACE, new_nbt))
    
    elif not _values_equal(old_nbt, new_nbt):
        # Types already match here (mismatches were REPLACEd above).
        operations.append((path, DiffOperation.SET, _untyped(new_nbt)))
    
    return operations


def apply_nbt_diff(
    base_nbt: Dict[str, Any],
    operations: List[Tuple[str, DiffOperation, Any]],
    deepcopy: bool = False
) -> Dict[str, Any]:
    """
    Apply diff operations to a base NBT structure.
    
    Note: By default, this modifies base_nbt in place for performance.
    All current callers pass freshly-parsed or already-copied data.
    Set deepcopy=True if you need to preserve the original.
    
    Args:
        base_nbt: Original chunk NBT data (modified in place unless deepcopy=True)
        operations: List of (path, operation, value) tuples
        deepcopy: If True, create a deep copy before applying operations
        
    Returns:
        NBT data with operations applied (same object as base_nbt unless deepcopy=True)
    """
    if not operations:
        return base_nbt
    
    result = copy.deepcopy(base_nbt) if deepcopy else base_nbt
    
    for path, op, value in operations:
        if not path:
            if op == DiffOperation.ORDER:
                _apply_order(result, value)
            continue
        _apply_operation(result, path, op, value)
    
    return result


def _encode_permutation(perm: List[int]) -> Dict[str, List[int]]:
    """Encode a permutation compactly: as runs of consecutive indices
    ([start, length, start, length, ...]) when that is shorter, else as a plain list.
    A key inserted mid-compound is then just three runs."""
    runs: List[int] = []
    for index in perm:
        if runs and runs[-2] + runs[-1] == index:
            runs[-1] += 1
        else:
            runs += [index, 1]
    return {'runs': runs} if len(runs) < len(perm) else {'perm': perm}


def _decode_permutation(value: Dict[str, List[int]]) -> List[int]:
    if 'perm' in value:
        return value['perm']
    runs = value['runs']
    return [start + offset for start, length in zip(runs[::2], runs[1::2]) for offset in range(length)]


def _apply_order(target: Any, value: Dict[str, Any]) -> None:
    """Reorder a compound's keys or a sections list in place.

    {'perm': [...]} lists, for each final position, the index of the key in the
    compound's current order (excluding internal keys). When the ORDER op runs, the
    compound's own DELETE/SET ops have already been applied, so its current order is
    exactly the order compute_nbt_diff predicted.
    """
    if isinstance(target, dict) and ('perm' in value or 'runs' in value):
        current = [k for k in target if k not in _INTERNAL_KEYS]
        perm = _decode_permutation(value)
        if len(perm) != len(current):
            return  # inconsistent with the base; verify-on-write rejects such diffs
        value = {'keys': [current[i] for i in perm]}
    if isinstance(target, dict) and 'keys' in value:
        order = value['keys']
        listed = set(order)
        items = [(k, target[k]) for k in order if k in target]
        items += [(k, v) for k, v in target.items() if k not in listed]
        target.clear()
        target.update(items)
    elif isinstance(target, list) and 'ys' in value:
        by_y = {}
        for section in target:
            by_y.setdefault(section.get('Y', section.get('y')), section)
        ordered = [by_y.pop(y) for y in value['ys'] if y in by_y]
        ordered += [s for s in target if any(s is v for v in by_y.values())]
        target[:] = ordered


def _find_section_by_y(sections_list: List[Dict], y: int) -> Tuple[int, Optional[Dict]]:
    """Find a section in a list by Y coordinate, return (index, section)."""
    for i, section in enumerate(sections_list):
        section_y = section.get('Y', section.get('y'))
        if section_y == y:
            return i, section
    return -1, None


def _find_item_by_identity(items_list: List[Dict], id_item: 'IdentityIndexedItem') -> Tuple[int, Optional[Dict]]:
    """Find an item in a list by identity (uuid, slot, xyz), return (index, item)."""
    for i, item in enumerate(items_list):
        if not isinstance(item, dict):
            continue
        
        if id_item.id_type == 'uuid':
            # Single UUID
            item_uuid = _get_key_ci(item, 'UUID', 'uuid')
            if item_uuid is not None and str(item_uuid) == str(id_item.id_value):
                return i, item
        elif id_item.id_type == 'uuid_pair':
            # UUID as two longs
            least = _get_key_ci(item, 'UUIDLeast', 'uuid_least')
            most = _get_key_ci(item, 'UUIDMost', 'uuid_most')
            if least is not None and most is not None:
                if (least, most) == id_item.id_value:
                    return i, item
        elif id_item.id_type == 'slot':
            # Slot number
            item_slot = _get_key_ci(item, 'Slot', 'slot')
            if item_slot is not None and str(item_slot) == str(id_item.id_value):
                return i, item
        elif id_item.id_type == 'xyz':
            # Position coordinates
            x = _get_key_ci(item, 'x')
            y = _get_key_ci(item, 'y')
            z = _get_key_ci(item, 'z')
            if x is not None and y is not None and z is not None:
                if (x, y, z) == id_item.id_value:
                    return i, item
    
    return -1, None


def _apply_operation(nbt: Dict[str, Any], path: str, op: DiffOperation, value: Any):
    """Apply a single diff operation at the given path."""
    if not path:
        return
    
    parts = _parse_path(path)
    
    current = nbt
    for part in parts[:-1]:
        if isinstance(part, YIndexedSection):
            # Find section by Y coordinate
            idx, section = _find_section_by_y(current, part.y)
            if section is None:
                # Section doesn't exist, create placeholder if needed
                section = {'Y': part.y}
                # Insert in Y-sorted order instead of appending
                insert_pos = len(current)
                for i, s in enumerate(current):
                    s_y = s.get('Y', s.get('y'))
                    if s_y is not None and s_y > part.y:
                        insert_pos = i
                        break
                current.insert(insert_pos, section)
                # current.append(section)  # Old approach - commented out
            current = section
        elif isinstance(part, IdentityIndexedItem):
            if part.id_type == 'coords':
                # Coordinate-style dict key like "133,-17"
                current = current[part.id_value]
            else:
                # Find item by identity in list
                idx, item = _find_item_by_identity(current, part)
                if item is None:
                    # Item doesn't exist - this shouldn't happen during apply
                    return
                current = item
        elif isinstance(part, int):
            current = current[part]
        else:
            current = current[part]
    
    final_key = parts[-1]
    
    if op == DiffOperation.SET or op == DiffOperation.REPLACE:
        if isinstance(final_key, YIndexedSection):
            # Adding/replacing a section by Y
            idx, existing = _find_section_by_y(current, final_key.y)
            if existing is not None:
                current[idx] = value
            else:
                # Insert in Y-sorted order instead of appending
                insert_pos = len(current)
                for i, s in enumerate(current):
                    s_y = s.get('Y', s.get('y'))
                    if s_y is not None and s_y > final_key.y:
                        insert_pos = i
                        break
                current.insert(insert_pos, value)
                # current.append(value)  # Old approach - commented out
        elif isinstance(final_key, IdentityIndexedItem):
            if final_key.id_type == 'coords':
                # Coordinate-style dict key like "133,-17"
                current[final_key.id_value] = value
            else:
                # Adding/replacing an item by identity in list
                idx, existing = _find_item_by_identity(current, final_key)
                if existing is not None:
                    current[idx] = value
                else:
                    current.append(value)
        elif isinstance(final_key, int):
            if op == DiffOperation.SET and final_key < len(current):
                value = _coerce_like(current[final_key], value)
            current[final_key] = value
        else:
            if op == DiffOperation.SET and final_key in current:
                value = _coerce_like(current[final_key], value)
            current[final_key] = value
    elif op == DiffOperation.ALIGN:
        target = current[final_key.id_value] if isinstance(final_key, IdentityIndexedItem) and final_key.id_type == 'coords' else (
            _find_section_by_y(current, final_key.y)[1] if isinstance(final_key, YIndexedSection) else current[final_key])
        if isinstance(target, list):
            _apply_align(target, value)
    elif op == DiffOperation.ORDER:
        if isinstance(final_key, YIndexedSection):
            _, target = _find_section_by_y(current, final_key.y)
        elif isinstance(final_key, IdentityIndexedItem):
            if final_key.id_type == 'coords':
                target = current[final_key.id_value]
            else:
                _, target = _find_item_by_identity(current, final_key)
        else:
            target = current[final_key]
        if target is not None:
            _apply_order(target, value)
    elif op == DiffOperation.DELETE:
        if isinstance(final_key, YIndexedSection):
            # Remove section by Y
            idx, _ = _find_section_by_y(current, final_key.y)
            if idx >= 0:
                del current[idx]
        elif isinstance(final_key, IdentityIndexedItem):
            if final_key.id_type == 'coords':
                # Coordinate-style dict key like "133,-17"
                del current[final_key.id_value]
            else:
                # Remove item by identity from list
                idx, _ = _find_item_by_identity(current, final_key)
                if idx >= 0:
                    del current[idx]
        elif isinstance(final_key, int):
            del current[final_key]
        else:
            del current[final_key]
    elif op == DiffOperation.INSERT:
        # Insert item into list (for set-based fallback)
        # Navigate to the target list using final_key, then append
        if isinstance(final_key, int):
            target = current[final_key]
        elif isinstance(final_key, str):
            target = current[final_key]
        else:
            target = current
        if isinstance(target, list):
            target.append(value)
    elif op == DiffOperation.REMOVE:
        # Remove item from list (for set-based fallback)
        # Navigate to the target list using final_key, then remove
        if isinstance(final_key, int):
            target = current[final_key]
        elif isinstance(final_key, str):
            target = current[final_key]
        else:
            target = current
        if isinstance(target, list):
            # Find and remove by canonical comparison
            canonical = _canonicalize_for_hash(value)
            for i, item in enumerate(target):
                if _canonicalize_for_hash(item) == canonical:
                    del target[i]
                    break
    elif op == DiffOperation.TRUNCATE:
        # Truncate list to specified length (for positional diffing)
        # value is the new length
        if isinstance(final_key, int):
            target = current[final_key]
        elif isinstance(final_key, str):
            target = current[final_key]
        else:
            target = current
        if isinstance(target, list) and len(target) > value:
            del target[value:]
    elif op == DiffOperation.ARRAY_PATCH:
        # Apply sparse array patches
        array_type = value.get('type', 'IntArray')
        patches = value.get('patches', [])
        
        # Get the existing array
        if isinstance(final_key, int):
            old_array = current[final_key]
        else:
            old_array = current[final_key]
        
        # Get the underlying data
        if hasattr(old_array, 'data'):
            data = list(old_array.data)
        else:
            data = list(old_array)
        
        # Apply patches
        for idx, new_val in patches:
            if idx < len(data):
                data[idx] = new_val
        
        # Reconstruct the array with correct type
        if array_type == 'IntArray':
            current[final_key] = IntArray(data)
        elif array_type == 'LongArray':
            current[final_key] = LongArray(data)
        elif array_type == 'ByteArray':
            # Handle signed int8 values from numpy serialization
            data = [v & 0xFF for v in data]
            current[final_key] = ByteArray(bytes(data))
        else:
            current[final_key] = data
    elif op == DiffOperation.BLOCK_CHANGES:
        # Apply compact block changes
        # Note: hash_to_block is no longer stored in diffs - Palette is diffed separately
        # and _hash_to_block is rebuilt from Palette during reconstruction
        changes = value.get('changes', {})
        
        # Get the existing hash array
        if isinstance(final_key, int):
            old_array = current[final_key]
        else:
            old_array = current[final_key]
        
        # Get the underlying data
        if hasattr(old_array, 'data'):
            data = list(old_array.data)
        else:
            data = list(old_array)
        
        # Apply changes: for each hash, set the value at all listed indices
        for hash_str, indices in changes.items():
            new_hash = int(hash_str)
            for idx in indices:
                if idx < len(data):
                    data[idx] = new_hash
        
        # Update the array
        current[final_key] = LongArray(data)


def _parse_path(path: str) -> List[Union[str, int, 'YIndexedSection', 'IdentityIndexedItem']]:
    """Parse a path string like 'Level.Sections[Y=3].Palette' into parts.
    
    Supports various index formats:
    - [0] - integer index
    - [Y=3] - Y-indexed section
    - [uuid=abc123] - UUID identity
    - [uuid_pair=123,456] - UUID as two longs
    - [slot=5] - Slot identity
    - [xyz=1,2,3] - Position identity
    
    Handles escaped dots (\\.) and backslashes (\\\\) in key names.
    """
    parts = []
    current = ''
    empty_key = False  # \\0: the current part is the empty key
    i = 0
    
    while i < len(path):
        c = path[i]
        if c == '\\' and i + 1 < len(path):
            # Escape sequence - handle \. and \\
            next_char = path[i + 1]
            if next_char == '0' and not current:
                empty_key = True
                i += 2
                continue
            if next_char == '.':
                current += '.'
                i += 2
                continue
            elif next_char == '\\':
                current += '\\'
                i += 2
                continue
            # Unknown escape - treat backslash literally
            current += c
        elif c == '.':
            if current or empty_key:
                parts.append(current)
                current = ''
                empty_key = False
        elif c == '[':
            if current or empty_key:
                parts.append(current)
                current = ''
                empty_key = False
            j = i + 1
            while j < len(path) and path[j] != ']':
                j += 1
            bracket_content = path[i+1:j]
            
            # Check for various identity formats
            if '=' in bracket_content:
                id_type, id_val_str = bracket_content.split('=', 1)
                
                if id_type == 'Y':
                    # Y-indexed section
                    parts.append(YIndexedSection(int(id_val_str)))
                elif id_type in ('uuid', 'slot'):
                    # Single value identity
                    parts.append(IdentityIndexedItem(id_type, id_val_str))
                elif id_type == 'uuid_pair':
                    # UUID as two longs
                    vals = id_val_str.split(',')
                    parts.append(IdentityIndexedItem(id_type, (int(vals[0]), int(vals[1]))))
                elif id_type == 'xyz':
                    # Position coordinates
                    vals = id_val_str.split(',')
                    parts.append(IdentityIndexedItem(id_type, (int(vals[0]), int(vals[1]), int(vals[2]))))
                else:
                    # Generic identity
                    parts.append(IdentityIndexedItem(id_type, id_val_str))
            else:
                # Could be integer index or coordinate-style key like "133,-17"
                if ',' in bracket_content:
                    # Coordinate-style key - the actual NBT key includes brackets like "[133,-17]"
                    parts.append(IdentityIndexedItem('coords', f'[{bracket_content}]'))
                else:
                    # Integer index
                    parts.append(int(bracket_content))
            i = j
        else:
            current += c
        i += 1
    
    if current or empty_key:
        parts.append(current)
    
    return parts


# Diff payload format. Version 2 adds msgpack extension types for NBT tag types
# (see _pack_ext), ORDER operations, and NBT file container metadata.
DIFF_FORMAT_VERSION = 2

_EXT_RAW_STRING = 8
_EXT_EMPTY_LIST = 9


def _pack_ext(value: Any):
    """msgpack default hook: encode typed NBT scalars, raw strings and typed empty lists."""
    import msgpack
    cls = type(value)
    tag = SCALAR_TYPES.get(cls)
    if tag is not None:
        if tag == 5:
            payload = struct.pack('>f', value)
        elif tag == 6:
            payload = struct.pack('>d', value)
        else:
            payload = msgpack.packb(int(value))
        return msgpack.ExtType(int(tag), payload)
    raise TypeError(f"Cannot serialize {cls!r}")


def _unpack_ext(code: int, payload: bytes) -> Any:
    import msgpack
    if code == _EXT_RAW_STRING:
        return RawString(payload)
    if code == _EXT_EMPTY_LIST:
        return EmptyList(payload[0])
    cls = SCALAR_CLASSES.get(code)
    if cls is None:
        return msgpack.ExtType(code, payload)
    if code == 5:
        return cls(struct.unpack('>f', payload)[0])
    if code == 6:
        return cls(struct.unpack('>d', payload)[0])
    return cls(msgpack.unpackb(payload))


# Built-in preset dictionaries for stored diffs (store format 3). Diffs are small (often
# under 200 bytes of msgpack) and repeat the same keys, NBT paths, tag names and block names
# from chunk to chunk, which plain zlib cannot exploit within one diff. A 32 KiB dictionary
# trained on diffs from Minecraft Alpha to 1.21 (tools/build_diff_dictionary.py) ships as
# data/diff-dictionary-<id>.bin, and the Java engine bundles the same file. A stored diff is
# either a zlib stream (no dictionary, as in format 2) or 0x01, dictionary id (LEB128),
# raw deflate stream; a zlib stream never starts with 0x01. Shipped dictionaries never
# change: a better one is added under the next id and made current.
DIFF_DICTIONARY_TAG = 0x01
CURRENT_DIFF_DICTIONARY = 1
_DIFF_DICTIONARIES: Dict[int, bytes] = {}


def diff_dictionary(dict_id: int) -> bytes:
    """A built-in diff dictionary by id."""
    data = _DIFF_DICTIONARIES.get(dict_id)
    if data is None:
        from pathlib import Path
        path = Path(__file__).resolve().parent / 'data' / f'diff-dictionary-{dict_id}.bin'
        if not path.is_file():
            raise ValueError(f"Diff needs dictionary {dict_id}, which this version of dragonbackup does not have")
        data = _DIFF_DICTIONARIES[dict_id] = path.read_bytes()
    return data


def uses_diff_dictionary(data: bytes) -> bool:
    return bool(data) and data[0] in (DIFF_DICTIONARY_TAG, DIFF_COMPACT_TAG)


def encode_diff_payload(msgpack_bytes: bytes) -> bytes:
    """Compresses diff msgpack for storage with the current dictionary."""
    co = zlib.compressobj(6, zlib.DEFLATED, -15, 8, zlib.Z_DEFAULT_STRATEGY,
                          diff_dictionary(CURRENT_DIFF_DICTIONARY))
    return bytes([DIFF_DICTIONARY_TAG, CURRENT_DIFF_DICTIONARY]) + co.compress(msgpack_bytes) + co.flush()


def decode_diff_payload(data: bytes) -> bytes:
    """The msgpack of a stored diff in any format (the compact layout for 0x02 diffs)."""
    if not uses_diff_dictionary(data):
        return zlib.decompress(data)
    dict_id, shift, p = 0, 0, 1
    while True:
        if p >= len(data) or shift > 28:
            raise ValueError("Truncated diff header")
        b = data[p]
        p += 1
        dict_id |= (b & 0x7F) << shift
        if not b & 0x80:
            break
        shift += 7
    do = zlib.decompressobj(-15, zdict=diff_dictionary(dict_id))
    out = do.decompress(data[p:]) + do.flush()
    if not do.eof:
        raise ValueError("Incomplete or truncated compressed stream")
    return out


# Store format 4 diffs: the same operations in a compact msgpack layout, compressed with
# dictionary 2 (trained on that layout) and stored as 0x02, dictionary id (LEB128), raw
# deflate stream. The layout is [base, ops] or [base, ops, file] (a base ':N' is the
# integer N), each op an array
# [shared, code, piece, ..., value]:
#   - the path is cut into pieces, before each '.' and '[' (a backslash escapes the next
#     character), so joining the pieces gives it back exactly; the op lists only the
#     pieces after the first `shared` ones of the previous op's path;
#   - a piece [N] (N a canonical non-negative decimal below 2^31) is the integer N, a
#     piece .key after the first is the string "key", and any other piece is its own text
#     as a string (first piece) or as extension 10 (later pieces);
#   - code numbers the operation (see _OP_CODES);
#   - an array_patch value {'type': T, 'patches': [[i, v], ...]} becomes [T code, gaps, values]
#     (gaps: the first index, then differences; values: bytes v & 0xFF for ByteArray, else
#     integers); any other value is written as in the format 3 layout.
DIFF_COMPACT_TAG = 0x02
CURRENT_COMPACT_DICTIONARY = 2
_EXT_PATH_PIECE = 10
_OP_ORDER = (DiffOperation.SET, DiffOperation.DELETE, DiffOperation.INSERT, DiffOperation.REMOVE,
             DiffOperation.REPLACE, DiffOperation.ARRAY_PATCH, DiffOperation.BLOCK_CHANGES,
             DiffOperation.TRUNCATE, DiffOperation.ORDER, DiffOperation.ALIGN)
_OP_CODES = {op: code for code, op in enumerate(_OP_ORDER)}
_PATCH_TYPES = ('ByteArray', 'IntArray', 'LongArray')


def path_pieces(path: str) -> List[str]:
    """A diff path cut before each '.' and '[' (backslash escapes); ''.join gives it back."""
    pieces = []
    start = i = 0
    n = len(path)
    while i < n:
        c = path[i]
        if c == '\\' and i + 1 < n:
            i += 2
            continue
        if (c == '.' or c == '[') and i > start:
            pieces.append(path[start:i])
            start = i
        i += 1
    if start < n:
        pieces.append(path[start:])
    return pieces


def _piece_index(piece: str) -> Optional[int]:
    """N for a piece [N] written canonically (no sign, no leading zeros), below 2^31."""
    digits = piece[1:-1]
    if len(piece) < 3 or piece[0] != '[' or piece[-1] != ']' or not digits.isascii() or not digits.isdigit():
        return None
    if len(digits) > 1 and digits[0] == '0':
        return None
    value = int(digits)
    return value if value < 2 ** 31 else None


def _encode_piece(piece: str, position: int) -> Any:
    import msgpack
    index = _piece_index(piece)
    if index is not None:
        return index
    if position > 0 and piece.startswith('.'):
        return piece[1:]
    if position == 0:
        return piece
    return msgpack.ExtType(_EXT_PATH_PIECE, piece.encode('utf-8'))


def _decode_piece(token: Any, position: int) -> str:
    import msgpack
    if isinstance(token, int) and not isinstance(token, bool):
        return f'[{token}]'
    if isinstance(token, str):
        return token if position == 0 else '.' + token
    if isinstance(token, msgpack.ExtType) and token.code == _EXT_PATH_PIECE:
        return token.data.decode('utf-8')
    raise ValueError(f"Bad path piece in diff: {token!r}")


def _compact_patch(value: Any) -> Optional[list]:
    """[type code, gaps, values] for a well-formed array_patch value, else None."""
    if not isinstance(value, dict) or set(value) != {'type', 'patches'} or value['type'] not in _PATCH_TYPES:
        return None
    code = _PATCH_TYPES.index(value['type'])
    gaps, values, previous = [], [], 0
    for pair in value['patches']:
        if len(pair) != 2:
            return None
        index, item = pair
        if type(index) is not int or type(item) is not int:
            return None
        if code == 0 and not -128 <= item <= 127:
            return None
        gaps.append(index - previous)
        values.append(item)
        previous = index
    if code == 0:
        return [code, gaps, bytes(v & 0xFF for v in values)]
    return [code, gaps, values]


def _expand_patch(value: list) -> Dict[str, Any]:
    code, gaps, values = value
    if code == 0:
        values = [v - 256 if v > 127 else v for v in values]
    patches, index = [], 0
    for gap, item in zip(gaps, values):
        index += gap
        patches.append([index, item])
    if len(patches) != len(gaps) or len(gaps) != len(values):
        raise ValueError("Array patch gaps and values differ in length")
    return {'type': _PATCH_TYPES[code], 'patches': patches}


def pack_compact_diff(diff: ChunkDiff) -> bytes:
    """The compact (store format 4) msgpack of a diff, before compression."""
    import msgpack
    ops = []
    previous: List[str] = []
    for path, op, value in diff.operations:
        pieces = path_pieces(path)
        shared = 0
        limit = min(len(pieces), len(previous))
        while shared < limit and pieces[shared] == previous[shared]:
            shared += 1
        # The value comes last: the op code and path pieces before it repeat from diff to
        # diff, so the dictionary can match them as one run.
        entry = [shared, _OP_CODES[op]]
        entry.extend(_encode_piece(pieces[i], i) for i in range(shared, len(pieces)))
        patch = _compact_patch(value) if op == DiffOperation.ARRAY_PATCH else None
        entry.append(patch if patch is not None else _serialize_value(value))
        ops.append(entry)
        previous = pieces
    base = diff.base_hash
    if isinstance(base, str) and 2 <= len(base) <= 19 and base[0] == ':' and base[1:].isascii() \
            and base[1:].isdigit() and str(int(base[1:])) == base[1:]:
        base = int(base[1:])
    data = [base, ops]
    if diff.file_meta:
        data.append(diff.file_meta)
    return msgpack.packb(data, use_bin_type=True, default=_pack_ext)


def unpack_compact_diff(msgpack_bytes: bytes) -> Tuple[Any, List[Tuple[str, DiffOperation, Any]], Optional[Dict]]:
    import msgpack
    obj = msgpack.unpackb(msgpack_bytes, raw=False, ext_hook=_unpack_ext_compact, strict_map_key=False)
    if not isinstance(obj, list) or len(obj) not in (2, 3):
        raise ValueError("Compact diff is not [base, ops(, file)]")
    operations = []
    previous: List[str] = []
    for entry in obj[1]:
        if len(entry) < 3:
            raise ValueError("Compact diff op is too short")
        shared, code, value = entry[0], entry[1], entry[-1]
        if not 0 <= shared <= len(previous):
            raise ValueError("Compact diff shares more path than the previous op has")
        pieces = previous[:shared] + [_decode_piece(t, shared + k) for k, t in enumerate(entry[2:-1])]
        op = _OP_ORDER[code]
        if op == DiffOperation.ARRAY_PATCH and isinstance(value, list):
            value = _expand_patch(value)
        else:
            value = _deserialize_value(value)
        operations.append((''.join(pieces), op, value))
        previous = pieces
    base = obj[0]
    if isinstance(base, int) and not isinstance(base, bool):
        base = f':{base}'
    return base, operations, (obj[2] if len(obj) == 3 else None)


def _unpack_ext_compact(code: int, payload: bytes) -> Any:
    import msgpack
    if code == _EXT_PATH_PIECE:
        return msgpack.ExtType(code, payload)
    return _unpack_ext(code, payload)


def uses_compact_diff(data: bytes) -> bool:
    return bool(data) and data[0] == DIFF_COMPACT_TAG


def encode_compact_payload(msgpack_bytes: bytes) -> bytes:
    co = zlib.compressobj(6, zlib.DEFLATED, -15, 8, zlib.Z_DEFAULT_STRATEGY,
                          diff_dictionary(CURRENT_COMPACT_DICTIONARY))
    return bytes([DIFF_COMPACT_TAG, CURRENT_COMPACT_DICTIONARY]) + co.compress(msgpack_bytes) + co.flush()


def serialize_diff(diff: ChunkDiff) -> bytes:
    """Serialize a ChunkDiff for storage (store format 4: compact layout, dictionary 2)."""
    if diff.serialized is not None:
        return diff.serialized
    return encode_compact_payload(pack_compact_diff(diff))


def serialize_diff_format3(diff: ChunkDiff) -> bytes:
    """A diff in the store format 3 layout (msgpack maps, dictionary 1); for tests and tools."""
    import msgpack
    ops_serializable = [{'p': path, 'o': op.value, 'v': _serialize_value(value)}
                        for path, op, value in diff.operations]
    data = {'base': diff.base_hash, 'ops': ops_serializable}
    if diff.file_meta:
        data['file'] = diff.file_meta
    return encode_diff_payload(msgpack.packb(data, use_bin_type=True, default=_pack_ext))


def deserialize_diff(data: bytes) -> ChunkDiff:
    """Deserialize a stored ChunkDiff (any format)."""
    import msgpack
    msgpack_bytes = decode_diff_payload(data)
    if uses_compact_diff(data):
        base, operations, file_meta = unpack_compact_diff(msgpack_bytes)
    else:
        obj = msgpack.unpackb(msgpack_bytes, raw=False, ext_hook=_unpack_ext, strict_map_key=False)
        operations = [(op_data['p'], DiffOperation(op_data['o']), _deserialize_value(op_data['v']))
                      for op_data in obj['ops']]
        base, file_meta = obj['base'], obj.get('file')
    return ChunkDiff(
        base_hash=base,
        operations=operations,
        compressed_size=len(data),
        serialized=data,  # Cache the serialized form
        file_meta=file_meta,
        compact=uses_compact_diff(data),
    )


def _serialize_value(value: Any) -> Any:
    """Convert NBT values to msgpack-serializable format.
    
    msgpack handles binary data natively, so we can store bytes and arrays
    more efficiently than JSON. Typed scalars are left for _pack_ext.
    """
    import msgpack
    if type(value) in SCALAR_TYPES:
        return _pack_ext(value)
    if isinstance(value, (IntArray, LongArray, ByteArray)):
        type_name = type(value).__name__
        # For msgpack, we can store arrays as binary data for efficiency
        if isinstance(value, ByteArray):
            # ByteArray data is already bytes - store directly
            data = value.data if isinstance(value.data, bytes) else bytes(value.data)
        else:
            # IntArray/LongArray - convert to list (msgpack will encode efficiently)
            data = value.data.tolist() if hasattr(value.data, 'tolist') else list(value.data)
        return {'_type': type_name, 'data': data}
    elif isinstance(value, bytes):
        # msgpack handles bytes natively - no need to convert to list!
        return {'_type': 'bytes', 'data': value}
    elif isinstance(value, dict):
        return {k: _serialize_value(v) for k, v in value.items()}
    elif isinstance(value, EmptyList):
        return msgpack.ExtType(_EXT_EMPTY_LIST, bytes((value.elem_type,)))
    elif isinstance(value, list):
        return [_serialize_value(v) for v in value]
    elif isinstance(value, RawString):
        return msgpack.ExtType(_EXT_RAW_STRING, value.raw)
    else:
        return value


def _deserialize_value(value: Any) -> Any:
    """Convert msgpack values back to NBT types."""
    if isinstance(value, dict):
        if '_type' in value:
            type_name = value['_type']
            data = value['data']
            if type_name == 'IntArray':
                return IntArray(data)
            elif type_name == 'LongArray':
                return LongArray(data)
            elif type_name == 'ByteArray':
                # msgpack preserves bytes directly, but handle list fallback
                if isinstance(data, bytes):
                    return ByteArray(data)
                else:
                    # Fallback for list format
                    data = [v & 0xFF for v in data]
                    return ByteArray(bytes(data))
            elif type_name == 'bytes':
                # msgpack preserves bytes directly, but handle list fallback
                if isinstance(data, bytes):
                    return data
                else:
                    # Fallback for list format
                    data = [v & 0xFF for v in data]
                    return bytes(data)
        return {k: _deserialize_value(v) for k, v in value.items()}
    elif isinstance(value, list) and not isinstance(value, EmptyList):
        return [_deserialize_value(v) for v in value]
    else:
        return value


# Outcomes of verify-on-write, reported by snapshot creation. A 'mismatch' means the
# diff engine could not reproduce a chunk/file exactly and the full version was stored.
DIFF_VERIFY_STATS = {'verified': 0, 'mismatch': 0, 'error': 0, 'unsupported': 0}

# Region chunk compression types that can be rebuilt byte-exactly.
_REBUILDABLE_CHUNK_COMPRESSION = (1, 2, 3, 4)


def reset_diff_verify_stats() -> None:
    for key in DIFF_VERIFY_STATS:
        DIFF_VERIFY_STATS[key] = 0


def compress_chunk_payload(raw: bytes, compression_type: int) -> Optional[bytes]:
    """Build a region chunk blob (length + type + data) the way Minecraft writes it.

    zlib level 6 is Java's Deflater default and reproduces Minecraft's bytes exactly;
    LZ4 (type 4) uses lz4-java's LZ4Block framing. Returns None for other (custom) types.
    """
    from .nbt import java_gzip
    if compression_type == 2:
        compressed = zlib.compress(raw, 6)
    elif compression_type == 1:
        compressed = java_gzip(raw)
    elif compression_type == 3:
        compressed = raw
    elif compression_type == 4:
        from .lz4block import compress as lz4block_compress
        compressed = lz4block_compress(raw)
    else:
        return None
    return struct.pack('>I', len(compressed) + 1) + bytes((compression_type,)) + compressed


def rebuild_chunk_raw(base_raw: bytes, diffs: List['ChunkDiff']) -> bytes:
    """Apply diffs (oldest first) to uncompressed base chunk NBT; returns uncompressed NBT."""
    name, nbt_data = parse_nbt(base_raw, compressed=False)
    nbt_data = canonicalize_chunk_level2(nbt_data, exact_palettes=exact_palettes(diffs))
    for diff in diffs:
        nbt_data = apply_nbt_diff(nbt_data, diff.operations)
    nbt_data = _reencode_blocks(nbt_data)
    return serialize_nbt(name, nbt_data, compress=False)


def compute_chunk_diff(
    old_blob: bytes,
    new_blob: bytes,
    old_hash: str,
    use_level2: bool = True,
    verify_chain: Optional[Tuple[bytes, List['ChunkDiff']]] = None,
) -> Optional[ChunkDiff]:
    """
    Compute a diff between two chunk blobs.

    The diff is verified before it is returned: it is serialized, deserialized and
    replayed, and the result must equal the new chunk's uncompressed bytes exactly.
    Otherwise None is returned and the caller stores the full chunk.

    verify_chain is (full base blob, diffs oldest first) for old_blob as stored. When
    given, the new diff is replayed on top of that whole chain, exactly as a restore
    applies it (one decoded base, all diffs, then re-encode), rather than on old_blob.
    
    Args:
        old_blob: Original chunk blob (compressed)
        new_blob: New chunk blob (compressed)
        old_hash: Hash of the old chunk (for reference)
        use_level2: Whether to use Level 2 canonicalization for blocks
        
    Returns:
        ChunkDiff if an exact diff is computable, None otherwise
    """
    from .hashing import get_cached_chunk_parse
    
    if (len(old_blob) < 5 or len(new_blob) < 5 or new_blob[4] != old_blob[4]
            or new_blob[4] not in _REBUILDABLE_CHUNK_COMPRESSION):
        DIFF_VERIFY_STATS['unsupported'] += 1
        return None

    try:
        old_raw, old_nbt_original = get_cached_chunk_parse(old_blob)
        new_raw, new_nbt_original = get_cached_chunk_parse(new_blob)

        if not old_raw or not new_raw or old_nbt_original is None or new_nbt_original is None:
            DIFF_VERIFY_STATS['error'] += 1
            return None
        
        if use_level2:
            # Keep original NBT for section storage, create canonicalized versions for diffing.
            # The palettes mode must be the one a restore will replay this chain with.
            exact = verify_chain is None or exact_palettes(verify_chain[1])
            old_nbt = canonicalize_chunk_level2(old_nbt_original, deepcopy='shallow', exact_palettes=exact)
            new_nbt = canonicalize_chunk_level2(new_nbt_original, deepcopy='shallow', exact_palettes=exact)
            # Pass originals for section storage
            operations = compute_nbt_diff(old_nbt, new_nbt, '', old_nbt_original, new_nbt_original)
        else:
            # For 1.7.10 and other non-level2 chunks, don't pass originals
            # since there's no canonicalization happening
            old_nbt = old_nbt_original
            new_nbt = new_nbt_original
            operations = compute_nbt_diff(old_nbt, new_nbt, '', None, None)
        
        diff = ChunkDiff(base_hash=old_hash, operations=operations)
        
        serialized = serialize_diff(diff)
        diff.compressed_size = len(serialized)
        diff.serialized = serialized  # Cache serialized form

        # Verify-on-write: replay exactly what a restore will do.
        replayed = deserialize_diff(serialized)
        if verify_chain is not None:
            from .hashing import decompress_chunk_blob
            chain_base, chain_diffs = verify_chain
            rebuilt = rebuild_chunk_raw(decompress_chunk_blob(chain_base), list(chain_diffs) + [replayed])
        else:
            rebuilt = rebuild_chunk_raw(old_raw, [replayed])
        if rebuilt != new_raw:
            DIFF_VERIFY_STATS['mismatch'] += 1
            return None
        DIFF_VERIFY_STATS['verified'] += 1
        return diff
        
    except Exception:
        DIFF_VERIFY_STATS['error'] += 1
        return None


def apply_chunk_diff(
    base_blob: bytes,
    diff: ChunkDiff,
    use_level2: bool = True
) -> Optional[bytes]:
    """
    Apply a diff to a base chunk to produce the new chunk.
    
    Args:
        base_blob: Original chunk blob (compressed)
        diff: ChunkDiff to apply
        use_level2: Whether Level 2 was used (need to re-encode blocks)
        
    Returns:
        New chunk blob, or None on error
    """
    from .hashing import decompress_chunk_blob
    
    try:
        base_raw = decompress_chunk_blob(base_blob)
        if not base_raw:
            return None
        return compress_chunk_payload(rebuild_chunk_raw(base_raw, [diff]), base_blob[4])
    except Exception:
        return None


def _reencode_blocks(nbt_data: Dict[str, Any], deepcopy: Union[bool, str] = False) -> Dict[str, Any]:
    """Re-encode block_hashes and biome_hashes back to packed palette format.
    
    Uses the EXISTING Palette (which has been diffed positionally) to re-encode
    the hashes back to BlockStates. This preserves Palette ordering.
    
    Note: By default, this modifies nbt_data in place for performance.
    All current callers use the pattern `nbt = func(nbt)` so the original is discarded.
    Copy modes:
    - False: modify in place
    - 'shallow': copy only the root/level/sections structure
    - True: full deepcopy
    
    Format detection:
    - block_states dict present = new format (1.18+)
    - Palette present = old format
    """
    result = _copy_chunk_for_section_modification(nbt_data, deepcopy)
    
    level = result.get('Level', result)
    sections = level.get('Sections', level.get('sections', []))
    padded_legacy = _uses_padded_packing(nbt_data)
    if not isinstance(sections, list):
        return result  # e.g. POI chunks, whose Sections is a compound keyed by Y
    
    for section in sections:
        if not isinstance(section, dict):
            continue
        # Detect format from presence of block_states dict vs Palette
        is_new_format = 'block_states' in section and isinstance(section.get('block_states'), dict)
        
        # Handle block_hashes: re-encode using existing Palette
        if 'block_hashes' in section:
            hashes = section.pop('block_hashes')
            
            # Get existing palette (which has been diffed positionally)
            if is_new_format:
                palette = section.get('block_states', {}).get('palette', [])
            else:
                palette = section.get('Palette', section.get('palette', []))
            
            # Build hash-to-index mapping from palette
            palette_hashes = np.array([_hash_block_state(entry) for entry in palette], dtype=np.int64)
            
            # Convert hashes to palette indices using numpy searchsorted
            hash_data = hashes.data if hasattr(hashes, 'data') else hashes
            hash_arr = np.array(hash_data, dtype=np.int64)
            
            # Create mapping: for each hash in hash_arr, find its index in palette_hashes
            # Use broadcasting comparison for small palettes (faster than dict lookup in numpy)
            if len(palette) <= 64:
                # Small palette: use broadcasting
                matches = (hash_arr[:, np.newaxis] == palette_hashes[np.newaxis, :])
                indices = np.argmax(matches, axis=1)
                # Where no match, use 0
                no_match = ~np.any(matches, axis=1)
                indices[no_match] = 0
            else:
                # Large palette: use dict lookup (rare case)
                hash_to_index = {h: i for i, h in enumerate(palette_hashes.tolist())}
                indices = np.array([hash_to_index.get(h, 0) for h in hash_arr], dtype=np.int32)
            
            indices = indices.tolist()
            
            # Pack indices into BlockStates
            block_states = _pack_block_indices(indices, len(palette), padded=is_new_format or padded_legacy)
            
            if is_new_format:
                section['block_states']['data'] = block_states
            else:
                section['BlockStates'] = block_states
        
        # Handle biome_hashes: re-encode using existing biomes.palette
        if 'biome_hashes' in section:
            biome_hashes = section.pop('biome_hashes')
            
            # Get existing biome palette (which has been diffed positionally)
            biome_palette = section.get('biomes', {}).get('palette', [])
            
            # Build hash-to-index mapping from biome palette using numpy
            palette_hashes = np.array([_hash_biome(biome) for biome in biome_palette], dtype=np.int64)
            
            hash_data = biome_hashes.data if hasattr(biome_hashes, 'data') else biome_hashes
            hash_arr = np.array(hash_data, dtype=np.int64)
            
            # Use broadcasting for small palettes (biome palettes are typically small)
            if len(biome_palette) <= 64:
                matches = (hash_arr[:, np.newaxis] == palette_hashes[np.newaxis, :])
                indices = np.argmax(matches, axis=1)
                no_match = ~np.any(matches, axis=1)
                indices[no_match] = 0
            else:
                hash_to_index = {h: i for i, h in enumerate(palette_hashes.tolist())}
                indices = np.array([hash_to_index.get(h, 0) for h in hash_arr], dtype=np.int32)
            
            indices = indices.tolist()
            
            # Pack indices into biome data
            biome_data = _pack_biome_indices(indices, len(biome_palette), padded=True)
            section['biomes']['data'] = biome_data
        
        # Final cleanup: remove any remaining internal keys that shouldn't be in output
        for internal_key in _INTERNAL_KEYS:
            section.pop(internal_key, None)
    
    return result


def _encode_biome_palette(biomes: List[str]) -> Tuple[List[str], LongArray]:
    """
    Encode biome list back to palette format.
    
    Returns (palette, data) where data is a LongArray.
    """
    if not biomes:
        return [], LongArray([])
    
    # Build palette from unique biomes
    palette = []
    palette_map = {}
    indices = []
    
    for biome in biomes:
        if biome not in palette_map:
            palette_map[biome] = len(palette)
            palette.append(biome)
        indices.append(palette_map[biome])
    
    # Calculate bits per biome
    palette_size = len(palette)
    bits_per_biome = max(1, (palette_size - 1).bit_length())
    
    # Pack indices into longs
    longs = []
    current_long = 0
    bit_index = 0
    
    for idx in indices:
        current_long |= (idx << bit_index)
        bit_index += bits_per_biome
        
        if bit_index >= 64:
            longs.append(current_long & ((1 << 64) - 1))
            # Handle overflow bits
            overflow_bits = bit_index - 64
            current_long = idx >> (bits_per_biome - overflow_bits) if overflow_bits > 0 else 0
            bit_index = overflow_bits
    
    # Don't forget remaining bits
    if bit_index > 0:
        longs.append(current_long & ((1 << 64) - 1))
    
    # Convert to signed longs for NBT
    signed_longs = []
    for val in longs:
        if val >= (1 << 63):
            val -= (1 << 64)
        signed_longs.append(val)
    
    return palette, LongArray(signed_longs)


# NBT file extensions that can be diffed
NBT_FILE_EXTENSIONS = {'.dat', '.dat_old', '.nbt', '.dat_mcr', '.schematic', '.mclevel'}


def compute_nbt_file_diff(
    old_data: bytes,
    new_data: bytes,
    old_ref: str
) -> Optional[ChunkDiff]:
    """
    Compute a diff between two NBT file contents.

    Like compute_chunk_diff, the diff is verified: applying it to old_data must
    reproduce new_data byte-for-byte (including compression), otherwise None.
    
    Args:
        old_data: Original file bytes (gzip, zlib or uncompressed NBT)
        new_data: New file bytes (gzip, zlib or uncompressed NBT)
        old_ref: Reference string for the base (e.g. "path:version")
        
    Returns:
        ChunkDiff if an exact diff is computable, None otherwise
    """
    try:
        old_raw, _ = decompress_nbt_container(old_data)
        new_raw, new_container = decompress_nbt_container(new_data)
        new_name, new_nbt = parse_nbt(new_raw, compressed=False)
    except Exception:
        DIFF_VERIFY_STATS['error'] += 1
        return None
    try:
        _, old_nbt = parse_nbt(old_raw, compressed=False)
    except Exception:
        # The previous version is not valid NBT (e.g. an empty file written mid-save):
        # nothing to diff against, so the new version is stored in full.
        DIFF_VERIFY_STATS['unsupported'] += 1
        return None
    try:
        
        operations = compute_nbt_diff(old_nbt, new_nbt)
        
        diff = ChunkDiff(base_hash=old_ref, operations=operations,
                         file_meta={'root': new_name, 'container': new_container})
        
        serialized = serialize_diff(diff)
        diff.compressed_size = len(serialized)
        diff.serialized = serialized  # Cache serialized form

        if apply_nbt_file_diff(old_data, deserialize_diff(serialized)) != new_data:
            DIFF_VERIFY_STATS['mismatch'] += 1
            return None
        DIFF_VERIFY_STATS['verified'] += 1
        return diff
        
    except Exception:
        DIFF_VERIFY_STATS['error'] += 1
        return None


def apply_nbt_file_diff(
    base_data: bytes,
    diff: ChunkDiff
) -> Optional[bytes]:
    """
    Apply a diff to a base NBT file to produce the new file.

    The result keeps the root tag name and compression container recorded in the
    diff (falling back to the base file's for diffs that predate that metadata).
    
    Args:
        base_data: Original file bytes
        diff: ChunkDiff to apply
        
    Returns:
        New file bytes, or None on error
    """
    try:
        base_raw, base_container = decompress_nbt_container(base_data)
        base_name, base_nbt = parse_nbt(base_raw, compressed=False)
        
        result_nbt = apply_nbt_diff(base_nbt, diff.operations)

        meta = diff.file_meta or {}
        result_bytes = serialize_nbt(meta.get('root', base_name), result_nbt, compress=False)
        return compress_nbt_container(result_bytes, meta.get('container', base_container))
            
    except Exception:
        return None


def is_nbt_file(path: str) -> bool:
    """Check if a file path is an NBT file that can be diffed (by extension)."""
    from pathlib import Path
    return Path(path).suffix.lower() in NBT_FILE_EXTENSIONS


def is_nbt_data(data: bytes) -> bool:
    """Check if data is actually NBT format (content-based detection).
    
    NBT files start with either:
    - Gzip magic (1f 8b) for compressed NBT
    - Tag type 0x0a (compound) for uncompressed NBT
    
    Some .dat files (e.g., AE2 compass data) are raw binary, not NBT.
    """
    if not data or len(data) < 2:
        return False
    
    # Gzip compressed
    if data[0:2] == b'\x1f\x8b':
        return True
    
    # Uncompressed NBT starts with compound tag (0x0a)
    if data[0] == 0x0a:
        return True
    
    return False
