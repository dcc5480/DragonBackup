"""
Content hashing for chunk deduplication.

Uses BLAKE3 for fast, secure hashing. Provides utilities for:
- Hashing raw chunk blobs
- Hashing canonical NBT representations
- Computing file hashes for non-region files
"""

from collections import OrderedDict
from pathlib import Path
from typing import Any, Dict, Optional, Tuple, Union

import blake3


_CHUNK_PARSE_CACHE_MAX_SIZE = 256
_chunk_parse_cache: "OrderedDict[str, Tuple[bytes, Any]]" = OrderedDict()


def hash_bytes(data: bytes) -> str:
    """
    Compute BLAKE3 hash of raw bytes.
    
    Returns:
        64-character hex string
    """
    return blake3.blake3(data).hexdigest()


def hash_file(path: Path) -> str:
    """
    Compute BLAKE3 hash of a file's contents.
    
    Args:
        path: Path to file
        
    Returns:
        64-character hex string
    """
    hasher = blake3.blake3()
    with open(path, 'rb') as f:
        # Read in chunks for large files
        while chunk := f.read(65536):
            hasher.update(chunk)
    return hasher.hexdigest()


def hash_chunk_blob(compressed_blob: bytes) -> str:
    """
    Hash a raw compressed chunk blob.
    
    This hashes the exact bytes stored in the region file,
    preserving compression-specific variations.
    
    Args:
        compressed_blob: Raw chunk data including length header
        
    Returns:
        64-character hex string
    """
    return hash_bytes(compressed_blob)


def hash_chunk_content(compressed_blob: bytes) -> str:
    """
    Hash the decompressed NBT content of a chunk (content-based hash).
    
    This hashes the decompressed NBT data, making the hash independent
    of the compression method used. Same content = same hash.
    
    Args:
        compressed_blob: Raw chunk data including length header
        
    Returns:
        64-character hex string
    """
    decompressed = decompress_chunk_blob(compressed_blob)
    if decompressed is None:
        return hash_bytes(compressed_blob)
    return hash_bytes(decompressed)


def decompress_chunk_blob(compressed_blob: bytes) -> Union[bytes, None]:
    """
    Decompress a chunk blob to raw NBT bytes.
    
    Args:
        compressed_blob: Raw chunk data including length header
        
    Returns:
        Decompressed NBT bytes, or None if decompression fails
    """
    import struct
    import gzip
    import zlib
    
    if len(compressed_blob) < 5:
        return None
    
    length = struct.unpack('>I', compressed_blob[:4])[0]
    compression_type = compressed_blob[4]
    compressed_data = compressed_blob[5:4 + length]
    
    try:
        if compression_type == 1:  # GZIP
            return gzip.decompress(compressed_data)
        elif compression_type == 2:  # ZLIB
            return zlib.decompress(compressed_data)
        elif compression_type == 3:  # Uncompressed
            return compressed_data
        elif compression_type == 4:  # LZ4
            try:
                import lz4.block as lz4_block
                return lz4_block.decompress(compressed_data)
            except ImportError:
                return None
        else:
            return None
    except Exception:
        return None


def get_cached_chunk_parse(compressed_blob: bytes) -> Tuple[Optional[bytes], Optional[Any]]:
    """Return cached raw bytes and parsed NBT for a chunk blob when available.

    The cache is intentionally small and process-local. It exists to share the
    decompress+parse work between canonical hashing and diff generation within a
    single backup or validation run.
    """
    from .nbt import parse_nbt

    blob_hash = hash_bytes(compressed_blob)
    cached = _chunk_parse_cache.get(blob_hash)
    if cached is not None:
        _chunk_parse_cache.move_to_end(blob_hash)
        return cached

    decompressed = decompress_chunk_blob(compressed_blob)
    if decompressed is None:
        return None, None

    try:
        _, nbt = parse_nbt(decompressed, compressed=False)
    except Exception:
        return decompressed, None

    _chunk_parse_cache[blob_hash] = (decompressed, nbt)
    if len(_chunk_parse_cache) > _CHUNK_PARSE_CACHE_MAX_SIZE:
        _chunk_parse_cache.popitem(last=False)

    return decompressed, nbt


def clear_chunk_parse_cache() -> None:
    """Clear the shared chunk parse cache."""
    _chunk_parse_cache.clear()


def hash_chunk_canonical(
    compressed_blob: bytes,
    use_level2: bool = False
) -> str:
    """
    Hash chunk using canonical NBT serialization.
    
    This produces consistent hashes for chunks that:
    - Have the same semantic content but different field ordering
    - Have different palette orderings (when use_level2 is True)
    
    Args:
        compressed_blob: Raw chunk data including length header
        use_level2: Whether to apply Level 2 canonicalization (decode blocks/biomes)
        
    Returns:
        64-character hex string
    """
    from .nbt import serialize_nbt_canonical

    decompressed, nbt = get_cached_chunk_parse(compressed_blob)
    if decompressed is None:
        return hash_bytes(compressed_blob)

    if nbt is None:
        # Fall back to content hash if parsing fails
        return hash_bytes(decompressed)

    # Apply Level 2 canonicalization if requested (decode blocks/biomes to global IDs)
    if use_level2:
        from .chunk_diff import canonicalize_chunk_level2_for_hash
        try:
            # Keep cached parsed NBT immutable by canonicalizing a section-only copy.
            nbt = canonicalize_chunk_level2_for_hash(nbt, deepcopy='shallow')
        except Exception:
            pass  # Continue with uncanonicalized if it fails

    # Serialize canonically (sorted keys) and hash
    try:
        canonical = serialize_nbt_canonical('', nbt)
        return hash_bytes(canonical)
    except Exception:
        # Fall back to content hash if serialization fails
        return hash_bytes(decompressed)


def get_store_path(hash_hex: str) -> str:
    """
    Convert hash to storage path with 2-character prefix directory.
    
    Example:
        "abc123def..." -> "ab/abc123def..."
    
    Args:
        hash_hex: 64-character hex hash
        
    Returns:
        Relative path string
    """
    return f"{hash_hex[:2]}/{hash_hex}"
