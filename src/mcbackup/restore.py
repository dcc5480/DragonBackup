"""
World restoration from snapshots.

Rebuilds complete, playable Minecraft worlds from backup snapshots.
"""

import sys
from pathlib import Path
from typing import Dict, List, Optional, Set

from .store import BackupStore
from .snapshot import load_snapshot, resolve_snapshot_hashes
from .region import CompressionType
from .chunk_diff import deserialize_diff, apply_chunk_diff


def _restore_chunk_from_diff(store: BackupStore, target_hash: str, _depth: int = 0) -> Optional[bytes]:
    """
    Restore a chunk by applying its diff chain to the base chunk.
    
    Optimized to collect all diffs in the chain first, then apply them
    in a single pass with only one NBT parse/serialize cycle.
    
    Args:
        store: BackupStore instance
        target_hash: Hash of the target chunk (used to look up the diff)
        _depth: Recursion depth limit (to prevent infinite loops)
        
    Returns:
        Restored compressed chunk blob, or None if restoration fails
    """
    from .hashing import decompress_chunk_blob
    from .nbt import parse_nbt, serialize_nbt
    from .chunk_diff import apply_nbt_diff
    import gzip
    import zlib
    import struct
    
    # Collect all diffs in the chain (from target back to base chunk)
    diff_chain = []
    current_hash = target_hash
    
    for _ in range(_depth, 100):  # Limit chain depth
        diff_data = store.diffs.get(current_hash)
        if diff_data is None:
            return None
        
        try:
            diff = deserialize_diff(diff_data)
            diff_chain.append(diff)
            current_hash = diff.base_hash
            
            # Check if we've reached a full chunk
            if store.chunks.has(current_hash):
                break
            elif not store.diffs.has(current_hash):
                # Neither chunk nor diff - missing data
                return None
        except Exception:
            return None
    else:
        # Hit depth limit
        return None
    
    # Get the base chunk (full chunk at the root of the chain)
    base_blob = store.chunks.get(current_hash)
    if base_blob is None:
        return None
    
    try:
        # Single decompress and parse
        base_raw = decompress_chunk_blob(base_blob)
        if not base_raw:
            return None
        
        _, nbt_data = parse_nbt(base_raw, compressed=False)
        
        # Apply all diffs in order (oldest first = reversed chain)
        for diff in reversed(diff_chain):
            nbt_data = apply_nbt_diff(nbt_data, diff.operations)
        
        # Single serialize
        result_bytes = serialize_nbt('', nbt_data, compress=False)
        
        # Detect compression from original blob and recompress
        if len(base_blob) > 5:
            compression_type = base_blob[4]
        else:
            compression_type = 2  # Default to zlib
        
        if compression_type == 1:  # GZIP
            compressed = gzip.compress(result_bytes)
        elif compression_type == 2:  # ZLIB
            compressed = zlib.compress(result_bytes)
        elif compression_type == 3:  # Uncompressed
            compressed = result_bytes
        else:
            compressed = zlib.compress(result_bytes)
        
        # Build region-format blob: 4-byte length + 1-byte compression + data
        total_len = len(compressed) + 1
        blob = struct.pack('>I', total_len) + bytes([compression_type]) + compressed
        
        return blob
        
    except Exception:
        return None


class RegionFileWriter:
    """
    Writes chunks to a new region file.
    
    Region file format:
    - Location table: 4096 bytes (1024 entries × 4 bytes)
    - Timestamp table: 4096 bytes (1024 entries × 4 bytes)
    - Chunk data: Variable, in 4KB sectors
    """
    
    SECTOR_SIZE = 4096
    
    def __init__(self, output_path: Path):
        """
        Initialize region file writer.
        
        Args:
            output_path: Path for the output .mca file
        """
        self.output_path = Path(output_path)
        self.output_path.parent.mkdir(parents=True, exist_ok=True)
        
        # Location and timestamp tables (1024 entries each)
        self.locations = [0] * 1024  # (offset << 8) | sector_count
        self.timestamps = [0] * 1024
        
        # Chunk data buffer
        self.chunk_data = bytearray()
        self.next_sector = 2  # Sectors 0-1 are headers
    
    def _get_index(self, x: int, z: int) -> int:
        """Get table index for chunk coordinates."""
        return (x & 31) + (z & 31) * 32
    
    def add_chunk(self, x: int, z: int, compressed_blob: bytes, timestamp: int = 0) -> None:
        """
        Add a chunk to the region file.
        
        Args:
            x, z: Chunk coordinates within region (0-31)
            compressed_blob: Raw compressed chunk data (length + compression + data)
            timestamp: Unix timestamp for the chunk
        """
        index = self._get_index(x, z)
        
        # Calculate sectors needed
        blob_size = len(compressed_blob)
        sectors_needed = (blob_size + self.SECTOR_SIZE - 1) // self.SECTOR_SIZE
        
        if sectors_needed > 255:
            raise ValueError(f"Chunk too large: {blob_size} bytes ({sectors_needed} sectors)")
        
        # Pad to sector boundary
        padded_size = sectors_needed * self.SECTOR_SIZE
        padded_blob = compressed_blob + bytes(padded_size - blob_size)
        
        # Store location (offset in sectors, count of sectors)
        self.locations[index] = (self.next_sector << 8) | sectors_needed
        self.timestamps[index] = timestamp
        
        # Append chunk data
        self.chunk_data.extend(padded_blob)
        self.next_sector += sectors_needed
    
    def finalize(self) -> None:
        """Write the completed region file to disk."""
        with open(self.output_path, 'wb') as f:
            # Write location table
            for loc in self.locations:
                f.write(loc.to_bytes(4, 'big'))
            
            # Write timestamp table
            for ts in self.timestamps:
                f.write(ts.to_bytes(4, 'big'))
            
            # Write chunk data
            f.write(self.chunk_data)


def restore_snapshot(
    store: BackupStore,
    snapshot_id: str,
    output_path: Path,
    regions: Optional[List[str]] = None,
    verbose: bool = False
) -> bool:
    """
    Restore a world from a snapshot.
    
    Args:
        store: BackupStore instance
        snapshot_id: ID of snapshot to restore
        output_path: Output directory for restored world
        regions: Optional list of specific regions to restore (e.g., ["region/r.0.0.mca"])
        verbose: Print progress information
        
    Returns:
        True if restoration was successful
    """
    output_path = Path(output_path)
    
    # Load manifest and resolve any '=' references to base snapshots
    raw_manifest = load_snapshot(store, snapshot_id)
    manifest = resolve_snapshot_hashes(store, raw_manifest)
    
    if verbose:
        print(f"Restoring snapshot: {snapshot_id}", file=sys.stderr)
        if raw_manifest.get("base_snapshot"):
            print(f"Base snapshot: {raw_manifest['base_snapshot']}", file=sys.stderr)
        print(f"World: {manifest.get('world_name', 'unknown')}", file=sys.stderr)
        print(f"Minecraft version: {manifest.get('minecraft_version', 'unknown')}", file=sys.stderr)
        print(f"Output: {output_path}", file=sys.stderr)
    
    # Create output directory
    output_path.mkdir(parents=True, exist_ok=True)
    
    # Restore region files
    regions_to_restore = manifest.get("regions", {})
    if regions:
        # Filter to requested regions
        regions_to_restore = {k: v for k, v in regions_to_restore.items() if k in regions}
    
    chunks_restored = 0
    chunks_failed = 0
    
    for region_key, chunk_hashes in sorted(regions_to_restore.items()):
        if isinstance(chunk_hashes, dict) and "_error" in chunk_hashes:
            if verbose:
                print(f"  Skipping {region_key} (error in snapshot)", file=sys.stderr)
            continue
        
        region_path = output_path / region_key
        
        if verbose:
            print(f"  Restoring {region_key}...", file=sys.stderr, end="", flush=True)
        
        try:
            writer = RegionFileWriter(region_path)
            
            for coord, chunk_hash in chunk_hashes.items():
                if coord.startswith('_'):
                    continue
                    
                x, z = map(int, coord.split(','))
                
                # Check if this is a diff-based chunk (D: prefix)
                if chunk_hash.startswith('D:'):
                    actual_hash = chunk_hash[2:]
                    compressed_blob = _restore_chunk_from_diff(store, actual_hash)
                else:
                    # Retrieve chunk directly from store
                    compressed_blob = store.chunks.get(chunk_hash)
                
                if compressed_blob is None:
                    if verbose:
                        print(f" [missing chunk {coord}]", file=sys.stderr, end="")
                    chunks_failed += 1
                    continue
                
                writer.add_chunk(x, z, compressed_blob)
                chunks_restored += 1
            
            writer.finalize()
            
            if verbose:
                print(f" {len([c for c in chunk_hashes if not c.startswith('_')])} chunks", file=sys.stderr)
                
        except Exception as e:
            if verbose:
                print(f" ERROR: {e}", file=sys.stderr)
            chunks_failed += len(chunk_hashes)
    
    # Restore other files
    files_restored = 0
    files_failed = 0
    
    other_files = manifest.get("other_files", {})
    
    for file_key, file_hash in sorted(other_files.items()):
        if isinstance(file_hash, dict) and "_error" in file_hash:
            continue
            
        dest_path = output_path / file_key
        
        try:
            if store.files.copy_to(file_hash, dest_path):
                files_restored += 1
            else:
                if verbose:
                    print(f"  Missing file: {file_key}", file=sys.stderr)
                files_failed += 1
        except Exception as e:
            if verbose:
                print(f"  Failed to restore {file_key}: {e}", file=sys.stderr)
            files_failed += 1
    
    if verbose:
        print(file=sys.stderr)
        print(f"Restoration complete:", file=sys.stderr)
        print(f"  Chunks: {chunks_restored} restored, {chunks_failed} failed", file=sys.stderr)
        print(f"  Files: {files_restored} restored, {files_failed} failed", file=sys.stderr)
    
    return chunks_failed == 0 and files_failed == 0


def verify_snapshot(
    store: BackupStore,
    snapshot_id: str,
    verbose: bool = False
) -> Dict[str, any]:
    """
    Verify that all data referenced by a snapshot exists in the store.
    
    Args:
        store: BackupStore instance
        snapshot_id: ID of snapshot to verify
        verbose: Print progress information
        
    Returns:
        Verification results dictionary
    """
    manifest = load_snapshot(store, snapshot_id)
    
    result = {
        "snapshot_id": snapshot_id,
        "chunks_total": 0,
        "chunks_found": 0,
        "chunks_missing": [],
        "files_total": 0,
        "files_found": 0,
        "files_missing": [],
        "valid": True,
    }
    
    # Check chunks
    for region_key, chunk_hashes in manifest.get("regions", {}).items():
        if isinstance(chunk_hashes, dict):
            for coord, chunk_hash in chunk_hashes.items():
                if coord.startswith('_'):
                    continue
                result["chunks_total"] += 1
                if store.chunks.has(chunk_hash):
                    result["chunks_found"] += 1
                else:
                    result["chunks_missing"].append(f"{region_key}:{coord}")
                    result["valid"] = False
    
    # Check files
    for file_key, file_hash in manifest.get("other_files", {}).items():
        if isinstance(file_hash, dict):
            continue
        result["files_total"] += 1
        if store.files.has(file_hash):
            result["files_found"] += 1
        else:
            result["files_missing"].append(file_key)
            result["valid"] = False
    
    if verbose:
        print(f"Snapshot: {snapshot_id}", file=sys.stderr)
        print(f"  Chunks: {result['chunks_found']}/{result['chunks_total']}", file=sys.stderr)
        print(f"  Files: {result['files_found']}/{result['files_total']}", file=sys.stderr)
        print(f"  Valid: {result['valid']}", file=sys.stderr)
        
        if result["chunks_missing"]:
            print(f"  Missing chunks: {result['chunks_missing'][:5]}...", file=sys.stderr)
        if result["files_missing"]:
            print(f"  Missing files: {result['files_missing'][:5]}...", file=sys.stderr)
    
    return result
