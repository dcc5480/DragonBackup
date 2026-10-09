from __future__ import annotations

"""
World restoration from version-based snapshots.

Rebuilds complete, playable Minecraft worlds from V2 backup snapshots.
"""

import os
import struct
import sys
import fnmatch
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional

from .store_v2 import BackupStoreV2, normalize_store_key, store_key_to_path, windows_refusal
from .region import external_chunk_path
from .large_files import stored_or_part_keys
from .snapshot_v2 import (
    RegionChunkFinisher,
    load_snapshot_v2,
    _get_chunk_blob_v2,
    _resolve_file_diff,
    iter_file_version,
    large_version_keys,
    parse_file_manifest_ref,
    parse_chunk_manifest_ref,
)


def _windows_refusal_for(key: str, entry, region: bool) -> Optional[str]:
    """windows_refusal for an entry this restore would write; a file deleted in this
    snapshot (or a region, not kept as an empty file, whose chunks all were) writes nothing,
    so its name is no problem."""
    if region:
        removed = isinstance(entry, dict) and not entry.get('_empty') and all(
            parse_chunk_manifest_ref(v)[2] for k, v in entry.items() if not k.startswith('_'))
    else:
        removed = parse_file_manifest_ref(entry)[2]
    return None if removed else windows_refusal(key)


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


def _restore_file_entry(
    store: BackupStoreV2,
    file_key: str,
    ver_info,
    dest_path: Path,
    *,
    verbose: bool,
) -> bool:
    file_version, is_diff, is_removed, _, _, file_mode = parse_file_manifest_ref(ver_info)
    if is_removed:
        return True
    if file_version is None:
        if verbose:
            print(f"  Invalid file version info: {file_key}", file=sys.stderr)
        return False

    try:
        if store.files.is_large_version(file_key, file_version):
            # Written as it is rebuilt; a mismatch with the recorded hash raises at the end.
            dest_path.parent.mkdir(parents=True, exist_ok=True)
            with open(dest_path, 'wb') as handle:
                for piece in iter_file_version(store, file_key, file_version):
                    handle.write(piece)
            _apply_restored_file_mode(dest_path, file_mode)
            return True
        if is_diff:
            file_data = _resolve_file_diff(store, file_key, file_version)
            if file_data is None:
                if verbose:
                    print(f"  Failed to resolve diff: {file_key}", file=sys.stderr)
                return False
            dest_path.parent.mkdir(parents=True, exist_ok=True)
            with open(dest_path, 'wb') as handle:
                handle.write(file_data)
            _apply_restored_file_mode(dest_path, file_mode)
            return True
        restored = store.files.copy_to(file_key, file_version, dest_path)
        if restored:
            _apply_restored_file_mode(dest_path, file_mode)
        return restored
    except Exception as e:
        if verbose:
            print(f"  Failed to restore {file_key}: {e}", file=sys.stderr)
        return False


def _apply_restored_file_mode(dest_path: Path, file_mode: int | None) -> None:
    if file_mode is None:
        return
    os.chmod(dest_path, file_mode)


def _file_key_matches_pattern(file_key: str, pattern: str) -> bool:
    file_key = normalize_store_key(file_key)
    pattern = normalize_store_key(pattern)
    normalized_pattern = pattern.rstrip('/')
    if file_key == normalized_pattern:
        return True
    if file_key.startswith(normalized_pattern + '/'):
        return True
    return fnmatch.fnmatch(file_key, pattern)


def restore_snapshot_v2(
    store: BackupStoreV2,
    version: int,
    output_path: Path,
    regions: Optional[List[str]] = None,
    verbose: bool = False,
    on_region_processed: Optional[Callable[[], None]] = None,
    on_other_file_processed: Optional[Callable[[], None]] = None,
    files: Optional[List[str]] = None,
) -> bool:
    """
    Restore a world from a V2 snapshot.
    
    Args:
        store: BackupStoreV2 instance
        version: Snapshot version number to restore
        output_path: Output directory for restored world
        regions: Optional list of specific regions to restore
        verbose: Print progress information
        files: If given, only these other files are restored (restore-files)
        
    Returns:
        True if restoration was successful
    """
    output_path = Path(output_path)
    
    manifest = load_snapshot_v2(store, version)
    chunk_range = manifest.get('chunk_range')
    if isinstance(chunk_range, dict):
        # Only the range is from this snapshot's time (Java engine chunk range backups).
        raise ValueError(
            f"Snapshot {version} is a chunk range backup of chunks {chunk_range.get('from')} to {chunk_range.get('to')} of "
            f"{chunk_range.get('region_dir')}; put those chunks back with restore-chunks (the rest of the world in it is "
            f"snapshot {chunk_range.get('base_snapshot')})")
    for key in list(manifest.get('regions', {})) + list(manifest.get('other_files', {})):
        store_key_to_path(key)  # refuses a path outside the output folder before anything is written
    
    if verbose:
        print(f"Restoring snapshot: version {version}", file=sys.stderr)
        print(f"World: {manifest.get('world_name', 'unknown')}", file=sys.stderr)
        print(f"Minecraft version: {manifest.get('minecraft_version', 'unknown')}", file=sys.stderr)
        print(f"Output: {output_path}", file=sys.stderr)
    
    output_path.mkdir(parents=True, exist_ok=True)
    
    regions_to_restore = manifest.get("regions", {})
    if regions:
        normalized_regions = {normalize_store_key(region) for region in regions}
        regions_to_restore = {k: v for k, v in regions_to_restore.items() if normalize_store_key(k) in normalized_regions}
    
    chunks_restored = 0
    chunks_failed = 0
    
    for region_key, chunk_versions in sorted(regions_to_restore.items()):
        if isinstance(chunk_versions, dict) and "_error" in chunk_versions:
            if verbose:
                print(f"  Skipping {region_key} (error in snapshot)", file=sys.stderr)
            if on_region_processed is not None:
                on_region_processed()
            continue
        
        refusal = _windows_refusal_for(region_key, chunk_versions, True)
        if refusal is not None:
            print(f"Error: region {refusal}", file=sys.stderr)
            chunks_failed += 1
            if on_region_processed is not None:
                on_region_processed()
            continue

        region_path = output_path / store_key_to_path(region_key)
        
        if verbose:
            print(f"  Restoring {region_key}...", file=sys.stderr, end="", flush=True)
        
        try:
            writer = RegionFileWriter(region_path)
            finisher = RegionChunkFinisher(store, region_key, chunk_versions)
            region_chunks_written = 0
            timestamps = None
            timestamps_ref = chunk_versions.get('_ts')
            if isinstance(timestamps_ref, int):
                table = store.region_timestamps.get(region_key, timestamps_ref)
                if table is not None:
                    timestamps = struct.unpack('>1024I', table)
            
            for coord, ver_info in chunk_versions.items():
                if coord.startswith('_'):
                    continue
                
                x, z = map(int, coord.split(','))
                
                # Parse version info
                chunk_version, _, is_removed, _, _ = parse_chunk_manifest_ref(ver_info)
                if is_removed:
                    continue
                if chunk_version is None:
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
                try:
                    compressed_blob, mcc_data = finisher.finish(coord, compressed_blob)
                except ValueError as e:
                    print(f"Error restoring chunk {region_key}:{coord} v{chunk_version}: {e}", file=sys.stderr)
                    chunks_failed += 1
                    continue
                if mcc_data is not None:
                    mcc_path = external_chunk_path(region_path, x, z)
                    mcc_path.parent.mkdir(parents=True, exist_ok=True)
                    mcc_path.write_bytes(mcc_data)
                
                writer.add_chunk(
                    x, z, compressed_blob,
                    timestamp=timestamps[(x & 31) + (z & 31) * 32] if timestamps else 0,
                )
                region_chunks_written += 1
                chunks_restored += 1

            if region_chunks_written == 0:
                if chunk_versions.get('_empty'):
                    # An empty region file existed in the world; recreate it exactly
                    # (zero bytes, or a header with its timestamp table).
                    region_path.parent.mkdir(parents=True, exist_ok=True)
                    if chunk_versions.get('_file_size') == 0:
                        region_path.write_bytes(b'')
                    else:
                        if timestamps:
                            writer.timestamps = list(timestamps)
                        writer.finalize()
                    if verbose:
                        print(" empty region file", file=sys.stderr)
                    continue
                # Only removed chunks remain (or path aliases from older manifests).
                if verbose:
                    print(" 0 live chunks (skipped file write)", file=sys.stderr)
                continue

            if timestamps:
                # Keep the whole table: Minecraft leaves timestamps behind for slots
                # whose chunk data it deleted (e.g. empty entity chunks in 1.17+).
                writer.timestamps = list(timestamps)
            writer.finalize()
            
            if verbose:
                count = len([c for c in chunk_versions if not c.startswith('_')])
                print(f" {count} chunks", file=sys.stderr)
                
        except Exception as e:
            if verbose:
                print(f" ERROR: {e}", file=sys.stderr)
            chunks_failed += len(chunk_versions)
        finally:
            if on_region_processed is not None:
                on_region_processed()
    
    # Restore other files
    files_restored = 0
    files_failed = 0
    
    other_files = manifest.get("other_files", {})
    if files is not None:
        other_files = {k: v for k, v in other_files.items() if k in set(files)}
    
    for file_key, ver_info in sorted(other_files.items()):
        if isinstance(ver_info, dict) and "_error" in ver_info:
            if on_other_file_processed is not None:
                on_other_file_processed()
            continue
        refusal = _windows_refusal_for(file_key, ver_info, False)
        if refusal is not None:
            print(f"Error: file {refusal}", file=sys.stderr)
            files_failed += 1
        else:
            dest_path = output_path / store_key_to_path(file_key)
            if _restore_file_entry(store, file_key, ver_info, dest_path, verbose=verbose):
                files_restored += 1
            else:
                files_failed += 1
        if on_other_file_processed is not None:
            on_other_file_processed()
    
    if verbose:
        print(file=sys.stderr)
        print(f"Restoration complete:", file=sys.stderr)
        print(f"  Chunks: {chunks_restored} restored, {chunks_failed} failed", file=sys.stderr)
        print(f"  Files: {files_restored} restored, {files_failed} failed", file=sys.stderr)
    
    return chunks_failed == 0 and files_failed == 0


def restore_selected_files_v2(
    store: BackupStoreV2,
    version: int,
    output_path: Path,
    patterns: List[str],
    verbose: bool = False,
) -> bool:
    output_path = Path(output_path)
    output_path.mkdir(parents=True, exist_ok=True)

    manifest = load_snapshot_v2(store, version)
    other_files = manifest.get("other_files", {})

    def matching(section: Dict[str, Any]) -> list[str]:
        matched: list[str] = []
        seen: set[str] = set()
        for pattern in patterns:
            for key, ver_info in sorted(section.items()):
                if isinstance(ver_info, dict) and "_error" in ver_info:
                    continue
                if key not in seen and _file_key_matches_pattern(key, pattern):
                    seen.add(key)
                    matched.append(key)
        return matched

    matched_regions = matching(manifest.get("regions", {}))
    matched_keys = matching(other_files)
    if not matched_regions and not matched_keys:
        if verbose:
            print("No files matched the requested restore patterns.", file=sys.stderr)
        return False

    restored = 0
    failed = 0
    # Region files (chunk-level storage) are rebuilt whole, like any other matched file.
    if matched_regions:
        if restore_snapshot_v2(store, version, output_path, regions=matched_regions, files=[]):
            restored += len(matched_regions)
        else:
            failed += 1
            restored += len(matched_regions) - 1
    for file_key in matched_keys:
        refusal = _windows_refusal_for(file_key, other_files[file_key], False)
        if refusal is not None:
            print(f"Error: file {refusal}", file=sys.stderr)
            failed += 1
            continue
        if _restore_file_entry(store, file_key, other_files[file_key], output_path / store_key_to_path(file_key), verbose=verbose):
            restored += 1
        else:
            failed += 1

    if verbose:
        print(f"Restored selected files: {restored} restored, {failed} failed", file=sys.stderr)

    return failed == 0


def verify_snapshot_v2(
    store: BackupStoreV2,
    version: int,
    verbose: bool = False,
    deep: bool = False,
    checked: Optional[set] = None,
) -> Dict[str, any]:
    """
    Verify that all data referenced by a V2 snapshot exists in the store.

    With deep=True, every referenced chunk and file version is rebuilt (following
    diff chains) and compared with the content hash recorded when it was backed up
    (full chunk versions: the hash of their stored compressed bytes).
    This needs no source world and detects corrupted or inconsistent store data.
    Versions written before content hashes existed are counted as 'unhashed'.
    Pass the same `checked` set across snapshots to rebuild each version only once.
    """
    from .hashing import decompress_chunk_blob
    from .snapshot_v2 import _get_chunk_blob_v2, _resolve_file_diff
    from .store_v2 import content_hash_bytes

    manifest = load_snapshot_v2(store, version)
    checked = checked if checked is not None else set()
    
    result = {
        "version": version,
        "chunks_total": 0,
        "chunks_found": 0,
        "chunks_missing": [],
        "files_total": 0,
        "files_found": 0,
        "files_missing": [],
        "deep": deep,
        "hash_checked": 0,
        "hash_unhashed": 0,
        "hash_mismatches": [],
        "valid": True,
    }

    def deep_check(kind, key, ver, rebuild, expected):
        ident = (kind, key, ver)
        if not deep or ident in checked:
            return
        checked.add(ident)
        if expected is None:
            result["hash_unhashed"] += 1
            return
        try:
            data = rebuild()
        except Exception:
            data = None
        result["hash_checked"] += 1
        if data is None or content_hash_bytes(data) != expected:
            result["hash_mismatches"].append(f"{key}:v{ver}")
            result["valid"] = False
    
    # Check chunks
    for region_key, chunk_versions in manifest.get("regions", {}).items():
        if isinstance(chunk_versions, dict):
            # Re-saved chunks' LastUpdate/InhabitedTime rows: present, intact, and listing them.
            finisher = RegionChunkFinisher(store, region_key, chunk_versions)
            for coord in finisher.volatile:
                try:
                    finisher.volatile_values(coord)
                except ValueError as e:
                    result["chunks_missing"].append(f"{region_key}:{coord}: {e}")
                    result["valid"] = False
            for coord, ver_info in chunk_versions.items():
                if coord.startswith('_'):
                    continue
                
                result["chunks_total"] += 1

                chunk_version, _, is_removed, _, _ = parse_chunk_manifest_ref(ver_info)
                if is_removed:
                    continue
                if chunk_version is None:
                    result["chunks_missing"].append(f"{region_key}:{coord}")
                    result["valid"] = False
                    continue
                
                x, z = map(int, coord.split(','))
                if store.chunks.has(region_key, x, z, chunk_version):
                    result["chunks_found"] += 1
                    content_hash, blob_hash = (store.chunks.get_hashes(region_key, x, z, chunk_version)
                                               if deep else (None, None))
                    if content_hash is None and blob_hash is not None:
                        # A full version is the region file's compressed bytes: check them directly.
                        deep_check(
                            'chunk', f"{region_key}:{coord}", chunk_version,
                            lambda: store.chunks.get_stored_bytes(region_key, x, z, chunk_version),
                            blob_hash,
                        )
                    else:
                        deep_check(
                            'chunk', f"{region_key}:{coord}", chunk_version,
                            lambda: decompress_chunk_blob(_get_chunk_blob_v2(store, region_key, x, z, chunk_version)),
                            content_hash,
                        )
                else:
                    result["chunks_missing"].append(f"{region_key}:{coord}:v{chunk_version}")
                    result["valid"] = False
    
    # Check files
    for file_key, ver_info in manifest.get("other_files", {}).items():
        if isinstance(ver_info, dict) and "_error" in ver_info:
            continue
        
        result["files_total"] += 1
        file_version, file_is_diff, is_removed, _, _, _ = parse_file_manifest_ref(ver_info)
        if is_removed:
            continue
        if file_version is None:
            result["files_missing"].append(file_key)
            result["valid"] = False
            continue
        if store.files.has(file_key, file_version):
            result["files_found"] += 1
            deep_check(
                'file', file_key, file_version,
                (lambda: large_version_keys(store, file_key, file_version))
                if file_is_diff and store.files.is_large_version(file_key, file_version)
                else (lambda: _resolve_file_diff(store, file_key, file_version)) if file_is_diff
                else (lambda: stored_or_part_keys(store.files, file_key, file_version)),
                store.files.get_content_hash(file_key, file_version) if deep else None,
            )
        else:
            result["files_missing"].append(f"{file_key}:v{file_version}")
            result["valid"] = False
    
    if verbose:
        print(f"Snapshot: version {version}", file=sys.stderr)
        print(f"  Chunks: {result['chunks_found']}/{result['chunks_total']}", file=sys.stderr)
        print(f"  Files: {result['files_found']}/{result['files_total']}", file=sys.stderr)
        if deep:
            print(f"  Content hashes: {result['hash_checked']} checked, "
                  f"{len(result['hash_mismatches'])} mismatched, {result['hash_unhashed']} without hash", file=sys.stderr)
        print(f"  Valid: {result['valid']}", file=sys.stderr)
        
        if result["chunks_missing"]:
            print(f"  Missing chunks: {result['chunks_missing'][:5]}...", file=sys.stderr)
        if result["files_missing"]:
            print(f"  Missing files: {result['files_missing'][:5]}...", file=sys.stderr)
        if result["hash_mismatches"]:
            print(f"  Corrupted versions: {result['hash_mismatches'][:5]}...", file=sys.stderr)
    
    return result
