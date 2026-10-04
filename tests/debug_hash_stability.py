#!/usr/bin/env python3
"""Test that hash values are stable through canonicalize->reencode cycle."""
import os
import sys
import copy

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.nbt import parse_nbt, serialize_nbt
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2,
    _reencode_blocks,
    decode_block_states_hashed,
    _hash_block_state
)
from dragonbackup.region import RegionFile

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')


def test_hash_stability(region_path, chunk_x, chunk_z):
    """Test that hashes are stable through canonicalize->reencode->canonicalize."""
    print(f"\n{'='*60}")
    print(f"Hash Stability Test: Chunk ({chunk_x}, {chunk_z})")
    print('='*60)
    
    rf = RegionFile(region_path)
    result = rf.get_chunk_raw(chunk_x, chunk_z)
    if not result:
        print("Chunk not found")
        return
    
    blob, _ = result
    raw = decompress_chunk_blob(blob)
    _, original_nbt = parse_nbt(raw, compressed=False)
    
    # Step 1: First canonicalization
    canon_1 = canonicalize_chunk_level2(copy.deepcopy(original_nbt))
    
    # Step 2: Re-encode
    reencoded = _reencode_blocks(copy.deepcopy(canon_1))
    
    # Step 3: Serialize and parse (simulates storage)
    reenc_bytes = serialize_nbt('', reencoded, compress=False)
    _, reparsed_nbt = parse_nbt(reenc_bytes, compressed=False)
    
    # Step 4: Canonicalize again
    canon_2 = canonicalize_chunk_level2(reparsed_nbt)
    
    # Compare hashes
    level_1 = canon_1.get('Level', canon_1)
    level_2 = canon_2.get('Level', canon_2)
    
    sections_1 = level_1.get('Sections', level_1.get('sections', []))
    sections_2 = level_2.get('Sections', level_2.get('sections', []))
    
    total_sections = 0
    matching_sections = 0
    hash_mismatches = 0
    
    for sect_1 in sections_1:
        y = sect_1.get('Y', sect_1.get('y'))
        
        # Find matching section in canon_2
        sect_2 = None
        for s in sections_2:
            if s.get('Y', s.get('y')) == y:
                sect_2 = s
                break
        
        if not sect_2:
            print(f"  Section Y={y}: Missing in second canonicalization!")
            continue
        
        total_sections += 1
        
        hashes_1 = sect_1.get('block_hashes')
        hashes_2 = sect_2.get('block_hashes')
        
        if hashes_1 is None or hashes_2 is None:
            if hashes_1 is None and hashes_2 is None:
                matching_sections += 1
            else:
                print(f"  Section Y={y}: One has hashes, other doesn't")
            continue
        
        data_1 = list(hashes_1.data if hasattr(hashes_1, 'data') else hashes_1)
        data_2 = list(hashes_2.data if hasattr(hashes_2, 'data') else hashes_2)
        
        if len(data_1) != len(data_2):
            print(f"  Section Y={y}: Length mismatch {len(data_1)} vs {len(data_2)}")
            continue
        
        mismatches = 0
        for i, (h1, h2) in enumerate(zip(data_1, data_2)):
            if h1 != h2:
                mismatches += 1
                if mismatches <= 3:
                    # Look up block names
                    htb_1 = sect_1.get('_hash_to_block', {})
                    htb_2 = sect_2.get('_hash_to_block', {})
                    name_1 = htb_1.get(str(h1), {}).get('Name', 'unknown')
                    name_2 = htb_2.get(str(h2), {}).get('Name', 'unknown')
                    print(f"  Section Y={y}[{i}]: {h1} ({name_1}) vs {h2} ({name_2})")
        
        if mismatches == 0:
            matching_sections += 1
        else:
            hash_mismatches += mismatches
            print(f"  Section Y={y}: {mismatches} hash mismatches")
    
    if hash_mismatches == 0:
        print(f"\n*** SUCCESS: All {total_sections} sections have stable hashes! ***")
    else:
        print(f"\n*** FAILURE: {hash_mismatches} total hash mismatches ***")
    
    # Also compare _hash_to_block mappings
    print("\nHash-to-block mapping comparison:")
    for sect_1 in sections_1:
        y = sect_1.get('Y', sect_1.get('y'))
        htb_1 = sect_1.get('_hash_to_block', {})
        
        sect_2 = next((s for s in sections_2 if s.get('Y', s.get('y')) == y), None)
        htb_2 = sect_2.get('_hash_to_block', {}) if sect_2 else {}
        
        if set(htb_1.keys()) != set(htb_2.keys()):
            only_in_1 = set(htb_1.keys()) - set(htb_2.keys())
            only_in_2 = set(htb_2.keys()) - set(htb_1.keys())
            if only_in_1:
                print(f"  Section Y={y}: Mappings only in first: {[htb_1[h].get('Name') for h in list(only_in_1)[:3]]}")
            if only_in_2:
                print(f"  Section Y={y}: Mappings only in second: {[htb_2[h].get('Name') for h in list(only_in_2)[:3]]}")


def main():
    region_path = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    
    # Test a few chunks
    for x, z in [(0, 0), (5, 5), (10, 10)]:
        test_hash_stability(region_path, x, z)


if __name__ == '__main__':
    main()
