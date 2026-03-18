#!/usr/bin/env python3
"""Investigate why chunks are 'updated' rather than 'diffed' during backups."""

import sys
import os
sys.path.insert(0, 'src')

from pathlib import Path
from mcbackup.region import RegionFile
from mcbackup.nbt import parse_nbt
from mcbackup.hashing import decompress_chunk_blob, hash_bytes
from mcbackup.chunk_diff import (
    compute_chunk_diff, canonicalize_chunk_level2, 
    decode_block_states_hashed, is_nbt_data, serialize_diff
)


def analyze_region_changes(region_path1: str, region_path2: str, max_chunks: int = 20):
    """Analyze what changed between two versions of a region file."""
    
    print(f"\n{'='*70}")
    print(f"Analyzing region changes:")
    print(f"  V1: {region_path1}")
    print(f"  V2: {region_path2}")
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
        
        if analyzed >= max_chunks:
            continue
        
        analyzed += 1
        
        # Analyze what changed
        print(f"\n--- Chunk ({x}, {z}) ---")
        
        # Decompress and parse
        raw1 = decompress_chunk_blob(blob1)
        raw2 = decompress_chunk_blob(blob2)
        
        if not raw1 or not raw2:
            print("  Could not decompress")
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
        
        # Compare key fields
        print(f"  Compressed size: {len(blob1)} -> {len(blob2)} ({len(blob2) - len(blob1):+d})")
        print(f"  Raw size: {len(raw1)} -> {len(raw2)} ({len(raw2) - len(raw1):+d})")
        
        # Check status
        status1 = level1.get('Status', level1.get('status', 'unknown'))
        status2 = level2.get('Status', level2.get('status', 'unknown'))
        if status1 != status2:
            print(f"  Status changed: {status1} -> {status2}")
        
        # Check LastUpdate
        last1 = level1.get('LastUpdate', level1.get('LastUpdate', 0))
        last2 = level2.get('LastUpdate', level2.get('LastUpdate', 0))
        if last1 != last2:
            print(f"  LastUpdate changed: {last1} -> {last2}")
        
        # Check InhabitedTime
        inh1 = level1.get('InhabitedTime', 0)
        inh2 = level2.get('InhabitedTime', 0)
        if inh1 != inh2:
            print(f"  InhabitedTime changed: {inh1} -> {inh2}")
        
        # Check sections
        sections1 = level1.get('Sections', level1.get('sections', []))
        sections2 = level2.get('Sections', level2.get('sections', []))
        
        if len(sections1) != len(sections2):
            print(f"  Sections count: {len(sections1)} -> {len(sections2)}")
        
        # Check entities
        ent1 = level1.get('Entities', [])
        ent2 = level2.get('Entities', [])
        if len(ent1) != len(ent2):
            print(f"  Entities: {len(ent1)} -> {len(ent2)}")
        
        # Check tile entities
        tile1 = level1.get('TileEntities', level1.get('block_entities', []))
        tile2 = level2.get('TileEntities', level2.get('block_entities', []))
        if len(tile1) != len(tile2):
            print(f"  TileEntities: {len(tile1)} -> {len(tile2)}")
        
        # Try computing diff and check efficiency
        diff = compute_chunk_diff(blob1, blob2, f"test:{x},{z}", use_level2=True)
        if diff:
            diff_bytes = serialize_diff(diff)
            diff_size = len(diff_bytes)
            full_size = len(blob2)
            ratio = diff_size / full_size
            print(f"  Diff size: {diff_size} bytes ({ratio:.1%} of full)")
            print(f"  Diff ops: {len(diff.operations)}")
            
            # Show all operations with more detail
            for path, op_type, value in diff.operations[:10]:
                path_str = '/'.join(str(p) for p in path)
                value_summary = ""
                if isinstance(value, dict):
                    value_summary = f" (dict with {len(value)} keys: {list(value.keys())[:5]})"
                elif isinstance(value, (list, tuple)):
                    value_summary = f" (list with {len(value)} items)"
                elif isinstance(value, bytes):
                    value_summary = f" ({len(value)} bytes)"
                elif value is not None:
                    value_summary = f" = {repr(value)[:50]}"
                print(f"    {op_type.value}: {path_str}{value_summary}")
            
            if ratio < 0.5:
                diff_efficient += 1
            else:
                diff_inefficient += 1
                print(f"  ** DIFF INEFFICIENT - would store full **")
        else:
            print(f"  Could not compute diff")
    
    print(f"\n{'='*70}")
    print(f"Summary:")
    print(f"  Identical chunks: {identical}")
    print(f"  Changed chunks: {changed}")
    print(f"  New in V2: {new_in_v2}")
    print(f"  Analyzed: {analyzed}")
    print(f"  Diff efficient (<50%): {diff_efficient}")
    print(f"  Diff inefficient (>=50%): {diff_inefficient}")
    print(f"{'='*70}\n")


if __name__ == '__main__':
    # Analyze DIM-1/region/r.-1.-1.mca for vanilla-1.14.1
    base = "Sample Worlds/Tests/vanilla-1.14.1"
    
    analyze_region_changes(
        f"{base}/Test-1_14_1-0/DIM-1/region/r.-1.-1.mca",
        f"{base}/Test-1_14_1-1/DIM-1/region/r.-1.-1.mca",
        max_chunks=20
    )
