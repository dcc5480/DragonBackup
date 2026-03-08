"""
Semantic validation of snapshots against original worlds.

This module provides functionality to verify that a snapshot can be
restored to a semantically equivalent state as the original world.
"""
import os
import copy
from pathlib import Path
from typing import Dict, List, Tuple, Optional, Any

from .store_v2 import BackupStoreV2
from .snapshot_v2 import load_snapshot_v2, _get_chunk_blob_v2
from .region import RegionFile
from .nbt import parse_nbt
from .hashing import decompress_chunk_blob, hash_chunk_canonical
from .chunk_diff import canonicalize_chunk_level2, decode_block_states
from .normalize import NormalizeProfile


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


def _get_block_content(section: Dict) -> Optional[List[Dict]]:
    """Extract decoded block content from a section."""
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
            return decode_block_states(palette, block_states)
        except:
            return None
    
    return None


def validate_chunk(
    orig_blob: bytes,
    restored_blob: bytes,
    normalize_profile: str = 'aggressive'
) -> Tuple[bool, List[str]]:
    """
    Validate that a restored chunk is semantically equivalent to the original.
    
    Uses hash-based comparison with the given normalization profile for speed,
    then falls back to detailed comparison if hashes differ.
    
    Returns (is_valid, list_of_issues).
    """
    issues = []
    
    try:
        # Fast path: compare canonical hashes
        orig_hash = hash_chunk_canonical(orig_blob, normalize_profile, use_level2=True)
        rest_hash = hash_chunk_canonical(restored_blob, normalize_profile, use_level2=True)
        
        if orig_hash == rest_hash:
            return True, []
        
        # Hashes differ - do detailed comparison to find out why
        orig_raw = decompress_chunk_blob(orig_blob)
        rest_raw = decompress_chunk_blob(restored_blob)
        
        if not orig_raw:
            return False, ["Could not decompress original chunk"]
        if not rest_raw:
            return False, ["Could not decompress restored chunk"]
        
        _, orig_nbt = parse_nbt(orig_raw, compressed=False)
        _, rest_nbt = parse_nbt(rest_raw, compressed=False)
        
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
    max_errors: int = 10
) -> Dict[str, Any]:
    """
    Validate a V2 snapshot against the original world.
    
    Args:
        store: The backup store
        version: Snapshot version to validate
        original_world: Path to the original world directory
        verbose: Print detailed output
        max_errors: Maximum number of errors to report per category
    
    Returns:
        Dictionary with validation results
    """
    manifest = load_snapshot_v2(store, version)
    
    # Get normalization profile from manifest
    normalize_profile = manifest.get('normalize_profile', 'aggressive')
    
    result = {
        "version": version,
        "original_world": str(original_world),
        "normalize_profile": normalize_profile,
        "chunks_total": 0,
        "chunks_valid": 0,
        "chunks_invalid": 0,
        "chunk_errors": [],
        "files_total": 0,
        "files_valid": 0,
        "files_invalid": 0,
        "file_errors": [],
        "valid": True
    }
    
    region_dir = original_world / "region"
    if not region_dir.exists():
        result["valid"] = False
        result["chunk_errors"].append(f"Region directory not found: {region_dir}")
        return result
    
    # Validate chunks
    for region_key, chunk_versions in manifest.get("regions", {}).items():
        if not isinstance(chunk_versions, dict):
            continue
        
        # Find the original region file
        region_path = original_world / region_key
        if not region_path.exists():
            if verbose:
                print(f"  Warning: Region file not found: {region_path}")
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
            
            result["chunks_total"] += 1
            
            x, z = map(int, coord.split(','))
            
            # Parse chunk version from manifest (same as restore does)
            if isinstance(ver_info, int):
                chunk_version = ver_info
            elif isinstance(ver_info, str) and ver_info.startswith("D:"):
                chunk_version = int(ver_info[2:])
            else:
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
            is_valid, issues = validate_chunk(orig_blob, restored_blob, normalize_profile)
            
            if is_valid:
                result["chunks_valid"] += 1
            else:
                result["chunks_invalid"] += 1
                if len(result["chunk_errors"]) < max_errors:
                    result["chunk_errors"].append(f"{region_key}:{coord} - {'; '.join(issues[:3])}")
                result["valid"] = False
            
            if verbose and result["chunks_total"] % 1000 == 0:
                print(f"  Validated {result['chunks_total']} chunks...")
    
    # Validate other files (level.dat, etc.)
    for file_key, ver_info in manifest.get("other_files", {}).items():
        if isinstance(ver_info, dict):
            continue
        
        result["files_total"] += 1
        
        orig_file = original_world / file_key
        if not orig_file.exists():
            continue
        
        # Get file from store
        if isinstance(ver_info, int):
            file_version = ver_info
        elif isinstance(ver_info, str) and ver_info.startswith("D:"):
            file_version = int(ver_info[2:])
        else:
            continue
        
        stored_data = store.files.get(file_key, file_version)
        if stored_data is None:
            result["files_invalid"] += 1
            if len(result["file_errors"]) < max_errors:
                result["file_errors"].append(f"{file_key} - Not found in store")
            result["valid"] = False
            continue
        
        # For now, just check that the file exists and can be retrieved
        # Full semantic validation of files like level.dat would be more complex
        result["files_valid"] += 1
    
    return result
