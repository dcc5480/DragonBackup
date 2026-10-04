#!/usr/bin/env python3
"""Profile backup/diff operations to identify bottlenecks."""

import cProfile
import pstats
import io
import time
import sys
import os

sys.path.insert(0, 'src')

from dragonbackup.region import RegionFile
from dragonbackup.nbt import parse_nbt
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2, compute_nbt_diff, 
    decode_block_states, decode_block_states_hashed
)


def profile_single_chunk_diff(region_path: str, chunk_idx: int = 0):
    """Profile diff computation for a single chunk."""
    rf = RegionFile(region_path)
    chunks = list(rf.iter_chunks())
    
    if len(chunks) < 2:
        print(f"Need at least 2 chunks in {region_path}")
        return
    
    # Get two chunks to diff
    cx1, cz1, data1 = chunks[0]
    cx2, cz2, data2 = chunks[1] if len(chunks) > 1 else chunks[0]
    
    raw1 = decompress_chunk_blob(data1)
    raw2 = decompress_chunk_blob(data2)
    
    if not raw1 or not raw2:
        print("Failed to decompress chunks")
        return
    
    _, nbt1 = parse_nbt(raw1, compressed=False)
    _, nbt2 = parse_nbt(raw2, compressed=False)
    
    print(f"\n=== Profiling chunk diff for {os.path.basename(region_path)} ===")
    
    # Profile canonicalization
    pr = cProfile.Profile()
    pr.enable()
    
    canon1 = canonicalize_chunk_level2(nbt1, deepcopy=True)
    canon2 = canonicalize_chunk_level2(nbt2, deepcopy=True)
    
    pr.disable()
    s = io.StringIO()
    ps = pstats.Stats(pr, stream=s).sort_stats('cumulative')
    ps.print_stats(20)
    print("\n--- Canonicalization profile (top 20) ---")
    print(s.getvalue())
    
    # Profile diff computation
    pr2 = cProfile.Profile()
    pr2.enable()
    
    ops = compute_nbt_diff(canon1, canon2)
    
    pr2.disable()
    s2 = io.StringIO()
    ps2 = pstats.Stats(pr2, stream=s2).sort_stats('cumulative')
    ps2.print_stats(20)
    print("\n--- Diff computation profile (top 20) ---")
    print(s2.getvalue())
    
    print(f"Operations generated: {len(ops)}")


def profile_region_backup(region_path: str, max_chunks: int = 50):
    """Profile processing multiple chunks in a region."""
    rf = RegionFile(region_path)
    chunks = list(rf.iter_chunks())[:max_chunks]
    
    print(f"\n=== Profiling {len(chunks)} chunks from {os.path.basename(region_path)} ===")
    
    timings = {
        'decompress': 0,
        'parse_nbt': 0,
        'canonicalize': 0,
        'diff': 0,
    }
    
    prev_canon = None
    
    for cx, cz, chunk_data in chunks:
        # Decompress
        t0 = time.perf_counter()
        raw = chunk_data.decompress()
        timings['decompress'] += time.perf_counter() - t0
        
        if not raw:
            continue
        
        # Parse NBT
        t0 = time.perf_counter()
        _, nbt = parse_nbt(raw, compressed=False)
        timings['parse_nbt'] += time.perf_counter() - t0
        
        # Canonicalize
        t0 = time.perf_counter()
        canon = canonicalize_chunk_level2(nbt)
        timings['canonicalize'] += time.perf_counter() - t0
        
        # Diff (if we have a previous chunk)
        if prev_canon is not None:
            t0 = time.perf_counter()
            ops = compute_nbt_diff(prev_canon, canon)
            timings['diff'] += time.perf_counter() - t0
        
        prev_canon = canon
    
    total = sum(timings.values())
    print(f"\nTiming breakdown ({len(chunks)} chunks):")
    for name, t in sorted(timings.items(), key=lambda x: -x[1]):
        pct = (t / total * 100) if total > 0 else 0
        print(f"  {name:20s}: {t:.3f}s ({pct:.1f}%)")
    print(f"  {'TOTAL':20s}: {total:.3f}s")
    print(f"  Per chunk avg: {total/len(chunks)*1000:.1f}ms")


def profile_decode_blocks(region_path: str, max_sections: int = 100):
    """Profile block decoding specifically."""
    rf = RegionFile(region_path)
    chunks = list(rf.iter_chunks())
    
    print(f"\n=== Profiling block decoding in {os.path.basename(region_path)} ===")
    
    sections_processed = 0
    decode_time = 0
    hash_time = 0
    hash_build_time = 0
    unpack_time = 0
    
    for cx, cz, chunk_data in chunks:
        raw = chunk_data.decompress()
        if not raw:
            continue
        
        _, nbt = parse_nbt(raw, compressed=False)
        level = nbt.get('Level', nbt)
        sections = level.get('Sections', level.get('sections', []))
        
        for section in sections:
            palette = section.get('Palette', section.get('palette', []))
            block_states = section.get('BlockStates')
            
            if not block_states and 'block_states' in section:
                bs = section['block_states']
                if isinstance(bs, dict):
                    palette = bs.get('palette', [])
                    block_states = bs.get('data')
            
            if palette and block_states:
                # Time decode_block_states
                t0 = time.perf_counter()
                blocks = decode_block_states(palette, block_states)
                decode_time += time.perf_counter() - t0
                
                # Time decode_block_states_hashed
                t0 = time.perf_counter()
                hashes, _ = decode_block_states_hashed(palette, block_states)
                hash_time += time.perf_counter() - t0
                
                # Time just building hash table
                from dragonbackup.chunk_diff import _hash_block_state
                t0 = time.perf_counter()
                hash_table = {_hash_block_state(p): i for i, p in enumerate(palette)}
                hash_build_time += time.perf_counter() - t0
                
                sections_processed += 1
                if sections_processed >= max_sections:
                    break
        
        if sections_processed >= max_sections:
            break
    
    print(f"Sections processed: {sections_processed}")
    if sections_processed > 0:
        print(f"decode_block_states: {decode_time:.3f}s ({decode_time/sections_processed*1000:.2f}ms/section)")
        print(f"decode_block_states_hashed: {hash_time:.3f}s ({hash_time/sections_processed*1000:.2f}ms/section)")
        print(f"hash_table_build: {hash_build_time:.3f}s ({hash_build_time/sections_processed*1000:.2f}ms/section)")
    else:
        print("(No block sections found - older format without palette)")


def find_region_files(world_path: str) -> list:
    """Find all region files in a world."""
    regions = []
    region_dir = os.path.join(world_path, 'region')
    if os.path.exists(region_dir):
        for f in os.listdir(region_dir):
            if f.endswith('.mca'):
                regions.append(os.path.join(region_dir, f))
    return regions


def find_first_world_with_regions(base_path: str) -> list:
    """Find region files from the first world subdirectory that has them."""
    if not os.path.exists(base_path):
        return []
    
    # Check if this path directly has a region folder
    regions = find_region_files(base_path)
    if regions:
        return regions
    
    # Otherwise look in subdirectories (numbered world versions)
    for subdir in sorted(os.listdir(base_path)):
        subpath = os.path.join(base_path, subdir)
        if os.path.isdir(subpath):
            regions = find_region_files(subpath)
            if regions:
                print(f"Using world: {subpath}")
                return regions
    return []


def profile_detailed_diff(region_path: str, max_chunks: int = 20):
    """Profile diff computation in detail with cProfile."""
    rf = RegionFile(region_path)
    chunks = list(rf.iter_chunks())[:max_chunks]
    
    print(f"\n=== Detailed diff profile for {os.path.basename(region_path)} ===")
    
    # Parse all chunks first
    parsed = []
    for cx, cz, chunk_data in chunks:
        raw = chunk_data.decompress()
        if raw:
            _, nbt = parse_nbt(raw, compressed=False)
            canon = canonicalize_chunk_level2(nbt)
            parsed.append(canon)
    
    if len(parsed) < 2:
        print("Not enough chunks to profile diffs")
        return
    
    # Profile diff computation with cProfile
    pr = cProfile.Profile()
    pr.enable()
    
    for i in range(1, len(parsed)):
        ops = compute_nbt_diff(parsed[i-1], parsed[i])
    
    pr.disable()
    s = io.StringIO()
    ps = pstats.Stats(pr, stream=s).sort_stats('cumulative')
    ps.print_stats(30)
    print(s.getvalue())


def profile_validation_style(region_path: str, max_chunks: int = 30):
    """Profile operations similar to validation (parse + canonicalize + compare)."""
    rf = RegionFile(region_path)
    chunks = list(rf.iter_chunks())[:max_chunks]
    
    print(f"\n=== Validation-style profile for {os.path.basename(region_path)} ({len(chunks)} chunks) ===")
    
    timings = {
        'decompress': 0,
        'parse_nbt': 0,
        'canonicalize_l2': 0,
        'hash_chunk': 0,
    }
    
    for cx, cz, chunk_data in chunks:
        t0 = time.perf_counter()
        raw = chunk_data.decompress()
        timings['decompress'] += time.perf_counter() - t0
        
        if not raw:
            continue
        
        t0 = time.perf_counter()
        _, nbt = parse_nbt(raw, compressed=False)
        timings['parse_nbt'] += time.perf_counter() - t0
        
        t0 = time.perf_counter()
        canon = canonicalize_chunk_level2(nbt)
        timings['canonicalize_l2'] += time.perf_counter() - t0
        
        # Simulate hashing the canonicalized chunk
        from dragonbackup.nbt import serialize_nbt
        import hashlib
        t0 = time.perf_counter()
        data = serialize_nbt('', canon, compress=False)
        h = hashlib.blake2b(data, digest_size=16).hexdigest()
        timings['hash_chunk'] += time.perf_counter() - t0
    
    total = sum(timings.values())
    print(f"\nTiming breakdown ({len(chunks)} chunks):")
    for name, t in sorted(timings.items(), key=lambda x: -x[1]):
        pct = (t / total * 100) if total > 0 else 0
        print(f"  {name:20s}: {t:.3f}s ({pct:.1f}%)")
    print(f"  {'TOTAL':20s}: {total:.3f}s")
    print(f"  Per chunk avg: {total/len(chunks)*1000:.1f}ms")


def profile_real_diff_between_versions(base_path: str):
    """Profile actual diff between two versions of the same world."""
    import glob
    
    # Find numbered world versions
    subdirs = sorted([d for d in os.listdir(base_path) 
                      if os.path.isdir(os.path.join(base_path, d)) and not d.startswith('.')])
    
    if len(subdirs) < 2:
        print(f"Need at least 2 world versions in {base_path}")
        return
    
    # Use first two versions
    world1 = os.path.join(base_path, subdirs[0])
    world2 = os.path.join(base_path, subdirs[1])
    
    print(f"\n=== Comparing {subdirs[0]} vs {subdirs[1]} ===")
    
    regions1 = find_region_files(world1)
    regions2 = find_region_files(world2)
    
    if not regions1 or not regions2:
        print("Could not find regions in both worlds")
        return
    
    # Find common region files
    r1_names = {os.path.basename(r): r for r in regions1}
    r2_names = {os.path.basename(r): r for r in regions2}
    common = set(r1_names.keys()) & set(r2_names.keys())
    
    if not common:
        print("No common region files")
        return
    
    region_name = sorted(common)[0]
    rf1 = RegionFile(r1_names[region_name])
    rf2 = RegionFile(r2_names[region_name])
    
    print(f"Using region: {region_name}")
    
    # Build chunk maps
    chunks1 = {(cx, cz): chunk_data for cx, cz, chunk_data in rf1.iter_chunks()}
    chunks2 = {(cx, cz): chunk_data for cx, cz, chunk_data in rf2.iter_chunks()}
    
    common_chunks = set(chunks1.keys()) & set(chunks2.keys())
    print(f"Common chunks: {len(common_chunks)}")
    
    timings = {
        'decompress': 0,
        'parse_nbt': 0,
        'canonicalize': 0,
        'diff': 0,
    }
    
    diff_ops_total = 0
    chunks_with_changes = 0
    
    for coords in list(common_chunks)[:50]:  # Limit to 50 chunks
        c1, c2 = chunks1[coords], chunks2[coords]
        
        t0 = time.perf_counter()
        raw1 = c1.decompress()
        raw2 = c2.decompress()
        timings['decompress'] += time.perf_counter() - t0
        
        if not raw1 or not raw2:
            continue
        
        t0 = time.perf_counter()
        _, nbt1 = parse_nbt(raw1, compressed=False)
        _, nbt2 = parse_nbt(raw2, compressed=False)
        timings['parse_nbt'] += time.perf_counter() - t0
        
        t0 = time.perf_counter()
        canon1 = canonicalize_chunk_level2(nbt1)
        canon2 = canonicalize_chunk_level2(nbt2)
        timings['canonicalize'] += time.perf_counter() - t0
        
        t0 = time.perf_counter()
        ops = compute_nbt_diff(canon1, canon2)
        timings['diff'] += time.perf_counter() - t0
        
        if ops:
            chunks_with_changes += 1
            diff_ops_total += len(ops)
    
    total = sum(timings.values())
    print(f"\nTiming breakdown (comparing {min(50, len(common_chunks))} chunks):")
    for name, t in sorted(timings.items(), key=lambda x: -x[1]):
        pct = (t / total * 100) if total > 0 else 0
        print(f"  {name:20s}: {t:.3f}s ({pct:.1f}%)")
    print(f"  {'TOTAL':20s}: {total:.3f}s")
    print(f"  Chunks with changes: {chunks_with_changes}")
    print(f"  Total diff ops: {diff_ops_total}")


if __name__ == '__main__':
    # Test paths - these contain numbered subdirectories with actual worlds
    world_1_14 = "Sample Worlds/Tests/vanilla-1.14.1"
    world_1_7 = "Sample Worlds/Tests/the-1710-pack"
    
    # Find a region file from each
    regions_1_14 = find_first_world_with_regions(world_1_14)
    regions_1_7 = find_first_world_with_regions(world_1_7)
    
    if regions_1_14:
        print("\n" + "="*60)
        print("MINECRAFT 1.14.1 WORLD")
        print("="*60)
        profile_region_backup(regions_1_14[0])
        profile_decode_blocks(regions_1_14[0])
        profile_validation_style(regions_1_14[0])
        profile_real_diff_between_versions(world_1_14)
    else:
        print(f"No region files found in {world_1_14}")
    
    if regions_1_7:
        print("\n" + "="*60)
        print("MINECRAFT 1.7.10 WORLD")
        print("="*60)
        profile_region_backup(regions_1_7[0])
        profile_decode_blocks(regions_1_7[0])
        profile_validation_style(regions_1_7[0])
        profile_real_diff_between_versions(world_1_7)
    else:
        print(f"No region files found in {world_1_7}")
