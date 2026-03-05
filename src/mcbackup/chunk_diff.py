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
import zlib

from .nbt import (
    parse_nbt, serialize_nbt, NBTValue, 
    IntArray, LongArray, ByteArray
)
from .normalize import NormalizeProfile


class DiffOperation(Enum):
    """Types of diff operations."""
    SET = "set"           # Set a value at a path
    DELETE = "delete"     # Delete a key from a compound
    INSERT = "insert"     # Insert into a list at index
    REMOVE = "remove"     # Remove from a list at index
    REPLACE = "replace"   # Replace entire value (for large changes)
    ARRAY_PATCH = "array_patch"  # Sparse array diff: [(index, value), ...]


@dataclass
class ChunkDiff:
    """Represents the diff between two chunk versions."""
    base_hash: str                    # Hash of the base chunk
    operations: List[Tuple[str, DiffOperation, Any]]  # (path, op, value)
    compressed_size: int = 0          # Size when serialized and compressed
    
    def is_efficient(self, full_chunk_size: int, threshold: float = 0.5) -> bool:
        """Check if using this diff is more efficient than storing full chunk."""
        return self.compressed_size < full_chunk_size * threshold


@dataclass
class YIndexedSection:
    """Marker for Y-indexed section access in diff paths."""
    y: int


@dataclass 
class DecodedSection:
    """A chunk section with decoded block data."""
    y: int
    blocks: List[str]  # 4096 global block IDs (e.g., "minecraft:stone")
    block_properties: List[Optional[Dict[str, str]]]  # Properties for each block
    block_light: Optional[bytes] = None
    sky_light: Optional[bytes] = None
    
    
# Fixed-size position/rotation lists that should be diffed element-wise (case-insensitive)
# Maps lowercase key name to expected length
FIXED_SIZE_LISTS: Dict[str, int] = {
    'pos': 3,        # Entity position [x, y, z]
    'motion': 3,     # Entity motion [dx, dy, dz]
    'rotation': 2,   # Entity rotation [yaw, pitch]
}

# Density threshold for array diffing - if more than this fraction differs, replace whole array
ARRAY_DIFF_DENSITY_THRESHOLD = 0.5

# Fields to ignore when computing diffs based on normalization level
# These can appear at any level in the NBT hierarchy
DIFF_IGNORE_FIELDS: Dict[str, Set[str]] = {
    'strict': set(),
    'standard': {
        'InhabitedTime',
        'LastUpdate',
    },
    'aggressive': {
        'InhabitedTime',
        'LastUpdate',
        'Heightmaps',
        'isLightOn',
        'BlockLight',  # Section-level lighting
        'SkyLight',    # Section-level lighting
        'Lights',
        'block_light', # 1.18+ lowercase variant
        'sky_light',   # 1.18+ lowercase variant
    },
}


def decode_block_states(palette: List[Dict], block_states: LongArray) -> Tuple[List[str], List[Optional[Dict]]]:
    """
    Decode palette-indexed BlockStates to global block IDs.
    
    Args:
        palette: List of block state compounds with 'Name' and optional 'Properties'
        block_states: LongArray of bit-packed palette indices
        
    Returns:
        Tuple of (block_names, block_properties) lists, each with 4096 entries
    """
    if not palette or not block_states:
        return [], []
    
    data = block_states.data if hasattr(block_states, 'data') else block_states
    if not data:
        return [], []
    
    palette_size = len(palette)
    bits_per_block = max(4, (palette_size - 1).bit_length())
    
    blocks = []
    properties = []
    bit_index = 0
    blocks_per_section = 4096
    
    for _ in range(blocks_per_section):
        long_index = bit_index // 64
        if long_index >= len(data):
            break
        
        bit_offset = bit_index % 64
        
        if bit_offset + bits_per_block <= 64:
            value = (data[long_index] >> bit_offset) & ((1 << bits_per_block) - 1)
        else:
            bits_in_first = 64 - bit_offset
            bits_in_second = bits_per_block - bits_in_first
            value = (data[long_index] >> bit_offset) & ((1 << bits_in_first) - 1)
            if long_index + 1 < len(data):
                value |= (data[long_index + 1] & ((1 << bits_in_second) - 1)) << bits_in_first
        
        if value < palette_size:
            entry = palette[value]
            blocks.append(entry.get('Name', 'minecraft:air'))
            properties.append(entry.get('Properties'))
        else:
            blocks.append('minecraft:air')
            properties.append(None)
        
        bit_index += bits_per_block
    
    return blocks, properties


def encode_block_states(blocks: List[str], properties: List[Optional[Dict]]) -> Tuple[List[Dict], LongArray]:
    """
    Encode global block IDs back to palette + BlockStates.
    
    Args:
        blocks: List of 4096 block names
        properties: List of 4096 block property dicts (or None)
        
    Returns:
        Tuple of (palette, block_states_long_array)
    """
    palette = []
    palette_map = {}
    indices = []
    
    for block_name, props in zip(blocks, properties):
        entry = {'Name': block_name}
        if props:
            entry['Properties'] = props
        
        key = (block_name, tuple(sorted(props.items())) if props else None)
        
        if key not in palette_map:
            palette_map[key] = len(palette)
            palette.append(entry)
        
        indices.append(palette_map[key])
    
    palette_size = len(palette)
    bits_per_block = max(4, (palette_size - 1).bit_length())
    
    longs = []
    current_long = 0
    bits_used = 0
    
    for index in indices:
        if bits_used + bits_per_block > 64:
            longs.append(current_long)
            current_long = 0
            bits_used = 0
        
        current_long |= (index << bits_used)
        bits_used += bits_per_block
    
    if bits_used > 0:
        longs.append(current_long)
    
    return palette, LongArray(longs)


def canonicalize_chunk_level2(nbt_data: Dict[str, Any]) -> Dict[str, Any]:
    """
    Apply Level 2 canonicalization: decode all palette-based block storage.
    
    This transforms the chunk so block data is stored as global IDs,
    making semantic comparison possible across palette changes.
    """
    result = copy.deepcopy(nbt_data)
    
    level = result.get('Level', result)
    sections = level.get('Sections', level.get('sections', []))
    
    for section in sections:
        palette = section.get('Palette', section.get('palette', []))
        block_states = section.get('BlockStates', section.get('block_states'))
        
        if palette and block_states:
            blocks, properties = decode_block_states(palette, block_states)
            section['_decoded_blocks'] = blocks
            section['_decoded_properties'] = properties
    
    return result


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
    diff_normalize: str,
    path: str
) -> List[Tuple[str, DiffOperation, Any]]:
    """
    Diff sections by matching on Y coordinate instead of list index.
    """
    operations = []
    
    # Build maps by Y coordinate
    def get_y(section):
        return section.get('Y', section.get('y'))
    
    old_by_y = {get_y(s): s for s in old_sections}
    new_by_y = {get_y(s): s for s in new_sections}
    
    old_ys = set(old_by_y.keys())
    new_ys = set(new_by_y.keys())
    
    # Sections removed
    for y in old_ys - new_ys:
        operations.append((f"{path}[Y={y}]", DiffOperation.DELETE, None))
    
    # Sections added
    for y in new_ys - old_ys:
        operations.append((f"{path}[Y={y}]", DiffOperation.SET, new_by_y[y]))
    
    # Sections that exist in both - diff them
    for y in old_ys & new_ys:
        section_path = f"{path}[Y={y}]"
        child_ops = compute_nbt_diff(old_by_y[y], new_by_y[y], diff_normalize, section_path)
        operations.extend(child_ops)
    
    return operations


def _is_fixed_size_list(path: str, lst: list) -> Optional[int]:
    """
    Check if path refers to a fixed-size list like Pos, Motion, Rotation.
    Returns expected length if it is, None otherwise.
    Case-insensitive matching.
    """
    if not path:
        return None
    # Get the last key from the path (after last '.' or the whole thing)
    last_key = path.rsplit('.', 1)[-1]
    # Remove any array index suffix like [0]
    if '[' in last_key:
        last_key = last_key.split('[')[0]
    return FIXED_SIZE_LISTS.get(last_key.lower())


def _values_equal(a: Any, b: Any) -> bool:
    """
    Type-agnostic value comparison.
    Handles int/float/string comparisons gracefully.
    """
    # Same type - direct comparison
    if type(a) == type(b):
        return a == b
    
    # Numeric comparison (int vs float)
    if isinstance(a, (int, float)) and isinstance(b, (int, float)):
        return a == b
    
    # String conversion fallback for mixed types
    try:
        return str(a) == str(b)
    except:
        return False


def _diff_array(
    old_array: Union[IntArray, LongArray, ByteArray],
    new_array: Union[IntArray, LongArray, ByteArray],
    threshold: float = ARRAY_DIFF_DENSITY_THRESHOLD
) -> Optional[List[Tuple[int, Any]]]:
    """
    Compute sparse diff for arrays with same length.
    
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
    
    changes = []
    for i in range(len(old_data)):
        if old_data[i] != new_data[i]:
            changes.append((i, new_data[i]))
    
    # Check density
    if len(changes) / len(old_data) > threshold:
        return None  # Too dense, use full replacement
    
    return changes


def _diff_fixed_list(
    old_list: list,
    new_list: list,
    path: str,
    diff_normalize: str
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
            operations.append((f"{path}[{i}]", DiffOperation.SET, new_val))
    
    return operations


def compute_nbt_diff(
    old_nbt: Dict[str, Any],
    new_nbt: Dict[str, Any],
    diff_normalize: str = 'strict',
    path: str = ''
) -> List[Tuple[str, DiffOperation, Any]]:
    """
    Compute NBT-aware diff between two chunk NBT structures.
    
    Args:
        old_nbt: Original chunk NBT data
        new_nbt: New chunk NBT data  
        diff_normalize: Normalization level for ignoring volatile fields
        path: Current path in the NBT tree (for recursion)
        
    Returns:
        List of (path, operation, value) tuples
    """
    operations = []
    ignore_fields = DIFF_IGNORE_FIELDS.get(diff_normalize, set())
    
    if type(old_nbt) != type(new_nbt):
        operations.append((path, DiffOperation.REPLACE, new_nbt))
        return operations
    
    if isinstance(old_nbt, dict):
        old_keys = set(old_nbt.keys())
        new_keys = set(new_nbt.keys())
        
        for key in old_keys - new_keys:
            if key not in ignore_fields and not key.startswith('_'):
                operations.append((f"{path}.{key}" if path else key, DiffOperation.DELETE, None))
        
        for key in new_keys - old_keys:
            if key not in ignore_fields and not key.startswith('_'):
                operations.append((f"{path}.{key}" if path else key, DiffOperation.SET, new_nbt[key]))
        
        for key in old_keys & new_keys:
            if key in ignore_fields or key.startswith('_'):
                continue
            
            child_path = f"{path}.{key}" if path else key
            child_ops = compute_nbt_diff(old_nbt[key], new_nbt[key], diff_normalize, child_path)
            operations.extend(child_ops)
    
    elif isinstance(old_nbt, list):
        # Special handling for Sections - match by Y coordinate
        if _is_sections_list(path, old_nbt) or _is_sections_list(path, new_nbt):
            return _diff_sections(old_nbt, new_nbt, diff_normalize, path)
        
        # Check for fixed-size lists (Pos, Motion, Rotation) - case insensitive
        fixed_len = _is_fixed_size_list(path, old_nbt)
        if fixed_len is not None:
            return _diff_fixed_list(old_nbt, new_nbt, path, diff_normalize)
        
        if len(old_nbt) != len(new_nbt):
            operations.append((path, DiffOperation.REPLACE, new_nbt))
        else:
            for i, (old_item, new_item) in enumerate(zip(old_nbt, new_nbt)):
                child_path = f"{path}[{i}]"
                child_ops = compute_nbt_diff(old_item, new_item, diff_normalize, child_path)
                operations.extend(child_ops)
    
    elif isinstance(old_nbt, (IntArray, LongArray, ByteArray)):
        old_data = old_nbt.data if hasattr(old_nbt, 'data') else old_nbt
        new_data = new_nbt.data if hasattr(new_nbt, 'data') else new_nbt
        if old_data != new_data:
            # Try sparse array diff first
            sparse_diff = _diff_array(old_nbt, new_nbt)
            if sparse_diff is not None:
                # Sparse diff is efficient - store array type for reconstruction
                array_type = type(old_nbt).__name__
                operations.append((path, DiffOperation.ARRAY_PATCH, {
                    'type': array_type,
                    'patches': sparse_diff
                }))
            else:
                # Too dense - full replacement
                operations.append((path, DiffOperation.REPLACE, new_nbt))
    
    elif not _values_equal(old_nbt, new_nbt):
        operations.append((path, DiffOperation.SET, new_nbt))
    
    return operations


def apply_nbt_diff(
    base_nbt: Dict[str, Any],
    operations: List[Tuple[str, DiffOperation, Any]]
) -> Dict[str, Any]:
    """
    Apply diff operations to a base NBT structure.
    
    Args:
        base_nbt: Original chunk NBT data
        operations: List of (path, operation, value) tuples
        
    Returns:
        New NBT data with operations applied
    """
    result = copy.deepcopy(base_nbt)
    
    for path, op, value in operations:
        _apply_operation(result, path, op, value)
    
    return result


def _find_section_by_y(sections_list: List[Dict], y: int) -> Tuple[int, Optional[Dict]]:
    """Find a section in a list by Y coordinate, return (index, section)."""
    for i, section in enumerate(sections_list):
        section_y = section.get('Y', section.get('y'))
        if section_y == y:
            return i, section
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
                current.append(section)
            current = section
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
                current.append(value)
        elif isinstance(final_key, int):
            current[final_key] = value
        else:
            current[final_key] = value
    elif op == DiffOperation.DELETE:
        if isinstance(final_key, YIndexedSection):
            # Remove section by Y
            idx, _ = _find_section_by_y(current, final_key.y)
            if idx >= 0:
                del current[idx]
        elif isinstance(final_key, int):
            del current[final_key]
        else:
            del current[final_key]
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
            current[final_key] = ByteArray(bytes(data))
        else:
            current[final_key] = data


def _parse_path(path: str) -> List[Union[str, int, 'YIndexedSection']]:
    """Parse a path string like 'Level.Sections[Y=3].Palette' into parts."""
    parts = []
    current = ''
    i = 0
    
    while i < len(path):
        c = path[i]
        if c == '.':
            if current:
                parts.append(current)
                current = ''
        elif c == '[':
            if current:
                parts.append(current)
                current = ''
            j = i + 1
            while j < len(path) and path[j] != ']':
                j += 1
            bracket_content = path[i+1:j]
            # Check for Y=N format
            if bracket_content.startswith('Y='):
                y_val = int(bracket_content[2:])
                parts.append(YIndexedSection(y_val))
            else:
                parts.append(int(bracket_content))
            i = j
        else:
            current += c
        i += 1
    
    if current:
        parts.append(current)
    
    return parts


def serialize_diff(diff: ChunkDiff) -> bytes:
    """Serialize a ChunkDiff to bytes for storage."""
    import json
    
    ops_serializable = []
    for path, op, value in diff.operations:
        ops_serializable.append({
            'p': path,
            'o': op.value,
            'v': _serialize_value(value)
        })
    
    data = {
        'base': diff.base_hash,
        'ops': ops_serializable
    }
    
    json_bytes = json.dumps(data, separators=(',', ':')).encode('utf-8')
    return zlib.compress(json_bytes)


def deserialize_diff(data: bytes) -> ChunkDiff:
    """Deserialize a ChunkDiff from bytes."""
    import json
    
    json_bytes = zlib.decompress(data)
    obj = json.loads(json_bytes.decode('utf-8'))
    
    operations = []
    for op_data in obj['ops']:
        path = op_data['p']
        op = DiffOperation(op_data['o'])
        value = _deserialize_value(op_data['v'])
        operations.append((path, op, value))
    
    return ChunkDiff(
        base_hash=obj['base'],
        operations=operations,
        compressed_size=len(data)
    )


def _serialize_value(value: Any) -> Any:
    """Convert NBT values to JSON-serializable format."""
    if isinstance(value, (IntArray, LongArray, ByteArray)):
        type_name = type(value).__name__
        return {'_type': type_name, 'data': list(value.data)}
    elif isinstance(value, bytes):
        return {'_type': 'bytes', 'data': list(value)}
    elif isinstance(value, dict):
        return {k: _serialize_value(v) for k, v in value.items()}
    elif isinstance(value, list):
        return [_serialize_value(v) for v in value]
    else:
        return value


def _deserialize_value(value: Any) -> Any:
    """Convert JSON values back to NBT types."""
    if isinstance(value, dict):
        if '_type' in value:
            type_name = value['_type']
            if type_name == 'IntArray':
                return IntArray(value['data'])
            elif type_name == 'LongArray':
                return LongArray(value['data'])
            elif type_name == 'ByteArray':
                return ByteArray(bytes(value['data']))
            elif type_name == 'bytes':
                return bytes(value['data'])
        return {k: _deserialize_value(v) for k, v in value.items()}
    elif isinstance(value, list):
        return [_deserialize_value(v) for v in value]
    else:
        return value


def compute_chunk_diff(
    old_blob: bytes,
    new_blob: bytes,
    old_hash: str,
    diff_normalize: str = 'strict',
    use_level2: bool = True
) -> Optional[ChunkDiff]:
    """
    Compute a diff between two chunk blobs.
    
    Args:
        old_blob: Original chunk blob (compressed)
        new_blob: New chunk blob (compressed)
        old_hash: Hash of the old chunk (for reference)
        diff_normalize: Normalization level for ignoring volatile fields
        use_level2: Whether to use Level 2 canonicalization for blocks
        
    Returns:
        ChunkDiff if diff is computable, None on error
    """
    from .hashing import decompress_chunk_blob
    
    try:
        old_raw = decompress_chunk_blob(old_blob)
        new_raw = decompress_chunk_blob(new_blob)
        
        if not old_raw or not new_raw:
            return None
        
        _, old_nbt = parse_nbt(old_raw, compressed=False)
        _, new_nbt = parse_nbt(new_raw, compressed=False)
        
        if use_level2:
            old_nbt = canonicalize_chunk_level2(old_nbt)
            new_nbt = canonicalize_chunk_level2(new_nbt)
        
        operations = compute_nbt_diff(old_nbt, new_nbt, diff_normalize)
        
        diff = ChunkDiff(base_hash=old_hash, operations=operations)
        
        serialized = serialize_diff(diff)
        diff.compressed_size = len(serialized)
        
        return diff
        
    except Exception as e:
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
    import gzip
    
    try:
        base_raw = decompress_chunk_blob(base_blob)
        if not base_raw:
            return None
        
        _, base_nbt = parse_nbt(base_raw, compressed=False)
        
        if use_level2:
            base_nbt = canonicalize_chunk_level2(base_nbt)
        
        result_nbt = apply_nbt_diff(base_nbt, diff.operations)
        
        if use_level2:
            result_nbt = _reencode_blocks(result_nbt)
        
        result_bytes = serialize_nbt('', result_nbt, compress=False)
        
        # Detect compression from blob header (byte 4 in region format)
        # Blob format: 4-byte length + 1-byte compression type + compressed data
        import struct
        
        if len(base_blob) > 5:
            compression_type = base_blob[4]
        else:
            compression_type = 2  # Default to zlib
        
        if compression_type == 1:  # GZIP
            compressed = gzip.compress(result_bytes)
        elif compression_type == 2:  # ZLIB
            compressed = zlib.compress(result_bytes)
        else:
            compressed = result_bytes
            compression_type = 3  # Uncompressed
        
        # Build blob with header: length (includes compression byte) + compression + data
        length = len(compressed) + 1
        return struct.pack('>I', length) + bytes([compression_type]) + compressed
            
    except Exception as e:
        return None


def _reencode_blocks(nbt_data: Dict[str, Any]) -> Dict[str, Any]:
    """Re-encode decoded blocks back to palette format."""
    result = copy.deepcopy(nbt_data)
    
    level = result.get('Level', result)
    sections = level.get('Sections', level.get('sections', []))
    
    for section in sections:
        if '_decoded_blocks' in section and '_decoded_properties' in section:
            blocks = section.pop('_decoded_blocks')
            properties = section.pop('_decoded_properties')
            
            palette, block_states = encode_block_states(blocks, properties)
            
            if 'Palette' in section:
                section['Palette'] = palette
                section['BlockStates'] = block_states
            elif 'palette' in section:
                section['palette'] = palette
                section['block_states'] = block_states
    
    return result
