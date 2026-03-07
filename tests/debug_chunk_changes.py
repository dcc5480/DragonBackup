#!/usr/bin/env python3
"""Compare actual chunk changes between worlds vs what backup detects."""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from mcbackup.region import RegionFile
from mcbackup.hashing import hash_chunk_canonical, decompress_chunk_blob
from mcbackup.nbt import parse_nbt, serialize_nbt

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')
WORLD_2 = os.path.join(BASE_PATH, 'Test-1_14_1-2')


def count_chunk_changes(world_a: str, world_b: str, normalize: str = 'aggressive', use_level2: bool = True):
    """Count how many chunks actually changed between two worlds."""
    region_dir_a = os.path.join(world_a, 'region')
    region_dir_b = os.path.join(world_b, 'region')
    
    if not os.path.exists(region_dir_a) or not os.path.exists(region_dir_b):
        print("Region directories not found")
        return
    
    total_chunks = 0
    changed_chunks = 0
    identical_chunks = 0
    only_in_a = 0
    only_in_b = 0
    
    # Get all region files
    regions_a = set(f for f in os.listdir(region_dir_a) if f.endswith('.mca'))
    regions_b = set(f for f in os.listdir(region_dir_b) if f.endswith('.mca'))
    
    all_regions = regions_a | regions_b
    
    for region_name in sorted(all_regions):
        path_a = os.path.join(region_dir_a, region_name)
        path_b = os.path.join(region_dir_b, region_name)
        
        rf_a = RegionFile(path_a) if os.path.exists(path_a) else None
        rf_b = RegionFile(path_b) if os.path.exists(path_b) else None
        
        for x in range(32):
            for z in range(32):
                blob_a = None
                blob_b = None
                
                if rf_a:
                    result = rf_a.get_chunk_raw(x, z)
                    if result:
                        blob_a, _ = result
                
                if rf_b:
                    result = rf_b.get_chunk_raw(x, z)
                    if result:
                        blob_b, _ = result
                
                if blob_a is None and blob_b is None:
                    continue
                
                total_chunks += 1
                
                if blob_a is None:
                    only_in_b += 1
                    changed_chunks += 1
                    continue
                
                if blob_b is None:
                    only_in_a += 1
                    changed_chunks += 1
                    continue
                
                # Both exist - compare hashes
                hash_a = hash_chunk_canonical(blob_a, normalize, use_level2=use_level2)
                hash_b = hash_chunk_canonical(blob_b, normalize, use_level2=use_level2)
                
                if hash_a != hash_b:
                    changed_chunks += 1
                else:
                    identical_chunks += 1
    
    return {
        'total': total_chunks,
        'changed': changed_chunks,
        'identical': identical_chunks,
        'only_in_a': only_in_a,
        'only_in_b': only_in_b
    }


def test_hash_consistency_after_roundtrip(world_path: str, normalize: str = 'aggressive'):
    """Test if hash is consistent after canonicalize->reencode cycle."""
    from mcbackup.chunk_diff import canonicalize_chunk_level2, _reencode_blocks
    import copy
    
    region_path = os.path.join(world_path, 'region', 'r.0.0.mca')
    rf = RegionFile(region_path)
    
    consistent = 0
    inconsistent = 0
    
    for x in range(32):
        for z in range(32):
            result = rf.get_chunk_raw(x, z)
            if not result:
                continue
            
            blob, _ = result
            
            # Original hash
            hash_original = hash_chunk_canonical(blob, normalize, use_level2=True)
            
            # Roundtrip: decompress -> canonicalize -> reencode -> recompress
            raw = decompress_chunk_blob(blob)
            if not raw:
                continue
            
            _, nbt = parse_nbt(raw, compressed=False)
            canonical = canonicalize_chunk_level2(copy.deepcopy(nbt))
            reencoded = _reencode_blocks(canonical)
            
            # Serialize back to blob format
            import zlib
            import struct
            reenc_bytes = serialize_nbt('', reencoded, compress=False)
            compressed = zlib.compress(reenc_bytes)
            new_blob = struct.pack('>I', len(compressed) + 1) + bytes([2]) + compressed
            
            # Hash the roundtripped blob
            hash_roundtrip = hash_chunk_canonical(new_blob, normalize, use_level2=True)
            
            if hash_original == hash_roundtrip:
                consistent += 1
            else:
                inconsistent += 1
                if inconsistent <= 5:
                    print(f"  Chunk ({x},{z}): hash changed after roundtrip")
    
    return consistent, inconsistent


def main():
    print("=" * 60)
    print("Chunk Change Analysis")
    print("=" * 60)
    
    # Test 1: Count actual changes between worlds
    print("\n### Actual chunk changes (aggressive normalization, Level 2) ###")
    
    print("\nWorld 0 -> World 1:")
    result_0_1 = count_chunk_changes(WORLD_0, WORLD_1, 'aggressive', True)
    print(f"  Total: {result_0_1['total']}, Changed: {result_0_1['changed']}, Identical: {result_0_1['identical']}")
    
    print("\nWorld 1 -> World 2:")
    result_1_2 = count_chunk_changes(WORLD_1, WORLD_2, 'aggressive', True)
    print(f"  Total: {result_1_2['total']}, Changed: {result_1_2['changed']}, Identical: {result_1_2['identical']}")
    
    print("\nWorld 0 -> World 2:")
    result_0_2 = count_chunk_changes(WORLD_0, WORLD_2, 'aggressive', True)
    print(f"  Total: {result_0_2['total']}, Changed: {result_0_2['changed']}, Identical: {result_0_2['identical']}")
    
    # Test 2: Hash consistency after roundtrip
    print("\n### Hash consistency after canonicalize->reencode roundtrip ###")
    
    print("\nWorld 0:")
    cons_0, incons_0 = test_hash_consistency_after_roundtrip(WORLD_0)
    print(f"  Consistent: {cons_0}, Inconsistent: {incons_0}")
    
    print("\nWorld 1:")
    cons_1, incons_1 = test_hash_consistency_after_roundtrip(WORLD_1)
    print(f"  Consistent: {cons_1}, Inconsistent: {incons_1}")
    
    print("\nWorld 2:")
    cons_2, incons_2 = test_hash_consistency_after_roundtrip(WORLD_2)
    print(f"  Consistent: {cons_2}, Inconsistent: {incons_2}")
    
    # Summary
    print("\n" + "=" * 60)
    print("Summary")
    print("=" * 60)
    print(f"\nExpected changes 1->2: {result_1_2['changed']}")
    print(f"Backup reported:       4 updated + 2094 diff = 2098 total")
    
    if incons_0 > 0 or incons_1 > 0 or incons_2 > 0:
        print("\n*** ISSUE: Hashes not consistent after roundtrip! ***")
        print("This causes false positives in change detection.")


if __name__ == '__main__':
    main()
