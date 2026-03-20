"""
World restoration from version-based snapshots.

Rebuilds complete, playable Minecraft worlds from V2 backup snapshots.
"""

import sys
from pathlib import Path
from typing import Dict, List, Optional

from .store_v2 import BackupStoreV2
from .snapshot_v2 import load_snapshot_v2, _get_chunk_blob_v2, _resolve_file_diff


class RegionFileWriter:
    """Writes chunks to a new region file."""
    
    SECTOR_SIZE = 4096
    
    def __init__(self, output_path: Path):
        self.output_path = Path(output_path)
        self.output_path.parent.mkdir(parents=True, exist_ok=True)
        
        self.locations = [0] * 1024
        self.timestamps = [0] * 1024
        self.chunk_data = bytearray()
        self.next_sector = 2
    
    def _get_index(self, x: int, z: int) -> int:
        return (x & 31) + (z & 31) * 32
    
    def add_chunk(self, x: int, z: int, compressed_blob: bytes, timestamp: int = 0) -> None:
        index = self._get_index(x, z)
        
        blob_size = len(compressed_blob)
        sectors_needed = (blob_size + self.SECTOR_SIZE - 1) // self.SECTOR_SIZE
        
        if sectors_needed > 255:
            raise ValueError(f"Chunk too large: {blob_size} bytes")
        
        padded_size = sectors_needed * self.SECTOR_SIZE
        padded_blob = compressed_blob + bytes(padded_size - blob_size)
        
        self.locations[index] = (self.next_sector << 8) | sectors_needed
        self.timestamps[index] = timestamp
        
        self.chunk_data.extend(padded_blob)
        self.next_sector += sectors_needed
    
    def finalize(self) -> None:
        with open(self.output_path, 'wb') as f:
            for loc in self.locations:
                f.write(loc.to_bytes(4, 'big'))
            for ts in self.timestamps:
                f.write(ts.to_bytes(4, 'big'))
            f.write(self.chunk_data)


def restore_snapshot_v2(
    store: BackupStoreV2,
    version: int,
    output_path: Path,
    regions: Optional[List[str]] = None,
    verbose: bool = False
) -> bool:
    """
    Restore a world from a V2 snapshot.
    
    Args:
        store: BackupStoreV2 instance
        version: Snapshot version number to restore
        output_path: Output directory for restored world
        regions: Optional list of specific regions to restore
        verbose: Print progress information
        
    Returns:
        True if restoration was successful
    """
    output_path = Path(output_path)
    
    manifest = load_snapshot_v2(store, version)
    
    if verbose:
        print(f"Restoring snapshot: version {version}", file=sys.stderr)
        print(f"World: {manifest.get('world_name', 'unknown')}", file=sys.stderr)
        print(f"Minecraft version: {manifest.get('minecraft_version', 'unknown')}", file=sys.stderr)
        print(f"Output: {output_path}", file=sys.stderr)
    
    output_path.mkdir(parents=True, exist_ok=True)
    
    regions_to_restore = manifest.get("regions", {})
    if regions:
        regions_to_restore = {k: v for k, v in regions_to_restore.items() if k in regions}
    
    chunks_restored = 0
    chunks_failed = 0
    
    for region_key, chunk_versions in sorted(regions_to_restore.items()):
        if isinstance(chunk_versions, dict) and "_error" in chunk_versions:
            if verbose:
                print(f"  Skipping {region_key} (error in snapshot)", file=sys.stderr)
            continue
        
        region_path = output_path / region_key
        
        if verbose:
            print(f"  Restoring {region_key}...", file=sys.stderr, end="", flush=True)
        
        try:
            writer = RegionFileWriter(region_path)
            
            for coord, ver_info in chunk_versions.items():
                if coord.startswith('_'):
                    continue
                
                x, z = map(int, coord.split(','))
                
                # Parse version info
                if isinstance(ver_info, int):
                    chunk_version = ver_info
                elif isinstance(ver_info, str):
                    if ver_info.startswith("D:"):
                        chunk_version = int(ver_info[2:])
                    elif ver_info.startswith("RD:") or ver_info.startswith("R:"):
                        # Chunk was removed in this snapshot - skip it
                        continue
                    else:
                        if verbose:
                            print(f" [invalid {coord}]", file=sys.stderr, end="")
                        chunks_failed += 1
                        continue
                else:
                    if verbose:
                        print(f" [invalid {coord}]", file=sys.stderr, end="")
                    chunks_failed += 1
                    continue
                
                # Get chunk blob (handles diff restoration)
                compressed_blob = _get_chunk_blob_v2(store, region_key, x, z, chunk_version)
                
                if compressed_blob is None:
                    if verbose:
                        print(f" [missing {coord}]", file=sys.stderr, end="")
                    chunks_failed += 1
                    continue
                
                writer.add_chunk(x, z, compressed_blob)
                chunks_restored += 1
            
            writer.finalize()
            
            if verbose:
                count = len([c for c in chunk_versions if not c.startswith('_')])
                print(f" {count} chunks", file=sys.stderr)
                
        except Exception as e:
            if verbose:
                print(f" ERROR: {e}", file=sys.stderr)
            chunks_failed += len(chunk_versions)
    
    # Restore other files
    files_restored = 0
    files_failed = 0
    
    other_files = manifest.get("other_files", {})
    
    for file_key, ver_info in sorted(other_files.items()):
        if isinstance(ver_info, dict) and "_error" in ver_info:
            continue
        
        # Parse version info - can be int, "D:version" for diffs, or "R:version"/"RD:version" for removed
        if isinstance(ver_info, int):
            file_version = ver_info
            is_diff = False
        elif isinstance(ver_info, str):
            if ver_info.startswith("D:"):
                file_version = int(ver_info[2:])
                is_diff = True
            elif ver_info.startswith("RD:") or ver_info.startswith("R:"):
                # File was removed in this snapshot - skip it
                continue
            else:
                if verbose:
                    print(f"  Invalid file version info: {file_key}", file=sys.stderr)
                files_failed += 1
                continue
        else:
            if verbose:
                print(f"  Invalid file version info: {file_key}", file=sys.stderr)
            files_failed += 1
            continue
        
        dest_path = output_path / file_key
        
        try:
            if is_diff:
                # Resolve file from diff chain
                file_data = _resolve_file_diff(store, file_key, file_version)
                if file_data:
                    dest_path.parent.mkdir(parents=True, exist_ok=True)
                    with open(dest_path, 'wb') as f:
                        f.write(file_data)
                    files_restored += 1
                else:
                    if verbose:
                        print(f"  Failed to resolve diff: {file_key}", file=sys.stderr)
                    files_failed += 1
            elif store.files.copy_to(file_key, file_version, dest_path):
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


def verify_snapshot_v2(
    store: BackupStoreV2,
    version: int,
    verbose: bool = False
) -> Dict[str, any]:
    """
    Verify that all data referenced by a V2 snapshot exists in the store.
    """
    manifest = load_snapshot_v2(store, version)
    
    result = {
        "version": version,
        "chunks_total": 0,
        "chunks_found": 0,
        "chunks_missing": [],
        "files_total": 0,
        "files_found": 0,
        "files_missing": [],
        "valid": True,
    }
    
    # Check chunks
    for region_key, chunk_versions in manifest.get("regions", {}).items():
        if isinstance(chunk_versions, dict):
            for coord, ver_info in chunk_versions.items():
                if coord.startswith('_'):
                    continue
                
                result["chunks_total"] += 1
                
                if isinstance(ver_info, int):
                    chunk_version = ver_info
                elif isinstance(ver_info, str) and ver_info.startswith("D:"):
                    chunk_version = int(ver_info[2:])
                else:
                    result["chunks_missing"].append(f"{region_key}:{coord}")
                    result["valid"] = False
                    continue
                
                x, z = map(int, coord.split(','))
                if store.chunks.has(region_key, x, z, chunk_version):
                    result["chunks_found"] += 1
                else:
                    result["chunks_missing"].append(f"{region_key}:{coord}:v{chunk_version}")
                    result["valid"] = False
    
    # Check files
    for file_key, ver_info in manifest.get("other_files", {}).items():
        if isinstance(ver_info, dict):
            continue
        
        result["files_total"] += 1
        
        if isinstance(ver_info, int):
            if store.files.has(file_key, ver_info):
                result["files_found"] += 1
            else:
                result["files_missing"].append(f"{file_key}:v{ver_info}")
                result["valid"] = False
    
    if verbose:
        print(f"Snapshot: version {version}", file=sys.stderr)
        print(f"  Chunks: {result['chunks_found']}/{result['chunks_total']}", file=sys.stderr)
        print(f"  Files: {result['files_found']}/{result['files_total']}", file=sys.stderr)
        print(f"  Valid: {result['valid']}", file=sys.stderr)
        
        if result["chunks_missing"]:
            print(f"  Missing chunks: {result['chunks_missing'][:5]}...", file=sys.stderr)
        if result["files_missing"]:
            print(f"  Missing files: {result['files_missing'][:5]}...", file=sys.stderr)
    
    return result
