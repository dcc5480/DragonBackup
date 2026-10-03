"""
Chunk normalization for improved deduplication.

Removes volatile fields that change frequently but don't affect gameplay,
allowing chunks to deduplicate even after minor world updates.

Profiles:
- strict: No changes, bit-perfect backups
- standard: Remove InhabitedTime, LastUpdate
- aggressive: Also remove light data, heightmaps
"""

import io
import gzip
import zlib
from enum import Enum
from typing import Any, Dict, List, Optional, Set, Tuple

try:
    import lz4.block as lz4_block
    HAS_LZ4 = True
except ImportError:
    HAS_LZ4 = False

from .nbt import parse_nbt, serialize_nbt
from .region import CompressionType


# Available compression methods for storage
COMPRESSION_CHOICES = ['original', 'zlib', 'gzip', 'none']


class NormalizeProfile(Enum):
    """Normalization aggressiveness levels."""
    STRICT = "strict"      # No changes - bit-perfect
    STANDARD = "standard"  # Remove InhabitedTime, LastUpdate
    AGGRESSIVE = "aggressive"  # Also remove lighting, heightmaps


# Fields to remove at each level
STANDARD_REMOVE_FIELDS = {
    'InhabitedTime',
    'LastUpdate',
}

AGGRESSIVE_REMOVE_FIELDS = STANDARD_REMOVE_FIELDS | {
    'BlockLight',
    'SkyLight',
    'Heightmaps',
    'isLightOn',
    'LightPopulated',
    'HeightMap',  # Pre-1.13 field name
}

# Section-level fields to remove
SECTION_STANDARD_REMOVE = set()
SECTION_AGGRESSIVE_REMOVE = {
    'BlockLight',
    'SkyLight',
}


def _remove_fields(data: Dict[str, Any], fields: Set[str]) -> Dict[str, Any]:
    """Remove specified fields from a dictionary."""
    return {k: v for k, v in data.items() if k not in fields}


def normalize_chunk_nbt(
    nbt: Dict[str, Any],
    profile: NormalizeProfile
) -> Dict[str, Any]:
    """
    Normalize chunk NBT data according to profile.
    
    Args:
        nbt: Parsed chunk NBT data
        profile: Normalization profile to apply
        
    Returns:
        Normalized NBT data (new dict, original unchanged)
    """
    if profile == NormalizeProfile.STRICT:
        return nbt
    
    # Determine fields to remove
    if profile == NormalizeProfile.AGGRESSIVE:
        remove_fields = AGGRESSIVE_REMOVE_FIELDS
        section_remove = SECTION_AGGRESSIVE_REMOVE
    else:
        remove_fields = STANDARD_REMOVE_FIELDS
        section_remove = SECTION_STANDARD_REMOVE
    
    # Deep copy and modify
    result = {}
    for key, value in nbt.items():
        if key in remove_fields:
            continue
        
        if key == 'sections' and isinstance(value, list):
            # Normalize each section
            result[key] = [
                _remove_fields(section, section_remove) if isinstance(section, dict) else section
                for section in value
            ]
        elif key == 'Level' and isinstance(value, dict):
            # Pre-1.18 format has data nested in Level
            result[key] = normalize_chunk_nbt(value, profile)
        elif key == 'Sections' and isinstance(value, list):
            # Legacy section format
            result[key] = [
                _remove_fields(section, section_remove) if isinstance(section, dict) else section
                for section in value
            ]
        else:
            result[key] = value
    
    return result


def decompress_chunk(compressed_data: bytes, compression: CompressionType) -> bytes:
    """Decompress chunk data."""
    if compression == CompressionType.GZIP:
        return gzip.decompress(compressed_data)
    elif compression == CompressionType.ZLIB:
        return zlib.decompress(compressed_data)
    elif compression == CompressionType.UNCOMPRESSED:
        return compressed_data
    elif compression == CompressionType.LZ4:
        if not HAS_LZ4:
            raise ImportError("LZ4 support requires the 'lz4' package")
        return lz4_block.decompress(compressed_data)
    else:
        raise ValueError(f"Unknown compression type: {compression}")


def compress_chunk(data: bytes, compression: CompressionType) -> bytes:
    """Compress chunk data."""
    if compression == CompressionType.GZIP:
        return gzip.compress(data)
    elif compression == CompressionType.ZLIB:
        return zlib.compress(data)
    elif compression == CompressionType.UNCOMPRESSED:
        return data
    elif compression == CompressionType.LZ4:
        if not HAS_LZ4:
            raise ImportError("LZ4 support requires the 'lz4' package")
        return lz4_block.compress(data)
    else:
        raise ValueError(f"Unknown compression type: {compression}")


def normalize_chunk_blob(
    raw_blob: bytes,
    profile: NormalizeProfile,
    output_compression: Optional[CompressionType] = None
) -> bytes:
    """
    Normalize a raw chunk blob (with header) according to profile.
    
    Args:
        raw_blob: Raw chunk data (4-byte length + 1-byte compression + data)
        profile: Normalization profile
        output_compression: Override output compression (None = keep original)
        
    Returns:
        Normalized chunk blob with header
    """
    if profile == NormalizeProfile.STRICT and output_compression is None:
        return raw_blob
    
    # Parse header
    import struct
    if len(raw_blob) < 5:
        return raw_blob
    
    if raw_blob[4] & 0x80:  # an oversized chunk kept in its .mcc file: nothing to normalize here
        return raw_blob
    length = struct.unpack('>I', raw_blob[:4])[0]
    compression = CompressionType(raw_blob[4])
    compressed_data = raw_blob[5:4 + length]
    
    # Decompress
    try:
        decompressed = decompress_chunk(compressed_data, compression)
    except Exception:
        # Can't decompress, return as-is
        return raw_blob
    
    # Parse NBT
    try:
        name, nbt = parse_nbt(decompressed)
    except Exception:
        return raw_blob
    
    # Normalize
    normalized_nbt = normalize_chunk_nbt(nbt, profile)
    
    # Serialize
    serialized = serialize_nbt(name, normalized_nbt)
    
    # Compress with desired method
    out_compression = output_compression or compression
    compressed = compress_chunk(serialized, out_compression)
    
    # Rebuild blob with header
    new_length = len(compressed) + 1
    return struct.pack('>I', new_length) + bytes([out_compression.value]) + compressed


def get_profile_description(profile: NormalizeProfile) -> str:
    """Get human-readable description of profile."""
    if profile == NormalizeProfile.STRICT:
        return "strict (no changes, bit-perfect)"
    elif profile == NormalizeProfile.STANDARD:
        return "standard (removes InhabitedTime, LastUpdate)"
    elif profile == NormalizeProfile.AGGRESSIVE:
        return "aggressive (also removes lighting, heightmaps)"
    return str(profile)


def parse_compression_choice(choice: str) -> Optional[CompressionType]:
    """
    Parse compression choice string to CompressionType.
    
    Args:
        choice: 'original', 'zlib', 'gzip', 'none', or 'lz4'
        
    Returns:
        CompressionType or None for 'original' (keep as-is)
    """
    if choice == 'original':
        return None
    elif choice == 'zlib':
        return CompressionType.ZLIB
    elif choice == 'gzip':
        return CompressionType.GZIP
    elif choice == 'none':
        return CompressionType.UNCOMPRESSED
    elif choice == 'lz4':
        if not HAS_LZ4:
            raise ImportError("LZ4 support requires the 'lz4' package")
        return CompressionType.LZ4
    else:
        raise ValueError(f"Unknown compression choice: {choice}")
