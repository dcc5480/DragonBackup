"""
Semantic validation of snapshots against original worlds.

This module provides functionality to verify that a snapshot can be
restored to a semantically equivalent state as the original world.
"""
import gzip
import os
import copy
import struct
import sys
from functools import lru_cache
from pathlib import Path
from typing import Callable, Dict, List, Tuple, Optional, Any

from .store_v2 import BackupStoreV2, store_key_to_path
from .snapshot_v2 import (
    REGION_EXTERNAL_KEY,
    REGION_HEADER_SIZE,
    RegionChunkFinisher,
    load_snapshot_v2,
    _get_chunk_blob_v2,
    _resolve_file_diff,
    _get_region_manifest_metadata,
    _count_region_manifest_chunks,
    parse_chunk_manifest_ref,
    parse_file_manifest_ref,
)
from .region import RegionFile, external_chunk_path
from .large_files import iter_stored, same_as_file
from .nbt import parse_nbt, serialize_nbt_canonical
from .hashing import decompress_chunk_blob, hash_bytes, hash_file


# Cache for parsed chunk data during validation
# Key: hash of compressed blob, Value: (decompressed_bytes, parsed_nbt)
_chunk_parse_cache: Dict[bytes, Tuple[bytes, Dict]] = {}
_CACHE_MAX_SIZE = 256  # Limit cache size to avoid memory issues


def _get_cached_chunk_parse(blob: bytes) -> Tuple[Optional[bytes], Optional[Dict]]:
    """
    Get cached decompressed and parsed chunk data.
    
    Uses blob hash as key to avoid storing large blobs as keys.
    Returns (decompressed_bytes, parsed_nbt) or (None, None) if not cached.
    """
    blob_hash = hash_bytes(blob)
    if blob_hash in _chunk_parse_cache:
        return _chunk_parse_cache[blob_hash]
    return None, None


def _cache_chunk_parse(blob: bytes, raw: bytes, nbt: Dict) -> None:
    """Cache decompressed and parsed chunk data."""
    global _chunk_parse_cache
    
    # Simple size limit - clear half the cache if full
    if len(_chunk_parse_cache) >= _CACHE_MAX_SIZE:
        keys = list(_chunk_parse_cache.keys())
        for k in keys[:len(keys)//2]:
            del _chunk_parse_cache[k]
    
    blob_hash = hash_bytes(blob)
    _chunk_parse_cache[blob_hash] = (raw, nbt)


def clear_validation_cache() -> None:
    """Clear the validation cache. Call between validation runs."""
    global _chunk_parse_cache
    _chunk_parse_cache = {}


# File extensions that are NBT format (may be gzip compressed)
NBT_EXTENSIONS = {'.dat', '.dat_old', '.nbt', '.dat_mcr', '.schematic', '.mclevel'}


def is_nbt_data(data: bytes) -> bool:
    """Check if data is actually NBT format (content-based detection).
    
    NBT files start with either:
    - Gzip magic (1f 8b) for compressed NBT
    - Tag type 0x0a (compound) for uncompressed NBT
    
    Some .dat files (e.g., AE2 compass data) are raw binary, not NBT.
    """
    if not data or len(data) < 2:
        return False
    
    # Gzip compressed
    if data[0:2] == b'\x1f\x8b':
        return True
    
    # Uncompressed NBT starts with compound tag (0x0a)
    if data[0] == 0x0a:
        return True
    
    return False


def validate_file(
    file_key: str,
    orig_data: bytes,
    stored_data: bytes
) -> Tuple[bool, List[str]]:
    """
    Validate that stored file data matches the original.
    
    All files must match byte for byte; NBT files get a structural diagnostic
    when they do not.
    
    Uses content-based detection since some .dat files are not NBT format.
    
    Returns (is_valid, list_of_issues).
    """
    # Check if this is an NBT file by extension AND content
    file_path = Path(file_key)
    has_nbt_extension = file_path.suffix.lower() in NBT_EXTENSIONS
    has_nbt_content = is_nbt_data(orig_data)
    
    # Only treat as NBT if both extension and content match
    is_nbt = has_nbt_extension and has_nbt_content
    
    if is_nbt:
        return _validate_nbt_file(file_key, orig_data, stored_data)
    else:
        return _validate_binary_file(file_key, orig_data, stored_data)


def _validate_binary_file(
    file_key: str,
    orig_data: bytes,
    stored_data: bytes
) -> Tuple[bool, List[str]]:
    """Validate non-NBT files with bit-exact comparison."""
    if orig_data == stored_data:
        return True, []
    
    issues = []
    if len(orig_data) != len(stored_data):
        issues.append(f"Size mismatch: {len(orig_data)} vs {len(stored_data)}")
    else:
        # Find first difference
        for i, (a, b) in enumerate(zip(orig_data, stored_data)):
            if a != b:
                issues.append(f"First byte difference at offset {i}")
                break
    
    return False, issues


def _validate_nbt_file(
    file_key: str,
    orig_data: bytes,
    stored_data: bytes
) -> Tuple[bool, List[str]]:
    """Validate NBT files byte for byte (restores reproduce compression exactly)."""
    if orig_data == stored_data:
        return True, []
    from .nbt import decompress_nbt_container
    try:
        orig_raw, orig_container = decompress_nbt_container(orig_data)
        rest_raw, rest_container = decompress_nbt_container(stored_data)
    except Exception as e:
        return False, [f"Could not decompress: {e}"]
    if orig_raw == rest_raw:
        return False, [f"Same NBT but different compression ({orig_container} vs {rest_container})"]
    return False, _describe_nbt_difference(orig_raw, rest_raw)


def _parse_nbt_file(data: bytes) -> Dict:
    """Parse NBT data, handling gzip compression."""
    # Check for gzip magic bytes
    if data[:2] == b'\x1f\x8b':
        data = gzip.decompress(data)
    
    _, nbt = parse_nbt(data, compressed=False)
    return nbt


def _find_nbt_differences(orig: Any, stored: Any, path: str) -> List[str]:
    """Find differences between two NBT structures."""
    issues = []
    
    if type(orig) != type(stored):
        issues.append(f"{path}: type mismatch ({type(orig).__name__} vs {type(stored).__name__})")
        return issues
    
    if isinstance(orig, dict):
        orig_keys = set(orig.keys())
        stored_keys = set(stored.keys())
        
        for key in orig_keys - stored_keys:
            issues.append(f"{path}.{key}: missing in stored")
        for key in stored_keys - orig_keys:
            issues.append(f"{path}.{key}: extra in stored")
        
        for key in orig_keys & stored_keys:
            child_issues = _find_nbt_differences(orig[key], stored[key], f"{path}.{key}")
            issues.extend(child_issues)
            if len(issues) > 10:
                return issues  # Limit output
                
    elif isinstance(orig, list):
        if len(orig) != len(stored):
            issues.append(f"{path}: list length {len(orig)} vs {len(stored)}")
        else:
            for i, (o, s) in enumerate(zip(orig, stored)):
                child_issues = _find_nbt_differences(o, s, f"{path}[{i}]")
                issues.extend(child_issues)
                if len(issues) > 10:
                    return issues
                    
    elif orig != stored:
        issues.append(f"{path}: value {repr(orig)[:30]} vs {repr(stored)[:30]}")
    
    return issues


def _get_or_parse_chunk(blob: bytes) -> Tuple[Optional[bytes], Optional[Dict]]:
    """
    Get decompressed and parsed chunk data, using cache if available.
    
    Returns (raw_bytes, parsed_nbt) or (None, None) on error.
    """
    # Check cache first
    cached_raw, cached_nbt = _get_cached_chunk_parse(blob)
    if cached_raw is not None and cached_nbt is not None:
        return cached_raw, cached_nbt
    
    # Decompress and parse
    raw = decompress_chunk_blob(blob)
    if not raw:
        return None, None
    
    try:
        _, nbt = parse_nbt(raw, compressed=False)
        # Cache for potential reuse
        _cache_chunk_parse(blob, raw, nbt)
        return raw, nbt
    except Exception:
        return raw, None


def _describe_nbt_difference(orig_raw: bytes, rest_raw: bytes, limit: int = 3) -> List[str]:
    """Human-readable summary of how two uncompressed NBT payloads differ."""
    from .chunk_diff import compute_nbt_diff
    try:
        orig_name, orig_nbt = parse_nbt(orig_raw, compressed=False)
        rest_name, rest_nbt = parse_nbt(rest_raw, compressed=False)
    except Exception as e:
        return [f"NBT differs and could not be parsed: {e}"]
    issues = []
    if orig_name != rest_name:
        issues.append(f"root name {orig_name!r} vs {rest_name!r}")
    for path, op, _ in compute_nbt_diff(orig_nbt, rest_nbt)[:limit]:
        issues.append(f"{op.value} at {path or '<root>'}")
    return issues or [f"NBT bytes differ ({len(orig_raw)} vs {len(rest_raw)} bytes)"]


def validate_chunk(
    orig_blob: bytes,
    restored_blob: bytes
) -> Tuple[bool, List[str]]:
    """
    Validate that a restored chunk is byte-identical to the original.

    Restores are exact, so the only accepted difference is the compression layer:
    the uncompressed NBT must match byte for byte (tag types, key order, float bits).

    Returns (is_valid, list_of_issues).
    """
    if orig_blob == restored_blob:
        return True, []
    orig_raw = decompress_chunk_blob(orig_blob)
    rest_raw = decompress_chunk_blob(restored_blob)
    if orig_raw is None:
        return False, ["Could not decompress original chunk"]
    if rest_raw is None:
        return False, ["Could not decompress restored chunk"]
    if orig_raw == rest_raw:
        return True, []
    return False, _describe_nbt_difference(orig_raw, rest_raw)


def validate_snapshot_v2(
    store: BackupStoreV2,
    version: int,
    original_world: Path,
    verbose: bool = False,
    max_errors: int = 10,
    tag_tracker: Optional[Any] = None,
    on_region_processed: Optional[Callable[[], None]] = None,
    on_other_file_processed: Optional[Callable[[], None]] = None,
) -> Dict[str, Any]:
    """
    Validate a V2 snapshot against the original world.
    
    Args:
        store: The backup store
        version: Snapshot version to validate
        original_world: Path to the original world directory
        verbose: Print detailed output
        max_errors: Maximum number of errors to report per category
        tag_tracker: Optional TagTracker instance for collecting tag statistics
    
    Returns:
        Dictionary with validation results
    """
    # Clear cache at start of validation run
    clear_validation_cache()
    
    manifest = load_snapshot_v2(store, version)
    
    result = {
        "version": version,
        "original_world": str(original_world),
        "chunks_total": 0,
        "chunks_manifest_total": 0,
        "chunks_removed": 0,
        "chunks_valid": 0,
        "chunks_invalid": 0,
        "chunk_errors": [],
        "files_total": 0,
        "files_valid": 0,
        "files_invalid": 0,
        "file_errors": [],
        "nbt_files_total": 0,
        "nbt_files_valid": 0,
        "nbt_files_invalid": 0,
        "nbt_file_errors": [],
        "binary_files_total": 0,
        "binary_files_valid": 0,
        "binary_files_invalid": 0,
        "binary_file_errors": [],
        "valid": True
    }
    
    region_dir = original_world / "region"
    if not region_dir.exists():
        if verbose:
            print(f"  Warning: Region directory not found: {region_dir}", file=sys.stderr)
        # Don't fail validation - incomplete worlds can still be valuable
        # Other dimensions may still exist (DIM-1, DIM1, etc.)
    
    # Validate chunks
    for region_key, chunk_versions in manifest.get("regions", {}).items():
        if not isinstance(chunk_versions, dict):
            continue
        as_file = manifest.get("other_files", {}).get(region_key)
        if as_file is not None and not parse_file_manifest_ref(as_file)[2]:
            continue  # backed up as an ordinary file (too short or damaged); the entry only marks removed chunks
        if "_error" in chunk_versions:  # older snapshots left damaged region files out
            result["valid"] = False
            if len(result["chunk_errors"]) < max_errors:
                result["chunk_errors"].append(f"{region_key} - not backed up: {chunk_versions['_error']}")
            continue
        try:
            # Find the original region file
            region_path = original_world / store_key_to_path(region_key)
            # A region file too short to hold a chunk is backed up as an ordinary file; a
            # region entry for it (kept from before it shrank) only lists removed chunks.
            if not region_path.exists() or (not chunk_versions.get('_empty')
                                            and region_path.stat().st_size < REGION_HEADER_SIZE):
                live = [c for c, v in chunk_versions.items()
                        if not c.startswith('_') and not parse_chunk_manifest_ref(v)[2]]
                if live or chunk_versions.get('_empty'):
                    result["valid"] = False
                    result["chunks_invalid"] += len(live)
                    if len(result["chunk_errors"]) < max_errors:
                        result["chunk_errors"].append(f"{region_key} - region file missing from source")
                continue

            region_hash, region_size = _get_region_manifest_metadata(chunk_versions)
            if tag_tracker is None and region_hash is not None:
                try:
                    current_size = region_path.stat().st_size
                except OSError:
                    current_size = None

                # (Oversized chunks live in .mcc files the region file's hash does not cover.)
                if (current_size == region_size and hash_file(region_path) == region_hash
                        and REGION_EXTERNAL_KEY not in chunk_versions):
                    region_manifest_total = _count_region_manifest_chunks(chunk_versions)
                    region_removed = 0
                    for coord, ver_info in chunk_versions.items():
                        if coord.startswith('_'):
                            continue
                        _, _, is_removed, _, _ = parse_chunk_manifest_ref(ver_info)
                        if is_removed:
                            region_removed += 1

                    region_valid = region_manifest_total - region_removed
                    result["chunks_manifest_total"] += region_manifest_total
                    result["chunks_removed"] += region_removed
                    result["chunks_total"] += region_valid
                    result["chunks_valid"] += region_valid

                    if verbose:
                        print(f"  Region fast path validated {region_key}: {region_valid} chunks, {region_removed} removed")
                    continue

            orig_rf = RegionFile(region_path)
            finisher = RegionChunkFinisher(store, region_key, chunk_versions)

            # The region's timestamp table must match the stored one.
            ts_ref = chunk_versions.get('_ts')
            if isinstance(ts_ref, int):
                stored_table = store.region_timestamps.get(region_key, ts_ref)
                with open(region_path, 'rb') as fh:
                    fh.seek(4096)
                    source_table = fh.read(4096)
                if stored_table != source_table:
                    result["valid"] = False
                    result["region_errors"] = result.get("region_errors", [])
                    if len(result["region_errors"]) < max_errors:
                        result["region_errors"].append(f"{region_key} - timestamp table differs")

            # Every chunk in the source must be a live entry in the snapshot.
            for sx in range(32):
                for sz in range(32):
                    if not orig_rf.has_chunk(sx, sz):
                        continue
                    ref = chunk_versions.get(f"{sx},{sz}")
                    if (ref is None or parse_chunk_manifest_ref(ref)[2]) and orig_rf.get_chunk_raw(sx, sz):
                        result["chunks_total"] += 1
                        result["chunks_invalid"] += 1
                        result["valid"] = False
                        if len(result["chunk_errors"]) < max_errors:
                            result["chunk_errors"].append(f"{region_key}:{sx},{sz} - in source but not in snapshot")

            for coord, ver_info in chunk_versions.items():
                if coord.startswith('_'):
                    continue

                result["chunks_manifest_total"] += 1

                x, z = map(int, coord.split(','))

                # Parse chunk version from manifest (same as restore does)
                chunk_version, _, is_removed, _, _ = parse_chunk_manifest_ref(ver_info)
                if is_removed:
                    result["chunks_removed"] += 1
                    continue
                result["chunks_total"] += 1
                if chunk_version is None:
                    result["chunks_invalid"] += 1
                    if len(result["chunk_errors"]) < max_errors:
                        result["chunk_errors"].append(f"{region_key}:{coord} - Invalid version info: {ver_info}")
                    result["valid"] = False
                    continue

                # Get original chunk
                orig_result = orig_rf.get_chunk_raw(x, z)
                if not orig_result:
                    result["chunks_invalid"] += 1
                    result["valid"] = False
                    if len(result["chunk_errors"]) < max_errors:
                        result["chunk_errors"].append(f"{region_key}:{coord} - in snapshot but not in source")
                    continue

                orig_blob, _ = orig_result

                # Get restored chunk from store using the correct chunk version
                restored_blob = _get_chunk_blob_v2(store, region_key, x, z, chunk_version)
                if not restored_blob:
                    result["chunks_invalid"] += 1
                    if len(result["chunk_errors"]) < max_errors:
                        result["chunk_errors"].append(f"{region_key}:{coord} - Could not restore from store")
                    result["valid"] = False
                    continue

                # Compare what a restore writes: saved LastUpdate/InhabitedTime written back,
                # oversized chunks against their .mcc file.
                try:
                    restored_blob, mcc_data = finisher.finish(coord, restored_blob)
                except ValueError as e:
                    restored_blob, mcc_data, issues = None, None, [str(e)]
                if restored_blob is None:
                    is_valid = False
                elif mcc_data is not None:
                    mcc_path = external_chunk_path(region_path, x, z)
                    if not (orig_blob[4] & 0x80) or mcc_path is None or not mcc_path.is_file():
                        is_valid, issues = False, ["oversized chunk (.mcc file) in snapshot but not in source"]
                    else:
                        source = mcc_path.read_bytes()
                        is_valid, issues = validate_chunk(
                            struct.pack('>I', len(source) + 1) + bytes((orig_blob[4] & 0x7F,)) + source,
                            struct.pack('>I', len(mcc_data) + 1) + bytes((restored_blob[4] & 0x7F,)) + mcc_data)
                else:
                    is_valid, issues = validate_chunk(orig_blob, restored_blob)

                if is_valid:
                    result["chunks_valid"] += 1
                else:
                    result["chunks_invalid"] += 1
                    if len(result["chunk_errors"]) < max_errors:
                        result["chunk_errors"].append(f"{region_key}:{coord} - {'; '.join(issues[:3])}")
                    result["valid"] = False

                # Track chunk tags if tracker is enabled
                if tag_tracker:
                    try:
                        orig_raw = decompress_chunk_blob(orig_blob)
                        if orig_raw:
                            _, orig_nbt = parse_nbt(orig_raw, compressed=False)
                            tag_tracker.track_chunk(orig_nbt)
                    except Exception:
                        pass  # Ignore tracking errors

                if verbose and result["chunks_total"] % 1000 == 0:
                    print(f"  Validated {result['chunks_total']} chunks...")
        finally:
            if on_region_processed is not None:
                on_region_processed()
    
    # Validate other files (level.dat, etc.)
    for file_key, ver_info in manifest.get("other_files", {}).items():
        try:
            if isinstance(ver_info, dict) and '_error' in ver_info:
                continue

            orig_file = original_world / store_key_to_path(file_key)
            if not orig_file.exists():
                # File in manifest but not in original world - track these
                if "files_missing_in_original" not in result:
                    result["files_missing_in_original"] = []
                result["files_missing_in_original"].append(file_key)
                continue

            result["files_total"] += 1

            file_version, is_diff, is_removed, _, _, _ = parse_file_manifest_ref(ver_info)
            if is_removed:
                continue
            if file_version is None:
                # Unknown version format - skip without counting
                result["files_total"] -= 1
                continue

            if not is_diff and store.files.is_parts(file_key, file_version):
                # A large file: compared part by part, never read whole.
                try:
                    keys = store.files.get(file_key, file_version)
                    is_valid, issue = same_as_file(iter_stored(store.files, file_key, keys), orig_file), "content differs"
                except Exception as e:
                    is_valid, issue = False, str(e)
                result["binary_files_total"] += 1
                result["binary_files_valid" if is_valid else "binary_files_invalid"] += 1
                result["files_valid" if is_valid else "files_invalid"] += 1
                if not is_valid:
                    result["valid"] = False
                    for errors in (result["binary_file_errors"], result["file_errors"]):
                        if len(errors) < max_errors:
                            errors.append(f"{file_key} - {issue}")
                continue

            try:
                if is_diff:
                    # Resolve diff chain to get actual file data
                    stored_data = _resolve_file_diff(store, file_key, file_version)
                else:
                    stored_data = store.files.get(file_key, file_version)
            except Exception as e:
                result["files_invalid"] += 1
                if len(result["file_errors"]) < max_errors:
                    result["file_errors"].append(f"{file_key} - Error loading from store: {e}")
                result["valid"] = False
                # Still classify by extension so counts add up
                if Path(file_key).suffix.lower() in NBT_EXTENSIONS:
                    result["nbt_files_total"] += 1
                    result["nbt_files_invalid"] += 1
                else:
                    result["binary_files_total"] += 1
                    result["binary_files_invalid"] += 1
                continue

            if stored_data is None:
                result["files_invalid"] += 1
                if len(result["file_errors"]) < max_errors:
                    result["file_errors"].append(f"{file_key} - Not found in store")
                result["valid"] = False
                # Still classify by extension so counts add up
                if Path(file_key).suffix.lower() in NBT_EXTENSIONS:
                    result["nbt_files_total"] += 1
                    result["nbt_files_invalid"] += 1
                else:
                    result["binary_files_total"] += 1
                    result["binary_files_invalid"] += 1
                continue

            # Read original file
            try:
                with open(orig_file, 'rb') as f:
                    orig_data = f.read()
            except Exception as e:
                result["files_invalid"] += 1
                if len(result["file_errors"]) < max_errors:
                    result["file_errors"].append(f"{file_key} - Error reading original: {e}")
                result["valid"] = False
                # Still classify by extension so counts add up
                if Path(file_key).suffix.lower() in NBT_EXTENSIONS:
                    result["nbt_files_total"] += 1
                    result["nbt_files_invalid"] += 1
                else:
                    result["binary_files_total"] += 1
                    result["binary_files_invalid"] += 1
                continue

            # Validate based on file type (content-based detection)
            file_path = Path(file_key)
            has_nbt_extension = file_path.suffix.lower() in NBT_EXTENSIONS
            has_nbt_content = is_nbt_data(orig_data)
            is_nbt = has_nbt_extension and has_nbt_content
            is_valid, issues = validate_file(file_key, orig_data, stored_data)

            if is_nbt:
                result["nbt_files_total"] += 1
                if is_valid:
                    result["nbt_files_valid"] += 1
                else:
                    result["nbt_files_invalid"] += 1
                    if len(result["nbt_file_errors"]) < max_errors:
                        result["nbt_file_errors"].append(f"{file_key} - {'; '.join(issues[:3])}")
                    result["valid"] = False
            else:
                result["binary_files_total"] += 1
                if is_valid:
                    result["binary_files_valid"] += 1
                else:
                    result["binary_files_invalid"] += 1
                    if len(result["binary_file_errors"]) < max_errors:
                        result["binary_file_errors"].append(f"{file_key} - {'; '.join(issues[:3])}")
                    result["valid"] = False

            # Update combined totals
            if is_valid:
                result["files_valid"] += 1
            else:
                result["files_invalid"] += 1
                if len(result["file_errors"]) < max_errors:
                    result["file_errors"].append(f"{file_key} - {'; '.join(issues[:3])}")

            # Track file tags if tracker is enabled and it's an NBT file
            if tag_tracker and is_nbt:
                try:
                    orig_nbt = _parse_nbt_file(orig_data)
                    tag_tracker.track_file(orig_nbt)
                except Exception:
                    pass  # Ignore tracking errors
        finally:
            if on_other_file_processed is not None:
                on_other_file_processed()
    
    return result
