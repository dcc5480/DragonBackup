#!/usr/bin/env python3
"""
Analyze determinism after normalizing tick-dependent fields.

Normalizes:
- LastUpdate (per-chunk server tick counter)
- TileTicks[].t / LiquidTicks[].t (relative tick countdowns)
- InhabitedTime (always 0 for newly generated chunks)

This tells us what the "true" non-determinism is vs what's just tick-offset noise.
"""

import sys
import os
import copy
from pathlib import Path
from collections import Counter

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.region import RegionFile
from dragonbackup.hashing import hash_bytes, decompress_chunk_blob
from dragonbackup.nbt import parse_nbt


def normalize_chunk_nbt(nbt):
    """
    Normalize tick-dependent fields so we can compare structural content.
    Returns a deep copy with normalized fields.
    """
    nbt = copy.deepcopy(nbt)
    level = nbt.get('Level', nbt)
    
    # Zero out tick-count-dependent fields
    level['LastUpdate'] = 0
    level['InhabitedTime'] = 0
    
    # Normalize TileTicks: zero out 't' field (tick countdown relative to server time)
    for tick_field in ('TileTicks', 'LiquidTicks'):
        ticks = level.get(tick_field, [])
        if isinstance(ticks, list):
            for tick in ticks:
                if isinstance(tick, dict) and 't' in tick:
                    tick['t'] = 0
    
    return nbt


def values_equal(v1, v2):
    """Deep equality check for NBT values."""
    if type(v1) != type(v2):
        return False
    if isinstance(v1, dict):
        if set(v1.keys()) != set(v2.keys()):
            return False
        return all(values_equal(v1[k], v2[k]) for k in v1.keys())
    if isinstance(v1, list):
        if len(v1) != len(v2):
            return False
        return all(values_equal(a, b) for a, b in zip(v1, v2))
    if hasattr(v1, 'data') and hasattr(v2, 'data'):
        return v1.data == v2.data
    return v1 == v2


def analyze(world1, world2):
    regions1 = {str(m.relative_to(world1)): str(m) for m in Path(world1).rglob("*.mca") if 'region' in str(m)}
    regions2 = {str(m.relative_to(world2)): str(m) for m in Path(world2).rglob("*.mca") if 'region' in str(m)}
    
    total = 0
    raw_identical = 0
    normalized_identical = 0
    still_different = 0
    
    field_counts = Counter()
    sample_diffs = []
    
    for region_key in sorted(set(regions1.keys()) & set(regions2.keys())):
        r1 = RegionFile(regions1[region_key])
        r2 = RegionFile(regions2[region_key])
        
        chunks1 = {(x, z): c.get_raw_blob() for x, z, c in r1.iter_chunks()}
        chunks2 = {(x, z): c.get_raw_blob() for x, z, c in r2.iter_chunks()}
        
        for key in sorted(set(chunks1.keys()) & set(chunks2.keys())):
            total += 1
            b1, b2 = chunks1[key], chunks2[key]
            
            if hash_bytes(b1) == hash_bytes(b2):
                raw_identical += 1
                normalized_identical += 1
                continue
            
            # Parse and normalize
            raw1 = decompress_chunk_blob(b1)
            raw2 = decompress_chunk_blob(b2)
            if not raw1 or not raw2:
                still_different += 1
                continue
            
            _, nbt1 = parse_nbt(raw1, compressed=False)
            _, nbt2 = parse_nbt(raw2, compressed=False)
            
            norm1 = normalize_chunk_nbt(nbt1)
            norm2 = normalize_chunk_nbt(nbt2)
            
            if values_equal(norm1, norm2):
                normalized_identical += 1
            else:
                still_different += 1
                
                # Find what still differs
                level1 = norm1.get('Level', norm1)
                level2 = norm2.get('Level', norm2)
                
                diff_fields = []
                for k in sorted(set(level1.keys()) | set(level2.keys())):
                    v1 = level1.get(k)
                    v2 = level2.get(k)
                    if v1 is None or v2 is None:
                        diff_fields.append(k)
                    elif not values_equal(v1, v2):
                        diff_fields.append(k)
                        field_counts[k] += 1
                
                if len(sample_diffs) < 10:
                    sample_diffs.append((key, region_key, diff_fields, level1, level2))
    
    # Results
    print("=" * 70)
    print("NORMALIZED DETERMINISM ANALYSIS")
    print("=" * 70)
    print(f"Total chunks: {total}")
    print(f"Raw identical: {raw_identical} ({100*raw_identical/max(total,1):.1f}%)")
    print(f"Identical after normalization: {normalized_identical} ({100*normalized_identical/max(total,1):.1f}%)")
    print(f"Still different: {still_different} ({100*still_different/max(total,1):.1f}%)")
    print(f"\nNormalization recovered: {normalized_identical - raw_identical} chunks")
    
    if still_different > 0:
        print(f"\nRemaining non-deterministic fields (among {still_different} chunks):")
        for field, count in field_counts.most_common(20):
            pct = 100 * count / still_different
            print(f"  {field}: {count} ({pct:.0f}%)")
    
    if sample_diffs:
        print(f"\nSample remaining differences:")
        print("-" * 70)
        for (cx, cz), region_key, diff_fields, level1, level2 in sample_diffs[:5]:
            print(f"\nChunk ({cx}, {cz}) in {region_key}:")
            print(f"  Differing fields: {diff_fields}")
            
            for field in diff_fields:
                v1 = level1.get(field)
                v2 = level2.get(field)
                
                if field == 'Sections' and isinstance(v1, list) and isinstance(v2, list):
                    if len(v1) != len(v2):
                        print(f"  {field}: different section count {len(v1)} vs {len(v2)}")
                    else:
                        for i, (s1, s2) in enumerate(zip(v1, v2)):
                            if isinstance(s1, dict) and isinstance(s2, dict):
                                y = s1.get('Y', i)
                                for k in sorted(set(s1.keys()) | set(s2.keys())):
                                    sv1 = s1.get(k)
                                    sv2 = s2.get(k)
                                    if not values_equal(sv1, sv2):
                                        if hasattr(sv1, 'data') and hasattr(sv2, 'data'):
                                            import numpy as np
                                            if len(sv1.data) != len(sv2.data):
                                                print(f"  Y={y}.{k}: different length {len(sv1.data)} vs {len(sv2.data)} ({type(sv1).__name__})")
                                            else:
                                                if isinstance(sv1.data, bytes):
                                                    a1 = np.frombuffer(sv1.data, dtype=np.uint8)
                                                    a2 = np.frombuffer(sv2.data, dtype=np.uint8)
                                                else:
                                                    a1 = np.asarray(sv1.data)
                                                    a2 = np.asarray(sv2.data)
                                                dc = np.count_nonzero(a1 != a2)
                                                print(f"  Y={y}.{k}: {dc}/{len(a1)} values differ ({type(sv1).__name__})")
                                        elif isinstance(sv1, list) and isinstance(sv2, list):
                                            if len(sv1) != len(sv2):
                                                print(f"  Y={y}.{k}: list len {len(sv1)} vs {len(sv2)}")
                                            else:
                                                dc = sum(1 for a, b in zip(sv1, sv2) if not values_equal(a, b))
                                                print(f"  Y={y}.{k}: {dc}/{len(sv1)} entries differ")
                                        else:
                                            print(f"  Y={y}.{k}: {str(sv1)[:40]} vs {str(sv2)[:40]}")
                elif field == 'TileTicks' and isinstance(v1, list) and isinstance(v2, list):
                    # Even after normalizing t, check what else differs
                    if len(v1) != len(v2):
                        print(f"  {field}: {len(v1)} vs {len(v2)} entries")
                    else:
                        dc = sum(1 for a, b in zip(v1, v2) if not values_equal(a, b))
                        print(f"  {field}: {dc}/{len(v1)} entries differ (after t normalization)")
                        # Show first differing entry
                        for a, b in zip(v1, v2):
                            if isinstance(a, dict) and isinstance(b, dict) and not values_equal(a, b):
                                print(f"    Entry 1: {a}")
                                print(f"    Entry 2: {b}")
                                break
                elif field == 'Entities' and isinstance(v1, list) and isinstance(v2, list):
                    print(f"  {field}: {len(v1)} vs {len(v2)} entities")
                    for e in v1[:3]:
                        if isinstance(e, dict):
                            print(f"    Run1: id={e.get('id','?')}")
                    for e in v2[:3]:
                        if isinstance(e, dict):
                            print(f"    Run2: id={e.get('id','?')}")
                elif field == 'Heightmaps' and isinstance(v1, dict) and isinstance(v2, dict):
                    for hk in sorted(set(v1.keys()) | set(v2.keys())):
                        hv1 = v1.get(hk)
                        hv2 = v2.get(hk)
                        if not values_equal(hv1, hv2):
                            print(f"  Heightmaps.{hk}: differs")
                else:
                    s1 = str(v1)[:60]
                    s2 = str(v2)[:60]
                    print(f"  {field}: {s1} vs {s2}")


if __name__ == "__main__":
    w1 = "tmp/determinism_test/run1/baseline_world"
    w2 = "tmp/determinism_test/run2/baseline_world"
    if len(sys.argv) > 2:
        w1, w2 = sys.argv[1], sys.argv[2]
    analyze(w1, w2)
