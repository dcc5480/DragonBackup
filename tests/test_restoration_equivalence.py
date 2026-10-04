#!/usr/bin/env python3
"""
Test semantic equivalence of restored chunks vs original chunks.
Uses the Test-1_14_1 worlds to validate restoration correctness.
"""
import os
import sys
import copy
import tempfile
import shutil

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.nbt import parse_nbt, serialize_nbt
from dragonbackup.hashing import decompress_chunk_blob, hash_chunk_canonical
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2,
    compute_nbt_diff,
    apply_nbt_diff,
    _reencode_blocks,
    DiffOperation
)
from dragonbackup.region import RegionFile

# Test world paths
BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')
WORLD_2 = os.path.join(BASE_PATH, 'Test-1_14_1-2')


def get_chunk_nbt(region_path: str, x: int, z: int):
    """Get raw NBT data for a chunk."""
    rf = RegionFile(region_path)
    result = rf.get_chunk_raw(x, z)
    if not result:
        return None
    blob, compression = result
    raw = decompress_chunk_blob(blob)
    if not raw:
        return None
    _, nbt = parse_nbt(raw, compressed=False)
    return nbt


def normalize_for_comparison(nbt_data: dict) -> dict:
    """Normalize NBT data for semantic comparison, ignoring volatile fields."""
    result = copy.deepcopy(nbt_data)
    
    # Remove volatile fields that change between saves
    volatile_keys = {'LastUpdate', 'InhabitedTime', 'LastSaved'}
    
    def remove_volatile(obj):
        if isinstance(obj, dict):
            for key in list(obj.keys()):
                if key in volatile_keys:
                    del obj[key]
                else:
                    remove_volatile(obj[key])
        elif isinstance(obj, list):
            for item in obj:
                remove_volatile(item)
    
    remove_volatile(result)
    return result


def compare_block_states(section1: dict, section2: dict) -> list:
    """Compare block states between two sections, return differences."""
    diffs = []
    
    # Get block data from both sections
    def get_blocks(section):
        # Check for various formats
        if 'block_states' in section:
            bs = section['block_states']
            if isinstance(bs, dict):
                return bs.get('palette', []), bs.get('data')
        if 'Palette' in section:
            return section.get('Palette', []), section.get('BlockStates')
        if 'decoded_blocks' in section:
            return None, section['decoded_blocks']
        if 'block_hashes' in section:
            return None, section['block_hashes']
        return None, None
    
    p1, d1 = get_blocks(section1)
    p2, d2 = get_blocks(section2)
    
    if p1 != p2:
        diffs.append(f"Palette mismatch: {len(p1) if p1 else 0} vs {len(p2) if p2 else 0}")
    
    if d1 is not None and d2 is not None:
        if hasattr(d1, 'data'):
            d1 = list(d1.data)
        if hasattr(d2, 'data'):
            d2 = list(d2.data)
        if isinstance(d1, list) and isinstance(d2, list):
            if len(d1) != len(d2):
                diffs.append(f"Data length mismatch: {len(d1)} vs {len(d2)}")
            else:
                mismatches = sum(1 for a, b in zip(d1, d2) if a != b)
                if mismatches > 0:
                    diffs.append(f"{mismatches} block mismatches")
    
    return diffs


def test_roundtrip_single_chunk(region_path: str, x: int, z: int) -> tuple:
    """Test that a chunk survives canonicalize -> reencode roundtrip."""
    original_nbt = get_chunk_nbt(region_path, x, z)
    if not original_nbt:
        return None, "Chunk not found"
    
    # Canonicalize
    canonical = canonicalize_chunk_level2(copy.deepcopy(original_nbt))
    
    # Re-encode
    reencoded = _reencode_blocks(canonical)
    
    # Compare sections
    orig_level = original_nbt.get('Level', original_nbt)
    reenc_level = reencoded.get('Level', reencoded)
    
    orig_sections = orig_level.get('Sections', orig_level.get('sections', []))
    reenc_sections = reenc_level.get('Sections', reenc_level.get('sections', []))
    
    if len(orig_sections) != len(reenc_sections):
        return False, f"Section count mismatch: {len(orig_sections)} vs {len(reenc_sections)}"
    
    issues = []
    for orig_sect in orig_sections:
        y = orig_sect.get('Y', orig_sect.get('y'))
        reenc_sect = None
        for s in reenc_sections:
            if s.get('Y', s.get('y')) == y:
                reenc_sect = s
                break
        
        if not reenc_sect:
            issues.append(f"Section Y={y} missing in reencoded")
            continue
        
        block_diffs = compare_block_states(orig_sect, reenc_sect)
        if block_diffs:
            issues.append(f"Section Y={y}: {block_diffs}")
    
    if issues:
        return False, issues
    return True, "OK"


def test_diff_apply_equivalence(region_path_old: str, region_path_new: str, x: int, z: int) -> tuple:
    """Test that applying diff produces equivalent result to original new chunk."""
    old_nbt = get_chunk_nbt(region_path_old, x, z)
    new_nbt = get_chunk_nbt(region_path_new, x, z)
    
    if not old_nbt:
        return None, "Old chunk not found"
    if not new_nbt:
        return None, "New chunk not found"
    
    # Canonicalize both
    old_canonical = canonicalize_chunk_level2(copy.deepcopy(old_nbt))
    new_canonical = canonicalize_chunk_level2(copy.deepcopy(new_nbt))
    
    # Compute diff
    diff_ops = compute_nbt_diff(old_canonical, new_canonical)
    
    # Apply diff to old
    restored_canonical = apply_nbt_diff(copy.deepcopy(old_canonical), diff_ops)
    
    # Re-encode both
    new_reencoded = _reencode_blocks(new_canonical)
    restored_reencoded = _reencode_blocks(restored_canonical)
    
    # Compare
    new_level = new_reencoded.get('Level', new_reencoded)
    rest_level = restored_reencoded.get('Level', restored_reencoded)
    
    new_sections = new_level.get('Sections', new_level.get('sections', []))
    rest_sections = rest_level.get('Sections', rest_level.get('sections', []))
    
    issues = []
    
    for new_sect in new_sections:
        y = new_sect.get('Y', new_sect.get('y'))
        rest_sect = None
        for s in rest_sections:
            if s.get('Y', s.get('y')) == y:
                rest_sect = s
                break
        
        if not rest_sect:
            issues.append(f"Section Y={y} missing in restored")
            continue
        
        block_diffs = compare_block_states(new_sect, rest_sect)
        if block_diffs:
            issues.append(f"Section Y={y}: {block_diffs}")
    
    # Check for extra sections in restored
    for rest_sect in rest_sections:
        y = rest_sect.get('Y', rest_sect.get('y'))
        found = any(s.get('Y', s.get('y')) == y for s in new_sections)
        if not found:
            issues.append(f"Extra section Y={y} in restored")
    
    return (len(issues) == 0, {
        'issues': issues,
        'diff_ops_count': len(diff_ops),
        'diff_ops_types': {op.name: sum(1 for _, o, _ in diff_ops if o == op) for op in DiffOperation}
    })


def test_diff_chain_equivalence(region_paths: list, x: int, z: int) -> tuple:
    """Test that chained diffs produce same result as direct diff."""
    if len(region_paths) < 3:
        return None, "Need at least 3 versions"
    
    # Get all chunks
    chunks = []
    for path in region_paths:
        nbt = get_chunk_nbt(path, x, z)
        if not nbt:
            return None, f"Chunk not found in {path}"
        chunks.append(nbt)
    
    # Canonicalize all
    canonicals = [canonicalize_chunk_level2(copy.deepcopy(c)) for c in chunks]
    
    # Method 1: Chain diffs (0 -> 1 -> 2)
    diff_0_1 = compute_nbt_diff(canonicals[0], canonicals[1])
    restored_1 = apply_nbt_diff(copy.deepcopy(canonicals[0]), diff_0_1)
    
    diff_1_2 = compute_nbt_diff(restored_1, canonicals[2])
    restored_2_chained = apply_nbt_diff(copy.deepcopy(restored_1), diff_1_2)
    
    # Method 2: Direct diff (0 -> 2)
    diff_0_2 = compute_nbt_diff(canonicals[0], canonicals[2])
    restored_2_direct = apply_nbt_diff(copy.deepcopy(canonicals[0]), diff_0_2)
    
    # Compare results
    chain_reenc = _reencode_blocks(restored_2_chained)
    direct_reenc = _reencode_blocks(restored_2_direct)
    target_reenc = _reencode_blocks(copy.deepcopy(canonicals[2]))
    
    # Check chain vs target
    chain_level = chain_reenc.get('Level', chain_reenc)
    target_level = target_reenc.get('Level', target_reenc)
    
    chain_sections = chain_level.get('Sections', chain_level.get('sections', []))
    target_sections = target_level.get('Sections', target_level.get('sections', []))
    
    chain_issues = []
    for target_sect in target_sections:
        y = target_sect.get('Y', target_sect.get('y'))
        chain_sect = next((s for s in chain_sections if s.get('Y', s.get('y')) == y), None)
        
        if not chain_sect:
            chain_issues.append(f"Section Y={y} missing in chained")
            continue
        
        block_diffs = compare_block_states(target_sect, chain_sect)
        if block_diffs:
            chain_issues.append(f"Section Y={y}: {block_diffs}")
    
    return (len(chain_issues) == 0, {
        'chain_issues': chain_issues,
        'diff_0_1_size': len(diff_0_1),
        'diff_1_2_size': len(diff_1_2),
        'diff_0_2_size': len(diff_0_2),
    })


def find_common_chunks(region_paths: list) -> list:
    """Find chunks that exist in all region files."""
    if not region_paths:
        return []
    
    # Get chunks from first region
    rf = RegionFile(region_paths[0])
    common = set()
    for x in range(32):
        for z in range(32):
            if rf.get_chunk_raw(x, z):
                common.add((x, z))
    
    # Intersect with other regions
    for path in region_paths[1:]:
        rf = RegionFile(path)
        current = set()
        for x in range(32):
            for z in range(32):
                if rf.get_chunk_raw(x, z):
                    current.add((x, z))
        common &= current
    
    return sorted(common)


def main():
    print("=" * 60)
    print("RESTORATION EQUIVALENCE TESTS")
    print("=" * 60)
    
    # Test 1: Roundtrip test on World 0
    print("\n### Test 1: Canonicalize -> Reencode Roundtrip ###")
    region_0 = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    
    if os.path.exists(region_0):
        tested = 0
        passed = 0
        failed_chunks = []
        
        rf = RegionFile(region_0)
        for x in range(32):
            for z in range(32):
                if rf.get_chunk_raw(x, z):
                    result, msg = test_roundtrip_single_chunk(region_0, x, z)
                    tested += 1
                    if result:
                        passed += 1
                    elif result is False:
                        failed_chunks.append((x, z, msg))
        
        print(f"Tested {tested} chunks: {passed} passed, {tested - passed} failed")
        if failed_chunks:
            print("Failed chunks (first 5):")
            for x, z, msg in failed_chunks[:5]:
                print(f"  ({x},{z}): {msg}")
    else:
        print(f"Region file not found: {region_0}")
    
    # Test 2: Diff apply equivalence (World 0 -> World 1)
    print("\n### Test 2: Diff Apply Equivalence (World 0 -> World 1) ###")
    region_0 = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    region_1 = os.path.join(WORLD_1, 'region', 'r.0.0.mca')
    
    if os.path.exists(region_0) and os.path.exists(region_1):
        common = find_common_chunks([region_0, region_1])
        print(f"Testing {len(common)} common chunks...")
        
        tested = 0
        passed = 0
        failed_chunks = []
        
        for x, z in common[:50]:  # Test first 50 for speed
            result, info = test_diff_apply_equivalence(region_0, region_1, x, z)
            tested += 1
            if result:
                passed += 1
            elif result is False:
                failed_chunks.append((x, z, info))
        
        print(f"Tested {tested} chunks: {passed} passed, {tested - passed} failed")
        if failed_chunks:
            print("Failed chunks (first 5):")
            for x, z, info in failed_chunks[:5]:
                print(f"  ({x},{z}): {info.get('issues', [])[:3]}")
                print(f"    Diff types: {info.get('diff_ops_types', {})}")
    
    # Test 3: Diff chain equivalence (World 0 -> World 1 -> World 2)
    print("\n### Test 3: Diff Chain Equivalence (0 -> 1 -> 2 vs 0 -> 2) ###")
    region_0 = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    region_1 = os.path.join(WORLD_1, 'region', 'r.0.0.mca')
    region_2 = os.path.join(WORLD_2, 'region', 'r.0.0.mca')
    
    if all(os.path.exists(p) for p in [region_0, region_1, region_2]):
        common = find_common_chunks([region_0, region_1, region_2])
        print(f"Testing {len(common)} common chunks...")
        
        tested = 0
        passed = 0
        failed_chunks = []
        size_info = {'chain': 0, 'direct': 0}
        
        for x, z in common[:50]:  # Test first 50
            result, info = test_diff_chain_equivalence([region_0, region_1, region_2], x, z)
            tested += 1
            if result:
                passed += 1
                size_info['chain'] += info.get('diff_0_1_size', 0) + info.get('diff_1_2_size', 0)
                size_info['direct'] += info.get('diff_0_2_size', 0)
            elif result is False:
                failed_chunks.append((x, z, info))
        
        print(f"Tested {tested} chunks: {passed} passed, {tested - passed} failed")
        print(f"Avg chain ops: {size_info['chain'] / max(1, passed):.1f}")
        print(f"Avg direct ops: {size_info['direct'] / max(1, passed):.1f}")
        
        if failed_chunks:
            print("Failed chunks (first 5):")
            for x, z, info in failed_chunks[:5]:
                print(f"  ({x},{z}): {info.get('chain_issues', [])[:3]}")
    
    # Test 4: Check player data (level.dat)
    print("\n### Test 4: Level.dat Comparison ###")
    for world_name, world_path in [("World 0", WORLD_0), ("World 1", WORLD_1), ("World 2", WORLD_2)]:
        level_dat = os.path.join(world_path, 'level.dat')
        if os.path.exists(level_dat):
            with open(level_dat, 'rb') as f:
                _, nbt = parse_nbt(f.read(), compressed=True)
            
            data = nbt.get('Data', nbt)
            player = data.get('Player', {})
            rotation = player.get('Rotation', [])
            pos = player.get('Pos', [])
            
            print(f"{world_name}: Pos={[round(p, 1) for p in pos]}, Rotation={[round(r, 1) for r in rotation]}")


if __name__ == '__main__':
    main()
