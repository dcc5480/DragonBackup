"""
Canonical representation for NBT data.

Provides deterministic serialization for hashing and optional
block palette decoding for advanced analysis.
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Set, Tuple

from .nbt import (
    ByteArray, IntArray, LongArray, NBTValue,
    serialize_nbt_canonical, nbt_equals
)


# Fields that change frequently but don't affect world content
VOLATILE_FIELDS: Set[str] = {
    'InhabitedTime',
    'LastUpdate',
}

# Fields that can be recalculated by Minecraft
RECALCULABLE_FIELDS: Set[str] = {
    'Heightmaps',
    'isLightOn',
}

# Light-related fields (stored in sections)
LIGHT_FIELDS: Set[str] = {
    'BlockLight',
    'SkyLight',
}


@dataclass
class CanonicalConfig:
    """Configuration for canonical representation."""
    remove_volatile: bool = True
    remove_light: bool = False
    remove_heightmaps: bool = False
    sort_palette: bool = False  # Phase 5 feature


def remove_fields(data: Dict[str, Any], fields: Set[str]) -> Dict[str, Any]:
    """Remove specified fields from a compound tag (shallow)."""
    return {k: v for k, v in data.items() if k not in fields}


def deep_remove_fields(data: NBTValue, fields: Set[str]) -> NBTValue:
    """Recursively remove specified fields from NBT data."""
    if isinstance(data, dict):
        result = {}
        for k, v in data.items():
            if k not in fields:
                result[k] = deep_remove_fields(v, fields)
        return result
    elif isinstance(data, list):
        return [deep_remove_fields(item, fields) for item in data]
    else:
        return data


def canonicalize_chunk(chunk_data: Dict[str, Any], 
                       config: Optional[CanonicalConfig] = None) -> Dict[str, Any]:
    """
    Convert chunk NBT to canonical form for hashing.
    
    Args:
        chunk_data: Parsed chunk NBT compound
        config: Canonicalization options
    
    Returns:
        Canonicalized chunk data
    """
    if config is None:
        config = CanonicalConfig()
    
    result = dict(chunk_data)
    
    # Remove volatile fields
    if config.remove_volatile:
        result = remove_fields(result, VOLATILE_FIELDS)
    
    # Remove heightmaps
    if config.remove_heightmaps:
        result = remove_fields(result, {'Heightmaps'})
    
    # Process sections to remove light data
    if config.remove_light and 'sections' in result:
        sections = []
        for section in result['sections']:
            if isinstance(section, dict):
                section = remove_fields(section, LIGHT_FIELDS)
            sections.append(section)
        result['sections'] = sections
    
    # Legacy format (pre-1.18)
    if config.remove_light and 'Level' in result:
        level = dict(result['Level'])
        if 'Sections' in level:
            sections = []
            for section in level['Sections']:
                if isinstance(section, dict):
                    section = remove_fields(section, LIGHT_FIELDS)
                sections.append(section)
            level['Sections'] = sections
        result['Level'] = level
    
    return result


def get_canonical_bytes(name: str, chunk_data: Dict[str, Any],
                        config: Optional[CanonicalConfig] = None) -> bytes:
    """
    Get canonical byte representation of chunk for hashing.
    
    Args:
        name: NBT root tag name
        chunk_data: Parsed chunk NBT compound
        config: Canonicalization options
    
    Returns:
        Canonical bytes suitable for hashing
    """
    canonical = canonicalize_chunk(chunk_data, config)
    return serialize_nbt_canonical(name, canonical)


# =============================================================================
# Block Palette Decoding (Phase 5 optional feature)
# =============================================================================

@dataclass
class BlockState:
    """Represents a Minecraft block state."""
    name: str  # e.g., "minecraft:stone"
    properties: Dict[str, str]  # e.g., {"facing": "north"}
    
    def __str__(self) -> str:
        if not self.properties:
            return self.name
        props = ",".join(f"{k}={v}" for k, v in sorted(self.properties.items()))
        return f"{self.name}[{props}]"
    
    def __hash__(self) -> int:
        return hash((self.name, tuple(sorted(self.properties.items()))))
    
    def __eq__(self, other: object) -> bool:
        if not isinstance(other, BlockState):
            return False
        return self.name == other.name and self.properties == other.properties


@dataclass
class LegacyBlockData:
    """
    Pre-1.13 block data using numeric IDs.
    
    Block ID = Blocks[i] + (Add[i] << 8) if Add exists
    Block metadata = Data[i] (nibble array)
    """
    blocks: List[int]  # 4096 block IDs (0-4095)
    data: List[int]    # 4096 metadata values (0-15)


@dataclass
class ChunkSection:
    """
    Decoded chunk section (16x16x16 blocks).
    
    Modern format (1.18+): Y range varies, sections identified by Y value
    Legacy format (1.13-1.17): Y is section index, palette-based
    Pre-1.13 format: Numeric block IDs, no palette
    """
    y: int
    palette: List[BlockState]
    block_states: Optional[List[int]] = None  # 4096 palette indices if decoded
    biomes: Optional[Any] = None
    legacy_blocks: Optional[LegacyBlockData] = None  # Pre-1.13 numeric format
    format_version: str = "modern"  # "modern", "legacy_palette", "legacy_numeric"


def parse_block_state(data: Dict[str, Any]) -> BlockState:
    """Parse a block state from palette NBT."""
    name = data.get('Name', 'minecraft:air')
    properties = {}
    if 'Properties' in data:
        properties = {k: str(v) for k, v in data['Properties'].items()}
    return BlockState(name, properties)


def unpack_long_array(longs: List[int], bits_per_entry: int, count: int) -> List[int]:
    """
    Unpack a packed long array into individual values.
    
    Minecraft packs multiple block state indices into 64-bit longs.
    The packing changed in 1.16 - this handles the modern format where
    entries don't span long boundaries.
    
    Args:
        longs: List of packed 64-bit integers
        bits_per_entry: Bits used per block state index
        count: Number of entries to unpack (usually 4096)
    
    Returns:
        List of unpacked values
    """
    if bits_per_entry == 0:
        return [0] * count
    
    entries_per_long = 64 // bits_per_entry
    mask = (1 << bits_per_entry) - 1
    
    result = []
    for long_val in longs:
        # Handle signed to unsigned conversion
        if long_val < 0:
            long_val = long_val + (1 << 64)
        
        for i in range(entries_per_long):
            if len(result) >= count:
                break
            value = (long_val >> (i * bits_per_entry)) & mask
            result.append(value)
        
        if len(result) >= count:
            break
    
    return result[:count]


def decode_section_blocks(section: Dict[str, Any]) -> Optional[ChunkSection]:
    """
    Decode block data from a chunk section.
    
    Handles both modern (1.18+) and legacy formats.
    
    Args:
        section: Section NBT compound
    
    Returns:
        ChunkSection with decoded palette and optionally block states
    """
    y = section.get('Y', 0)
    
    # Modern format (1.18+): block_states compound
    if 'block_states' in section:
        block_states_data = section['block_states']
        
        # Parse palette
        palette_data = block_states_data.get('palette', [])
        palette = [parse_block_state(p) for p in palette_data]
        
        # Decode block state array if present
        block_indices = None
        if 'data' in block_states_data and palette:
            data = block_states_data['data']
            if isinstance(data, LongArray):
                longs = data.data
            else:
                longs = data
            
            if longs:
                bits = max(4, math.ceil(math.log2(len(palette)))) if len(palette) > 1 else 0
                block_indices = unpack_long_array(longs, bits, 4096)
        
        return ChunkSection(y=y, palette=palette, block_states=block_indices, format_version="modern")
    
    # Legacy format (1.13-1.17): Palette and BlockStates at section level
    if 'Palette' in section:
        palette_data = section.get('Palette', [])
        palette = [parse_block_state(p) for p in palette_data]
        
        block_indices = None
        if 'BlockStates' in section and palette:
            data = section['BlockStates']
            if isinstance(data, LongArray):
                longs = data.data
            else:
                longs = data
            
            if longs:
                bits = max(4, math.ceil(math.log2(len(palette)))) if len(palette) > 1 else 4
                block_indices = unpack_long_array(longs, bits, 4096)
        
        return ChunkSection(y=y, palette=palette, block_states=block_indices, format_version="legacy_palette")
    
    # Very old format (pre-1.13): Blocks and Data arrays
    # These use numeric block IDs, not palette
    if 'Blocks' in section:
        blocks_array = section['Blocks']
        if isinstance(blocks_array, ByteArray):
            blocks_bytes = blocks_array.data
        else:
            blocks_bytes = bytes(blocks_array)
        
        # Base block IDs (0-255)
        block_ids = list(blocks_bytes)
        
        # Add array extends block IDs to 0-4095 (nibble array)
        if 'Add' in section:
            add_array = section['Add']
            if isinstance(add_array, ByteArray):
                add_bytes = add_array.data
            else:
                add_bytes = bytes(add_array)
            
            # Unpack nibbles from Add array
            for i in range(min(len(add_bytes), 2048)):
                byte = add_bytes[i]
                low_nibble = byte & 0x0F
                high_nibble = (byte >> 4) & 0x0F
                idx1 = i * 2
                idx2 = i * 2 + 1
                if idx1 < len(block_ids):
                    block_ids[idx1] += low_nibble << 8
                if idx2 < len(block_ids):
                    block_ids[idx2] += high_nibble << 8
        
        # Data array contains block metadata (nibble array)
        metadata = [0] * 4096
        if 'Data' in section:
            data_array = section['Data']
            if isinstance(data_array, ByteArray):
                data_bytes = data_array.data
            else:
                data_bytes = bytes(data_array)
            
            for i in range(min(len(data_bytes), 2048)):
                byte = data_bytes[i]
                low_nibble = byte & 0x0F
                high_nibble = (byte >> 4) & 0x0F
                idx1 = i * 2
                idx2 = i * 2 + 1
                if idx1 < 4096:
                    metadata[idx1] = low_nibble
                if idx2 < 4096:
                    metadata[idx2] = high_nibble
        
        legacy_data = LegacyBlockData(blocks=block_ids, data=metadata)
        return ChunkSection(
            y=y, 
            palette=[], 
            block_states=None,
            legacy_blocks=legacy_data,
            format_version="legacy_numeric"
        )
    
    return None


def decode_chunk_blocks(chunk_data: Dict[str, Any]) -> List[ChunkSection]:
    """
    Decode all block sections from a chunk.
    
    Args:
        chunk_data: Parsed chunk NBT
    
    Returns:
        List of decoded ChunkSections
    """
    sections = []
    
    # Modern format (1.18+)
    if 'sections' in chunk_data:
        for section in chunk_data['sections']:
            if isinstance(section, dict):
                decoded = decode_section_blocks(section)
                if decoded and (decoded.palette or decoded.legacy_blocks):
                    sections.append(decoded)
    
    # Legacy format with Level compound
    elif 'Level' in chunk_data:
        level = chunk_data['Level']
        if 'Sections' in level:
            for section in level['Sections']:
                if isinstance(section, dict):
                    decoded = decode_section_blocks(section)
                    if decoded and (decoded.palette or decoded.legacy_blocks):
                        sections.append(decoded)
    
    return sections


def get_chunk_block_palette(chunk_data: Dict[str, Any]) -> Set[BlockState]:
    """
    Get the set of all unique block states in a chunk.
    
    Args:
        chunk_data: Parsed chunk NBT
    
    Returns:
        Set of BlockState objects
    """
    sections = decode_chunk_blocks(chunk_data)
    palette = set()
    for section in sections:
        palette.update(section.palette)
    return palette


def normalize_palette(sections: List[ChunkSection]) -> List[ChunkSection]:
    """
    Normalize block palettes for canonical representation.
    
    Sorts palette entries and remaps block indices accordingly.
    This ensures identical chunks hash the same regardless of
    palette ordering differences.
    
    Args:
        sections: List of decoded sections
    
    Returns:
        Sections with normalized palettes
    """
    normalized = []
    
    for section in sections:
        if not section.palette or not section.block_states:
            normalized.append(section)
            continue
        
        # Sort palette by canonical string representation
        sorted_palette = sorted(section.palette, key=str)
        
        # Build old->new index mapping
        old_to_new = {
            section.palette.index(state): i 
            for i, state in enumerate(sorted_palette)
        }
        
        # Remap block indices
        new_indices = [old_to_new.get(idx, 0) for idx in section.block_states]
        
        normalized.append(ChunkSection(
            y=section.y,
            palette=sorted_palette,
            block_states=new_indices,
            biomes=section.biomes
        ))
    
    return normalized


# =============================================================================
# Block Encoding (Phase 6 feature for chunk diffs)
# =============================================================================

def pack_long_array(values: List[int], bits_per_entry: int) -> List[int]:
    """
    Pack a list of values into a packed long array.
    
    Uses the modern format (1.16+) where entries don't span long boundaries.
    
    Args:
        values: List of values to pack (usually 4096 for blocks)
        bits_per_entry: Bits to use per value
    
    Returns:
        List of packed 64-bit signed integers
    """
    if bits_per_entry == 0:
        return []
    
    entries_per_long = 64 // bits_per_entry
    mask = (1 << bits_per_entry) - 1
    
    longs = []
    current_long = 0
    entries_in_current = 0
    
    for value in values:
        value = value & mask  # Ensure value fits in bits
        current_long |= (value << (entries_in_current * bits_per_entry))
        entries_in_current += 1
        
        if entries_in_current >= entries_per_long:
            # Convert to signed if needed
            if current_long >= (1 << 63):
                current_long -= (1 << 64)
            longs.append(current_long)
            current_long = 0
            entries_in_current = 0
    
    # Handle remaining entries
    if entries_in_current > 0:
        if current_long >= (1 << 63):
            current_long -= (1 << 64)
        longs.append(current_long)
    
    return longs


def encode_section_blocks_modern(section: ChunkSection) -> Dict[str, Any]:
    """
    Encode a ChunkSection back to modern NBT format (1.18+).
    
    Args:
        section: Decoded chunk section
    
    Returns:
        NBT compound for block_states
    """
    result = {}
    
    # Build palette NBT
    palette_nbt = []
    for block in section.palette:
        entry = {'Name': block.name}
        if block.properties:
            entry['Properties'] = dict(block.properties)
        palette_nbt.append(entry)
    
    result['palette'] = palette_nbt
    
    # Encode block states if present
    if section.block_states and len(section.palette) > 1:
        bits = max(4, math.ceil(math.log2(len(section.palette))))
        packed = pack_long_array(section.block_states, bits)
        result['data'] = LongArray(packed)
    
    return result


def encode_section_blocks_legacy_palette(section: ChunkSection) -> Tuple[List[Dict], LongArray]:
    """
    Encode a ChunkSection back to legacy palette format (1.13-1.17).
    
    Args:
        section: Decoded chunk section
    
    Returns:
        Tuple of (Palette list, BlockStates LongArray)
    """
    # Build palette NBT
    palette_nbt = []
    for block in section.palette:
        entry = {'Name': block.name}
        if block.properties:
            entry['Properties'] = dict(block.properties)
        palette_nbt.append(entry)
    
    # Encode block states
    block_states = None
    if section.block_states and len(section.palette) > 1:
        bits = max(4, math.ceil(math.log2(len(section.palette))))
        packed = pack_long_array(section.block_states, bits)
        block_states = LongArray(packed)
    
    return palette_nbt, block_states


def encode_section_blocks_legacy_numeric(section: ChunkSection) -> Tuple[ByteArray, Optional[ByteArray], ByteArray]:
    """
    Encode a ChunkSection back to pre-1.13 numeric format.
    
    Args:
        section: Decoded chunk section with legacy_blocks
    
    Returns:
        Tuple of (Blocks ByteArray, Add ByteArray or None, Data ByteArray)
    """
    if not section.legacy_blocks:
        raise ValueError("Section has no legacy block data")
    
    legacy = section.legacy_blocks
    
    # Encode Blocks array (low 8 bits of block ID)
    blocks_bytes = bytes([bid & 0xFF for bid in legacy.blocks])
    
    # Check if we need Add array (block IDs > 255)
    needs_add = any(bid > 255 for bid in legacy.blocks)
    add_bytes = None
    
    if needs_add:
        # Encode Add array (high 4 bits of block ID, packed as nibbles)
        add_data = bytearray(2048)
        for i in range(0, 4096, 2):
            high1 = (legacy.blocks[i] >> 8) & 0x0F if i < len(legacy.blocks) else 0
            high2 = (legacy.blocks[i+1] >> 8) & 0x0F if i+1 < len(legacy.blocks) else 0
            add_data[i // 2] = high1 | (high2 << 4)
        add_bytes = ByteArray(bytes(add_data))
    
    # Encode Data array (block metadata, packed as nibbles)
    data_bytes = bytearray(2048)
    for i in range(0, 4096, 2):
        meta1 = legacy.data[i] & 0x0F if i < len(legacy.data) else 0
        meta2 = legacy.data[i+1] & 0x0F if i+1 < len(legacy.data) else 0
        data_bytes[i // 2] = meta1 | (meta2 << 4)
    
    return ByteArray(blocks_bytes), add_bytes, ByteArray(bytes(data_bytes))


def encode_chunk_sections(sections: List[ChunkSection], 
                          original_chunk: Dict[str, Any]) -> Dict[str, Any]:
    """
    Encode decoded sections back into chunk NBT format.
    
    This modifies a copy of the original chunk NBT with updated block data.
    
    Args:
        sections: List of decoded (and possibly modified) ChunkSections
        original_chunk: Original chunk NBT to use as template
    
    Returns:
        Modified chunk NBT with encoded block data
    """
    import copy
    result = copy.deepcopy(original_chunk)
    
    # Build section lookup by Y coordinate
    section_map = {s.y: s for s in sections}
    
    # Modern format (1.18+)
    if 'sections' in result:
        for i, section_nbt in enumerate(result['sections']):
            if isinstance(section_nbt, dict):
                y = section_nbt.get('Y', 0)
                if y in section_map:
                    decoded = section_map[y]
                    if decoded.format_version == "modern" and decoded.palette:
                        section_nbt['block_states'] = encode_section_blocks_modern(decoded)
    
    # Legacy format with Level compound
    elif 'Level' in result:
        level = result['Level']
        if 'Sections' in level:
            for i, section_nbt in enumerate(level['Sections']):
                if isinstance(section_nbt, dict):
                    y = section_nbt.get('Y', 0)
                    if y in section_map:
                        decoded = section_map[y]
                        
                        if decoded.format_version == "legacy_palette" and decoded.palette:
                            palette, block_states = encode_section_blocks_legacy_palette(decoded)
                            section_nbt['Palette'] = palette
                            if block_states:
                                section_nbt['BlockStates'] = block_states
                        
                        elif decoded.format_version == "legacy_numeric" and decoded.legacy_blocks:
                            blocks, add, data = encode_section_blocks_legacy_numeric(decoded)
                            section_nbt['Blocks'] = blocks
                            if add:
                                section_nbt['Add'] = add
                            section_nbt['Data'] = data
    
    return result
