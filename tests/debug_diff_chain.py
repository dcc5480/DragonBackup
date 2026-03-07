#!/usr/bin/env python3
"""Debug the diff chain issue - why is 0->1->2 larger than 0->2?"""
import os
import sys
import copy

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from mcbackup.nbt import parse_nbt, LongArray
from mcbackup.hashing import decompress_chunk_blob
from mcbackup.chunk_diff import (
    canonicalize_chunk_level2,
    compute_nbt_diff,
    apply_nbt_diff,
    _reencode_blocks,
    DiffOperation,
    _hash_block_state
)
import json
import zlib
from mcbackup.region import RegionFile

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')
WORLD_2 = os.path.join(BASE_PATH, 'Test-1_14_1-2')


def get_chunk_nbt(region_path: str, x: int, z: int):
    rf = RegionFile(region_path)
    result = rf.get_chunk_raw(x, z)
    if not result:
        return None
    blob, _ = result
    raw = decompress_chunk_blob(blob)
    _, nbt = parse_nbt(raw, compressed=False)
    return nbt


def get_section_hashes(canonical_chunk, section_y):
    """Get block hashes for a specific section."""
    level = canonical_chunk.get('Level', canonical_chunk)
    sections = level.get('Sections', level.get('sections', []))
    
    for sect in sections:
        if sect.get('Y', sect.get('y')) == section_y:
            hashes = sect.get('block_hashes')
            if hashes:
                return list(hashes.data if hasattr(hashes, 'data') else hashes)
            return None
    return None


def compare_hashes(h1, h2, label1, label2):
    """Compare two hash arrays and report differences."""
    if h1 is None or h2 is None:
        print(f"  Cannot compare: {label1}={h1 is not None}, {label2}={h2 is not None}")
        return
    
    if len(h1) != len(h2):
        print(f"  Length mismatch: {len(h1)} vs {len(h2)}")
        return
    
    diffs = sum(1 for a, b in zip(h1, h2) if a != b)
    if diffs == 0:
        print(f"  MATCH: {label1} == {label2}")
    else:
        print(f"  MISMATCH: {diffs} differences between {label1} and {label2}")
        # Show first few
        for i, (a, b) in enumerate(zip(h1, h2)):
            if a != b:
                print(f"    [{i}] {a} vs {b}")
                if i > 5:
                    print(f"    ... and {diffs - 6} more")
                    break


def analyze_diff_chain(region_0, region_1, region_2, chunk_x, chunk_z):
    """Analyze the diff chain for a single chunk."""
    print(f"\n{'='*60}")
    print(f"Chunk ({chunk_x}, {chunk_z})")
    print('='*60)
    
    # Load all three versions
    nbt_0 = get_chunk_nbt(region_0, chunk_x, chunk_z)
    nbt_1 = get_chunk_nbt(region_1, chunk_x, chunk_z)
    nbt_2 = get_chunk_nbt(region_2, chunk_x, chunk_z)
    
    if not all([nbt_0, nbt_1, nbt_2]):
        print("One or more chunks not found")
        return
    
    # Canonicalize all
    canon_0 = canonicalize_chunk_level2(copy.deepcopy(nbt_0))
    canon_1 = canonicalize_chunk_level2(copy.deepcopy(nbt_1))
    canon_2 = canonicalize_chunk_level2(copy.deepcopy(nbt_2))
    
    # Compute diffs
    diff_0_1 = compute_nbt_diff(canon_0, canon_1)
    diff_0_2 = compute_nbt_diff(canon_0, canon_2)
    
    print(f"\nDiff 0->1: {len(diff_0_1)} ops")
    print(f"Diff 0->2: {len(diff_0_2)} ops")
    
    # Apply diff 0->1 to get restored_1
    restored_1 = apply_nbt_diff(copy.deepcopy(canon_0), diff_0_1)
    
    # Check hash_to_block mappings
    level_0 = canon_0.get('Level', canon_0)
    level_1 = canon_1.get('Level', canon_1)
    level_r1 = restored_1.get('Level', restored_1)
    
    sections_0 = level_0.get('Sections', level_0.get('sections', []))
    sections_1 = level_1.get('Sections', level_1.get('sections', []))
    sections_r1 = level_r1.get('Sections', level_r1.get('sections', []))
    
    # Check section 0
    for section_y in [0, 3, 5]:
        print(f"\n--- Section Y={section_y} ---")
        
        hashes_0 = get_section_hashes(canon_0, section_y)
        hashes_1 = get_section_hashes(canon_1, section_y)
        hashes_r1 = get_section_hashes(restored_1, section_y)
        
        print("Comparing original chunk 1 vs restored chunk 1:")
        compare_hashes(hashes_1, hashes_r1, "original_1", "restored_1")
        
        # Check hash_to_block mappings
        def get_mapping(sections, y):
            for s in sections:
                if s.get('Y', s.get('y')) == y:
                    return s.get('_hash_to_block', {})
            return {}
        
        map_0 = get_mapping(sections_0, section_y)
        map_1 = get_mapping(sections_1, section_y)
        map_r1 = get_mapping(sections_r1, section_y)
        
        print(f"hash_to_block sizes: canon_0={len(map_0)}, canon_1={len(map_1)}, restored_1={len(map_r1)}")
        
        # Find missing mappings in restored
        if map_1:
            missing_in_restored = set(map_1.keys()) - set(map_r1.keys())
            if missing_in_restored:
                print(f"  MISSING in restored_1: {len(missing_in_restored)} mappings")
                for h in list(missing_in_restored)[:3]:
                    print(f"    {h}: {map_1[h].get('Name')}")
    
    # Now compute diff 1->2 using restored_1
    diff_1_2_from_restored = compute_nbt_diff(restored_1, canon_2)
    
    # Also compute from original canon_1
    diff_1_2_from_original = compute_nbt_diff(copy.deepcopy(canon_1), canon_2)
    
    print(f"\nDiff 1->2 (from restored): {len(diff_1_2_from_restored)} ops")
    print(f"Diff 1->2 (from original): {len(diff_1_2_from_original)} ops")
    
    if len(diff_1_2_from_restored) > len(diff_1_2_from_original) * 1.5:
        print("*** WARNING: Restored diff has more ops! ***")


def main():
    region_0 = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    region_1 = os.path.join(WORLD_1, 'region', 'r.0.0.mca')
    region_2 = os.path.join(WORLD_2, 'region', 'r.0.0.mca')
    
    # Test a few chunks
    for x, z in [(0, 0), (5, 5), (10, 10)]:
        analyze_diff_chain(region_0, region_1, region_2, x, z)


if __name__ == '__main__':
    main()
