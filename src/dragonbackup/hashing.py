"""
Content hashing for chunk deduplication.

Uses BLAKE3 for fast, secure hashing. Provides utilities for:
- Hashing raw chunk blobs
- Hashing canonical NBT representations
- Computing file hashes for non-region files
"""

from collections import OrderedDict
from pathlib import Path
from typing import Any, Optional, Tuple, Union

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
            from .lz4block import decompress as lz4block_decompress
            return lz4block_decompress(compressed_data)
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

