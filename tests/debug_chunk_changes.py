#!/usr/bin/env python3
"""Debug chunk changes between worlds.

Optimized with two-pass approach:
1. Fast pass: compare raw blob hashes (no decompression)
2. Slow pass: only canonicalize chunks that differ in raw hash
"""
import os
import sys
import hashlib

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.region import RegionFile
from dragonbackup.hashing import hash_chunk_canonical

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')
WORLD_2 = os.path.join(BASE_PATH, 'Test-1_14_1-2')

DIMENSION_PATHS = ['region', 'DIM-1/region', 'DIM1/region']


def raw_hash(blob: bytes) -> str:
    """Fast raw hash of blob without any processing."""
    return hashlib.md5(blob).hexdigest()


def count_chunks_fast(world_path: str) -> int:
    """Quick count of all chunks in a world."""
    total = 0
    for dim_path in DIMENSION_PATHS:
        region_dir = os.path.join(world_path, dim_path)
        if not os.path.exists(region_dir):
            continue
        for fname in os.listdir(region_dir):
            if fname.endswith('.mca'):
                rf = RegionFile(os.path.join(region_dir, fname))
                for x in range(32):
                    for z in range(32):
                        if rf.get_chunk_raw(x, z):
                            total += 1
    return total


def count_chunk_changes_fast(world_a: str, world_b: str) -> dict:
    """Fast first pass: count chunks that differ by raw blob hash."""
    total = 0
    raw_identical = 0
    raw_different = 0
    only_in_a = 0
    only_in_b = 0
    
    for dim_path in DIMENSION_PATHS:
        region_dir_a = os.path.join(world_a, dim_path)
        region_dir_b = os.path.join(world_b, dim_path)
        
        regions_a = set()
        regions_b = set()
        
        if os.path.exists(region_dir_a):
            regions_a = set(f for f in os.listdir(region_dir_a) if f.endswith('.mca'))
        if os.path.exists(region_dir_b):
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
                    
                    total += 1
                    
                    if blob_a is None:
                        only_in_b += 1
                        continue
                    
                    if blob_b is None:
                        only_in_a += 1
                        continue
                    
                    if raw_hash(blob_a) == raw_hash(blob_b):
                        raw_identical += 1
                    else:
                        raw_different += 1
    
    return {
        'total': total,
        'raw_identical': raw_identical,
        'raw_different': raw_different,
        'only_in_a': only_in_a,
        'only_in_b': only_in_b
    }


def count_chunk_changes_canonical(world_a: str, world_b: str, normalize: str = 'aggressive') -> dict:
    """Second pass: count chunks that differ after canonicalization.
    Only canonicalizes chunks that differ by raw hash (optimization).
    """
    total = 0
    canonical_identical = 0
    canonical_different = 0
    only_in_a = 0
    only_in_b = 0
    
    for dim_path in DIMENSION_PATHS:
        region_dir_a = os.path.join(world_a, dim_path)
        region_dir_b = os.path.join(world_b, dim_path)
        
        regions_a = set()
        regions_b = set()
        
        if os.path.exists(region_dir_a):
            regions_a = set(f for f in os.listdir(region_dir_a) if f.endswith('.mca'))
        if os.path.exists(region_dir_b):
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
                    
                    total += 1
                    
                    if blob_a is None:
                        only_in_b += 1
                        canonical_different += 1
                        continue
                    
                    if blob_b is None:
                        only_in_a += 1
                        canonical_different += 1
                        continue
                    
                    # Fast check: if raw identical, canonical will be too
                    if raw_hash(blob_a) == raw_hash(blob_b):
                        canonical_identical += 1
                        continue
                    
                    # Raw different - check canonical
                    hash_a = hash_chunk_canonical(blob_a, normalize, use_level2=True)
                    hash_b = hash_chunk_canonical(blob_b, normalize, use_level2=True)
                    
                    if hash_a == hash_b:
                        canonical_identical += 1
                    else:
                        canonical_different += 1
    
    return {
        'total': total,
        'canonical_identical': canonical_identical,
        'canonical_different': canonical_different,
        'only_in_a': only_in_a,
        'only_in_b': only_in_b
    }


def main():
    print("=" * 60)
    print("Chunk Change Analysis (Optimized)")
    print("=" * 60)
    
    # Count total chunks
    print("\n### Total chunks per world ###")
    print(f"World 0: {count_chunks_fast(WORLD_0)}")
    print(f"World 1: {count_chunks_fast(WORLD_1)}")
    print(f"World 2: {count_chunks_fast(WORLD_2)}")
    
    # Fast pass: raw hash comparison
    print("\n### Fast pass: raw blob hash comparison ###")
    
    print("\nWorld 0 -> World 1:")
    fast_0_1 = count_chunk_changes_fast(WORLD_0, WORLD_1)
    print(f"  Total: {fast_0_1['total']}")
    print(f"  Raw identical: {fast_0_1['raw_identical']}")
    print(f"  Raw different: {fast_0_1['raw_different']}")
    print(f"  Only in A: {fast_0_1['only_in_a']}, Only in B: {fast_0_1['only_in_b']}")
    
    print("\nWorld 1 -> World 2:")
    fast_1_2 = count_chunk_changes_fast(WORLD_1, WORLD_2)
    print(f"  Total: {fast_1_2['total']}")
    print(f"  Raw identical: {fast_1_2['raw_identical']}")
    print(f"  Raw different: {fast_1_2['raw_different']}")
    print(f"  Only in A: {fast_1_2['only_in_a']}, Only in B: {fast_1_2['only_in_b']}")
    
    # Canonical pass (slower but accurate)
    print("\n### Canonical pass: aggressive normalization + Level 2 ###")
    
    print("\nWorld 0 -> World 1:")
    can_0_1 = count_chunk_changes_canonical(WORLD_0, WORLD_1)
    print(f"  Canonical identical: {can_0_1['canonical_identical']}")
    print(f"  Canonical different: {can_0_1['canonical_different']}")
    
    print("\nWorld 1 -> World 2:")
    can_1_2 = count_chunk_changes_canonical(WORLD_1, WORLD_2)
    print(f"  Canonical identical: {can_1_2['canonical_identical']}")
    print(f"  Canonical different: {can_1_2['canonical_different']}")
    
    # Summary
    print("\n" + "=" * 60)
    print("Summary")
    print("=" * 60)
    print(f"\n0->1: {can_0_1['canonical_different']} actual changes (backup reports: 6 updated + 2515 diff = 2521)")
    print(f"1->2: {can_1_2['canonical_different']} actual changes (backup reports: 4 updated + 928 diff = 932)")


if __name__ == '__main__':
    main()
