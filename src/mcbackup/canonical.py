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
class ChunkSection:
    """
    Decoded chunk section (16x16x16 blocks).
    
    Modern format (1.18+): Y range varies, sections identified by Y value
    Legacy format (pre-1.18): Y is section index (0-15 for Y 0-255)
    """
    y: int
    palette: List[BlockState]
    block_states: Optional[List[int]] = None  # 4096 entries if decoded
    biomes: Optional[Any] = None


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
        
        return ChunkSection(y=y, palette=palette, block_states=block_indices)
    
    # Legacy format (pre-1.18): Palette and BlockStates at section level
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
        
        return ChunkSection(y=y, palette=palette, block_states=block_indices)
    
    # Very old format (pre-1.13): Blocks and Data arrays
    # These use numeric block IDs, not palette
    if 'Blocks' in section:
        # For now, just note that this is legacy format
        return ChunkSection(y=y, palette=[], block_states=None)
    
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
                if decoded and decoded.palette:
                    sections.append(decoded)
    
    # Legacy format with Level compound
    elif 'Level' in chunk_data:
        level = chunk_data['Level']
        if 'Sections' in level:
            for section in level['Sections']:
                if isinstance(section, dict):
                    decoded = decode_section_blocks(section)
                    if decoded:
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
