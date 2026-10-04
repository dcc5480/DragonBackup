#!/usr/bin/env python3
"""Analyze the determinism test results in detail."""

import sys
import os
from pathlib import Path
from collections import Counter

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.region import RegionFile
from dragonbackup.hashing import hash_bytes, decompress_chunk_blob
from dragonbackup.nbt import parse_nbt

def analyze(world1, world2):
    # Find all region files
    regions1 = {}
    for mca in Path(world1).rglob("*.mca"):
        rel = str(mca.relative_to(world1))
        regions1[rel] = str(mca)
    
    regions2 = {}
    for mca in Path(world2).rglob("*.mca"):
        rel = str(mca.relative_to(world2))
        regions2[rel] = str(mca)
    
    total = 0
    identical = 0
    different = 0
    
    # Track which top-level fields differ
    field_counts = Counter()
    # Track specific non-deterministic patterns
    tick_field_chunks = 0
    inhabited_time_chunks = 0
    last_update_chunks = 0
    other_chunks = 0
    
    # Sample detailed diffs
    sample_diffs = []
    
    for region_key in sorted(set(regions1.keys()) & set(regions2.keys())):
        if 'region' not in region_key:
            continue
        
        r1 = RegionFile(regions1[region_key])
        r2 = RegionFile(regions2[region_key])
        
        chunks1 = {}
        for x, z, chunk in r1.iter_chunks():
            chunks1[(x, z)] = chunk.get_raw_blob()
        
        chunks2 = {}
        for x, z, chunk in r2.iter_chunks():
            chunks2[(x, z)] = chunk.get_raw_blob()
        
        for key in sorted(set(chunks1.keys()) & set(chunks2.keys())):
            total += 1
            b1, b2 = chunks1[key], chunks2[key]
            
            if hash_bytes(b1) == hash_bytes(b2):
                identical += 1
                continue
            
            different += 1
            
            # Deep analysis
            raw1 = decompress_chunk_blob(b1)
            raw2 = decompress_chunk_blob(b2)
            if not raw1 or not raw2:
                continue
            
            _, nbt1 = parse_nbt(raw1, compressed=False)
            _, nbt2 = parse_nbt(raw2, compressed=False)
            
            level1 = nbt1.get('Level', nbt1)
            level2 = nbt2.get('Level', nbt2)
            
            # Check each top-level field
            diff_fields = []
            has_tick = False
            has_inhabited = False
            has_last_update = False
            has_other = False
            
            all_keys = set(level1.keys()) | set(level2.keys())
            for k in sorted(all_keys):
                v1 = level1.get(k)
                v2 = level2.get(k)
                
                if v1 is None or v2 is None:
                    diff_fields.append(k)
                    has_other = True
                    continue
                
                # Compare values
                same = _values_equal(v1, v2)
                if not same:
                    diff_fields.append(k)
                    field_counts[k] += 1
                    
                    if k in ('TileTicks', 'LiquidTicks', 'ToBeTicked', 'PostProcessing',
                             'LiquidsToBeTicked'):
                        has_tick = True
                    elif k == 'InhabitedTime':
                        has_inhabited = True
                    elif k == 'LastUpdate':
                        has_last_update = True
                    else:
                        has_other = True
            
            if has_tick:
                tick_field_chunks += 1
            if has_inhabited:
                inhabited_time_chunks += 1
            if has_last_update:
                last_update_chunks += 1
            if has_other:
                other_chunks += 1
            
            # Collect samples
            if len(sample_diffs) < 5:
                sample_diffs.append((key, region_key, diff_fields, level1, level2))
    
    # Print results
    print("=" * 70)
    print("DETERMINISM ANALYSIS")
    print("=" * 70)
    print(f"Total chunks compared: {total}")
    print(f"Identical: {identical} ({100*identical/max(total,1):.1f}%)")
    print(f"Different: {different} ({100*different/max(total,1):.1f}%)")
    
    print(f"\nNon-deterministic field categories (among {different} differing chunks):")
    print(f"  Tick-related (TileTicks, LiquidTicks, etc.): {tick_field_chunks}")
    print(f"  InhabitedTime: {inhabited_time_chunks}")
    print(f"  LastUpdate: {last_update_chunks}")
    print(f"  Other fields: {other_chunks}")
    
    print(f"\nTop-level field difference counts:")
    for field, count in field_counts.most_common(20):
        pct = 100 * count / different
        print(f"  {field}: {count} ({pct:.0f}%)")
    
    # Detailed samples
    print(f"\n{'=' * 70}")
    print("SAMPLE DIFF DETAILS")
    print("=" * 70)
    
    for (cx, cz), region_key, diff_fields, level1, level2 in sample_diffs:
        print(f"\nChunk ({cx}, {cz}) in {region_key}:")
        print(f"  Differing fields: {diff_fields}")
        
        for field in diff_fields:
            v1 = level1.get(field)
            v2 = level2.get(field)
            
            if field == 'InhabitedTime':
                print(f"  {field}: {v1} vs {v2}")
            elif field == 'LastUpdate':
                print(f"  {field}: {v1} vs {v2}")
            elif field in ('TileTicks', 'LiquidTicks'):
                len1 = len(v1) if isinstance(v1, list) else '?'
                len2 = len(v2) if isinstance(v2, list) else '?'
                print(f"  {field}: {len1} entries vs {len2} entries")
                if isinstance(v1, list) and isinstance(v2, list):
                    # Check if same ticks but different 't' values
                    if len(v1) == len(v2) and len(v1) > 0:
                        same_pos = 0
                        diff_t = 0
                        diff_other = 0
                        for t1, t2 in zip(v1, v2):
                            if isinstance(t1, dict) and isinstance(t2, dict):
                                pos_same = (t1.get('x') == t2.get('x') and 
                                          t1.get('y') == t2.get('y') and 
                                          t1.get('z') == t2.get('z') and
                                          t1.get('i') == t2.get('i'))
                                if pos_same:
                                    same_pos += 1
                                    if t1.get('t') != t2.get('t'):
                                        diff_t += 1
                                    elif t1.get('p') != t2.get('p'):
                                        diff_other += 1
                                else:
                                    diff_other += 1
                        print(f"    Same position: {same_pos}/{len(v1)}")
                        print(f"    Only 't' (tick count) differs: {diff_t}")
                        print(f"    Other differences: {diff_other}")
                        if len(v1) > 0 and isinstance(v1[0], dict):
                            print(f"    Sample tick 1: t={v1[0].get('t')}")
                            print(f"    Sample tick 2: t={v2[0].get('t')}")
            elif field in ('Sections', 'Heightmaps'):
                # Check if block data or just metadata differs
                if field == 'Sections' and isinstance(v1, list) and isinstance(v2, list):
                    sec_diff = _compare_sections(v1, v2)
                    print(f"  {field}: {sec_diff}")
                else:
                    print(f"  {field}: differs (complex structure)")
            else:
                s1 = str(v1)[:80]
                s2 = str(v2)[:80]
                print(f"  {field}: {s1}")
                print(f"       vs: {s2}")


def _values_equal(v1, v2):
    """Compare two NBT values for equality."""
    if type(v1) != type(v2):
        return False
    if isinstance(v1, dict):
        if set(v1.keys()) != set(v2.keys()):
            return False
        return all(_values_equal(v1[k], v2[k]) for k in v1.keys())
    if isinstance(v1, list):
        if len(v1) != len(v2):
            return False
        return all(_values_equal(a, b) for a, b in zip(v1, v2))
    if hasattr(v1, 'data') and hasattr(v2, 'data'):
        return v1.data == v2.data
    return v1 == v2


def _compare_sections(s1, s2):
    """Compare section lists and identify what differs."""
    if len(s1) != len(s2):
        return f"different count: {len(s1)} vs {len(s2)}"
    
    diffs = []
    for i, (sec1, sec2) in enumerate(zip(s1, s2)):
        if isinstance(sec1, dict) and isinstance(sec2, dict):
            y = sec1.get('Y', i)
            for k in set(sec1.keys()) | set(sec2.keys()):
                if not _values_equal(sec1.get(k), sec2.get(k)):
                    diffs.append(f"Y={y}.{k}")
    
    if diffs:
        return f"{len(diffs)} sub-fields differ: {diffs[:5]}{'...' if len(diffs) > 5 else ''}"
    return "identical"


if __name__ == "__main__":
    w1 = "tmp/determinism_test/run1/baseline_world"
    w2 = "tmp/determinism_test/run2/baseline_world"
    
    if len(sys.argv) > 2:
        w1, w2 = sys.argv[1], sys.argv[2]
    
    analyze(w1, w2)
