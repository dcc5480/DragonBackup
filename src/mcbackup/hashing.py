"""
Content hashing for chunk deduplication.

Uses BLAKE3 for fast, secure hashing. Provides utilities for:
- Hashing raw chunk blobs
- Hashing canonical NBT representations
- Computing file hashes for non-region files
"""

import blake3
from pathlib import Path
from typing import Union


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
