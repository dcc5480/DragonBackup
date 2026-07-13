"""
Semantic validation of snapshots against original worlds.

This module provides functionality to verify that a snapshot can be
restored to a semantically equivalent state as the original world.
"""
import gzip
import os
import copy
import sys
from functools import lru_cache
from pathlib import Path
from typing import Callable, Dict, List, Tuple, Optional, Any

from .store_v2 import BackupStoreV2, store_key_to_path
from .snapshot_v2 import (
    load_snapshot_v2,
    _get_chunk_blob_v2,
    _resolve_file_diff,
    _get_region_manifest_metadata,
    _count_region_manifest_chunks,
    parse_chunk_manifest_ref,
    parse_file_manifest_ref,
)
from .region import RegionFile
from .nbt import parse_nbt, serialize_nbt_canonical
from .hashing import decompress_chunk_blob, hash_chunk_canonical, hash_bytes, hash_file
from .chunk_diff import canonicalize_chunk_level2, decode_block_states, decode_block_states_hashed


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
NBT_EXTENSIONS = {'.dat', '.dat_old', '.nbt', '.dat_mcr', '.schematic'}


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
    
    For NBT files: semantic comparison (parse and compare structure)
    For non-NBT files: bit-exact comparison
    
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
    """Validate NBT files with semantic comparison."""
    issues = []

    # Raw-identical file bytes are definitely equivalent and avoid parse/canonical work.
    if hash_bytes(orig_data) == hash_bytes(stored_data):
        return True, []
    
    # Try to parse original NBT (may be gzip compressed)
    try:
        orig_nbt = _parse_nbt_file(orig_data)
    except Exception as e:
        issues.append(f"Failed to parse original NBT: {e}")
        return False, issues
    
    # Try to parse stored NBT
    try:
        stored_nbt = _parse_nbt_file(stored_data)
    except Exception as e:
        issues.append(f"Failed to parse stored NBT: {e}")
        return False, issues
    
    # Compare by canonical serialization hash
    try:
        orig_canonical = serialize_nbt_canonical('', orig_nbt)
        stored_canonical = serialize_nbt_canonical('', stored_nbt)
        
        if hash_bytes(orig_canonical) == hash_bytes(stored_canonical):
            return True, []
        
        # Hashes differ - find differences
        diff_issues = _find_nbt_differences(orig_nbt, stored_nbt, '')
        issues.extend(diff_issues[:5])  # Limit to first 5 differences
        
    except Exception as e:
        issues.append(f"Comparison error: {e}")
    
    return False, issues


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


def compare_sections_semantic(orig_sections: List[Dict], rest_sections: List[Dict]) -> List[str]:
    """Compare sections semantically, focusing on block content."""
    issues = []
    
    # Build Y -> section maps
    orig_by_y = {s.get('Y', s.get('y')): s for s in orig_sections}
    rest_by_y = {s.get('Y', s.get('y')): s for s in rest_sections}
    
    all_ys = set(orig_by_y.keys()) | set(rest_by_y.keys())
    
    for y in sorted(all_ys):
        if y not in orig_by_y:
            issues.append(f"Section Y={y}: only in restored")
            continue
        if y not in rest_by_y:
            issues.append(f"Section Y={y}: only in original")
            continue
        
        orig_sect = orig_by_y[y]
        rest_sect = rest_by_y[y]
        
        # Compare block content semantically
        orig_blocks = _get_block_content(orig_sect)
        rest_blocks = _get_block_content(rest_sect)
        
        if orig_blocks is not None and rest_blocks is not None:
            if len(orig_blocks) != len(rest_blocks):
                issues.append(f"Section Y={y}: block count {len(orig_blocks)} vs {len(rest_blocks)}")
            else:
                mismatches = 0
                for i, (ob, rb) in enumerate(zip(orig_blocks, rest_blocks)):
                    if ob != rb:
                        mismatches += 1
                if mismatches > 0:
                    issues.append(f"Section Y={y}: {mismatches} block mismatches")
    
    return issues


def _get_block_content(section: Dict) -> Optional[List[int]]:
    """Extract decoded block content as hashes from a section.
    
    Uses decode_block_states_hashed for much faster comparison.
    Returns list of 64-bit hash integers instead of full block dicts.
    """
    # Try old format
    palette = section.get('Palette', section.get('palette', []))
    block_states = section.get('BlockStates')
    
    # Try new format
    if not block_states and 'block_states' in section:
        bs = section['block_states']
        if isinstance(bs, dict):
            palette = bs.get('palette', [])
            block_states = bs.get('data')
    
    if palette and block_states:
        try:
            # Use fast hashed version - returns LongArray of hashes
            hashes, _ = decode_block_states_hashed(palette, block_states)
            return hashes.data if hasattr(hashes, 'data') else list(hashes)
        except:
            return None
    
    return None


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


def validate_chunk(
    orig_blob: bytes,
    restored_blob: bytes
) -> Tuple[bool, List[str]]:
    """
    Validate that a restored chunk is semantically equivalent to the original.
    
    Uses a two-stage approach:
    1. Fast path: If blobs are bit-identical (via blake3), they are equivalent
    2. Slow path: Compare level 2 canonical hashes if blobs differ
    
    Uses caching to avoid redundant decompression/parsing.
    
    Returns (is_valid, list_of_issues).
    """
    issues = []
    
    try:
        # Ultra-fast path: bit-identical blobs are definitely equivalent
        # This avoids expensive level 2 canonicalization for unchanged chunks
        if hash_bytes(orig_blob) == hash_bytes(restored_blob):
            return True, []
        
        # Blobs differ - check if semantically equivalent via canonical hash
        orig_hash = hash_chunk_canonical(orig_blob, use_level2=True)
        rest_hash = hash_chunk_canonical(restored_blob, use_level2=True)
        
        if orig_hash == rest_hash:
            return True, []
        
        # Hashes differ - do detailed comparison to find out why
        # Use cached parsing to avoid redundant decompression
        orig_raw, orig_nbt = _get_or_parse_chunk(orig_blob)
        rest_raw, rest_nbt = _get_or_parse_chunk(restored_blob)
        
        if not orig_raw:
            return False, ["Could not decompress original chunk"]
        if not rest_raw:
            return False, ["Could not decompress restored chunk"]
        if not orig_nbt:
            return False, ["Could not parse original chunk NBT"]
        if not rest_nbt:
            return False, ["Could not parse restored chunk NBT"]
        
        # Get Level compound
        orig_level = orig_nbt.get('Level', orig_nbt)
        rest_level = rest_nbt.get('Level', rest_nbt)
        
        # Compare sections
        orig_sections = orig_level.get('Sections', orig_level.get('sections', []))
        rest_sections = rest_level.get('Sections', rest_level.get('sections', []))
        
        section_issues = compare_sections_semantic(orig_sections, rest_sections)
        issues.extend(section_issues)
        
        # Compare important non-block data
        orig_entities = orig_level.get('Entities', [])
        rest_entities = rest_level.get('Entities', [])
        if len(orig_entities) != len(rest_entities):
            issues.append(f"Entity count: {len(orig_entities)} vs {len(rest_entities)}")
        
        orig_tiles = orig_level.get('TileEntities', orig_level.get('block_entities', []))
        rest_tiles = rest_level.get('TileEntities', rest_level.get('block_entities', []))
        if len(orig_tiles) != len(rest_tiles):
            issues.append(f"TileEntity count: {len(orig_tiles)} vs {len(rest_tiles)}")
        
        if not issues:
            issues.append("Hash mismatch but no obvious differences found")
        
        return False, issues
        
    except Exception as e:
        return False, [f"Validation error: {str(e)}"]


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
    
    # Get normalization profile from manifest (kept for backwards-compat record-keeping)
    normalize_profile = manifest.get('normalize_profile', 'strict')
    
    result = {
        "version": version,
        "original_world": str(original_world),
        "normalize_profile": normalize_profile,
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
        try:
            # Find the original region file
            region_path = original_world / store_key_to_path(region_key)
            if not region_path.exists():
                if verbose:
                    print(f"  Warning: Region file not found: {region_path}")
                continue

            region_hash, region_size = _get_region_manifest_metadata(chunk_versions)
            if tag_tracker is None and region_hash is not None:
                try:
                    current_size = region_path.stat().st_size
                except OSError:
                    current_size = None

                if current_size == region_size and hash_file(region_path) == region_hash:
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

            # Skip empty region files
            if orig_rf.is_empty:
                if verbose:
                    print(f"  Warning: Empty region file: {region_path}")
                continue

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
                    # Chunk might have been deleted or not exist in original
                    # This is valid - chunk could be new in this snapshot
                    result["chunks_valid"] += 1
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

                # Validate using the snapshot's normalization profile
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
