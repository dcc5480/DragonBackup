#!/usr/bin/env python3
"""Investigate why chunks are 'updated' rather than 'diffed' during backups."""

import sys
import os
import random
sys.path.insert(0, 'src')

from pathlib import Path
from mcbackup.region import RegionFile
from mcbackup.nbt import parse_nbt
from mcbackup.hashing import decompress_chunk_blob, hash_bytes
from mcbackup.chunk_diff import (
    compute_chunk_diff, canonicalize_chunk_level2, 
    decode_block_states_hashed, is_nbt_data, serialize_diff, DiffOperation
)


def analyze_region_changes(region_path1: str, region_path2: str, max_chunks: int = 20, diff_threshold: float = 0.5, detailed_sample: int = 0):
    """Analyze what changed between two versions of a region file.
    
    Args:
        region_path1: Path to first region file
        region_path2: Path to second region file
        max_chunks: Maximum chunks to analyze (unused, kept for compatibility)
        diff_threshold: Threshold for diff efficiency
        detailed_sample: Number of inefficient diffs to analyze in detail (0 = none)
    """
    
    print(f"\n{'='*70}")
    print(f"Analyzing region changes:")
    print(f"  V1: {region_path1}")
    print(f"  V2: {region_path2}")
    print(f"  Diff threshold: {diff_threshold:.0%}")
    print(f"{'='*70}\n")
    
    region1 = RegionFile(Path(region_path1))
    region2 = RegionFile(Path(region_path2))
    
    # Build chunk lookup for region1
    chunks1 = {}
    for x, z, chunk in region1.iter_chunks():
        chunks1[(x, z)] = chunk.get_raw_blob()
    
    # Compare with region2
    identical = 0
    changed = 0
    new_in_v2 = 0
    analyzed = 0
    
    diff_efficient = 0
    diff_inefficient = 0
    
    # Track patterns
    change_patterns = {}
    diff_ratios = []
    
    # Track inefficient diffs for detailed analysis
    inefficient_chunks = []  # (x, z, blob1, blob2, diff, ratio)
    
    for x, z, chunk in region2.iter_chunks():
        blob2 = chunk.get_raw_blob()
        blob1 = chunks1.get((x, z))
        
        if blob1 is None:
            new_in_v2 += 1
            continue
        
        # Check if bit-identical
        if hash_bytes(blob1) == hash_bytes(blob2):
            identical += 1
            continue
        
        changed += 1
        analyzed += 1
        
        # Decompress and parse
        raw1 = decompress_chunk_blob(blob1)
        raw2 = decompress_chunk_blob(blob2)
        
        if not raw1 or not raw2:
            continue
        
        nbt1_result = parse_nbt(raw1)
        nbt2_result = parse_nbt(raw2)
        
        # parse_nbt returns (name, value) tuple
        nbt1 = nbt1_result[1] if isinstance(nbt1_result, tuple) else nbt1_result
        nbt2 = nbt2_result[1] if isinstance(nbt2_result, tuple) else nbt2_result
        
        if not nbt1 or not nbt2:
            print("  Could not parse NBT")
            continue
        
        # Get Level compound
        level1 = nbt1.get('Level', nbt1)
        level2 = nbt2.get('Level', nbt2)
        
        # Identify change pattern
        changes = []
        
        status1 = level1.get('Status', 'unknown')
        status2 = level2.get('Status', 'unknown')
        if status1 != status2:
            changes.append(f"Status:{status1}->{status2}")
        
        sections1 = level1.get('Sections', [])
        sections2 = level2.get('Sections', [])
        if len(sections1) != len(sections2):
            changes.append(f"Sections:{len(sections1)}->{len(sections2)}")
        
        # Check for new heightmaps
        hm1 = level1.get('Heightmaps', {})
        hm2 = level2.get('Heightmaps', {})
        new_hm = set(hm2.keys()) - set(hm1.keys())
        if new_hm:
            changes.append(f"NewHeightmaps:{','.join(sorted(new_hm))}")
        
        # Check biomes change
        biomes1 = level1.get('Biomes')
        biomes2 = level2.get('Biomes')
        if biomes1 is not None and biomes2 is not None:
            if len(getattr(biomes1, 'data', [])) != len(getattr(biomes2, 'data', [])):
                changes.append(f"BiomesSize:{len(getattr(biomes1, 'data', []))}->{len(getattr(biomes2, 'data', []))}")
        elif biomes1 is None and biomes2 is not None:
            changes.append("BiomesAdded")
        
        pattern = ";".join(changes) if changes else "Other"
        change_patterns[pattern] = change_patterns.get(pattern, 0) + 1
        
        # Compute diff efficiency
        diff = compute_chunk_diff(blob1, blob2, f"test:{x},{z}", use_level2=True)
        if diff:
            diff_size = len(diff.serialized)
            full_size = len(blob2)
            ratio = diff_size / full_size
            diff_ratios.append(ratio)
            
            if ratio < diff_threshold:
                diff_efficient += 1
            else:
                diff_inefficient += 1
                # Store for potential detailed analysis
                if detailed_sample > 0:
                    inefficient_chunks.append((x, z, blob1, blob2, diff, ratio))
    
    print(f"\n{'='*70}")
    print(f"Summary:")
    print(f"  Identical chunks: {identical}")
    print(f"  Changed chunks: {changed}")
    print(f"  New in V2: {new_in_v2}")
    print(f"  Diff efficient (<{diff_threshold:.0%}): {diff_efficient}")
    print(f"  Diff inefficient (>={diff_threshold:.0%}): {diff_inefficient}")
    
    if diff_ratios:
        avg_ratio = sum(diff_ratios) / len(diff_ratios)
        min_ratio = min(diff_ratios)
        max_ratio = max(diff_ratios)
        print(f"\nDiff ratio stats:")
        print(f"  Average: {avg_ratio:.1%}")
        print(f"  Min: {min_ratio:.1%}")
        print(f"  Max: {max_ratio:.1%}")
    
    if change_patterns:
        print(f"\nChange patterns (top 10):")
        sorted_patterns = sorted(change_patterns.items(), key=lambda x: x[1], reverse=True)
        for pattern, count in sorted_patterns[:10]:
            print(f"  {count:4d} chunks: {pattern}")
    
    # Detailed analysis of sampled inefficient diffs
    if detailed_sample > 0 and inefficient_chunks:
        print(f"\n{'='*70}")
        print(f"Detailed analysis of {min(detailed_sample, len(inefficient_chunks))} randomly sampled inefficient diffs:")
        print(f"{'='*70}")
        
        # Randomly sample
        sample = random.sample(inefficient_chunks, min(detailed_sample, len(inefficient_chunks)))
        
        for x, z, blob1, blob2, diff, ratio in sample:
            print(f"\n--- Chunk ({x}, {z}) - Diff ratio: {ratio:.1%} ---")
            print(f"  Full size: {len(blob2)} bytes")
            print(f"  Diff size: {len(diff.serialized)} bytes")
            print(f"  Operations: {len(diff.operations)}")
            
            # Analyze operations by type and size
            op_stats = {}
            op_sizes = {}
            
            for path, op_type, value in diff.operations:
                op_name = op_type.value
                op_stats[op_name] = op_stats.get(op_name, 0) + 1
                
                # Estimate size contribution
                size = 0
                if isinstance(value, dict):
                    size = len(str(value))  # Rough estimate
                elif isinstance(value, (list, tuple)):
                    size = len(str(value))
                elif isinstance(value, bytes):
                    size = len(value)
                elif isinstance(value, str):
                    size = len(value)
                else:
                    size = len(str(value))
                
                op_sizes[op_name] = op_sizes.get(op_name, 0) + size
            
            print(f"\n  Operation breakdown:")
            for op_name in sorted(op_stats.keys(), key=lambda k: op_sizes.get(k, 0), reverse=True):
                count = op_stats[op_name]
                size = op_sizes[op_name]
                print(f"    {op_name:15s}: {count:4d} ops, ~{size:7d} bytes")
            
            # Show top 5 largest operations
            print(f"\n  Top 5 largest operations:")
            ops_with_size = []
            for path, op_type, value in diff.operations:
                size = 0
                if isinstance(value, dict):
                    size = len(str(value))
                elif isinstance(value, (list, tuple)):
                    size = len(str(value))
                elif isinstance(value, bytes):
                    size = len(value)
                elif isinstance(value, str):
                    size = len(value)
                else:
                    size = len(str(value))
                ops_with_size.append((size, path, op_type, value))
            
            # Sort by size only (first element of tuple)
            ops_with_size.sort(key=lambda x: x[0], reverse=True)
            for size, path, op_type, value in ops_with_size[:5]:
                path_str = '/'.join(str(p) for p in path)
                value_summary = ""
                if isinstance(value, dict):
                    value_summary = f"dict with {len(value)} keys: {list(value.keys())[:3]}"
                elif isinstance(value, (list, tuple)):
                    value_summary = f"list with {len(value)} items"
                elif isinstance(value, bytes):
                    value_summary = f"{len(value)} bytes"
                elif value is not None:
                    value_summary = repr(value)[:60]
                print(f"    {op_type.value:12s} {path_str:30s} ~{size:6d}b  {value_summary}")
    
    print(f"\n{'='*70}")


if __name__ == '__main__':
    import sys
    
    if len(sys.argv) >= 3:
        # Command line arguments: region1 region2 [threshold] [sample_size]
        region1 = sys.argv[1]
        region2 = sys.argv[2]
        threshold = float(sys.argv[3]) if len(sys.argv) >= 4 else 0.5
        sample_size = int(sys.argv[4]) if len(sys.argv) >= 5 else 0
        analyze_region_changes(region1, region2, max_chunks=999999, diff_threshold=threshold, detailed_sample=sample_size)
    else:
        # Default: 1.14.1 test with detailed analysis
        base = "Sample Worlds/Tests/vanilla-1.14.1"
        analyze_region_changes(
            f"{base}/Test-1_14_1-0/DIM-1/region/r.-1.-1.mca",
            f"{base}/Test-1_14_1-1/DIM-1/region/r.-1.-1.mca",
            max_chunks=999999,
            diff_threshold=0.6,
            detailed_sample=5
        )
