#!/usr/bin/env python3
"""Analyze biome differences between determinism test runs in detail."""

import sys
import os
from pathlib import Path

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.region import RegionFile
from dragonbackup.hashing import hash_bytes, decompress_chunk_blob
from dragonbackup.nbt import parse_nbt

def analyze_biome_diffs(world1, world2):
    """Find and analyze all chunks where Biomes differ."""
    
    regions1 = {}
    for mca in Path(world1).rglob("*.mca"):
        rel = str(mca.relative_to(world1))
        if 'region' in rel:
            regions1[rel] = str(mca)
    
    regions2 = {}
    for mca in Path(world2).rglob("*.mca"):
        rel = str(mca.relative_to(world2))
        if 'region' in rel:
            regions2[rel] = str(mca)
    
    biome_diff_count = 0
    
    for region_key in sorted(set(regions1.keys()) & set(regions2.keys())):
        r1 = RegionFile(regions1[region_key])
        r2 = RegionFile(regions2[region_key])
        
        chunks1 = {}
        for x, z, chunk in r1.iter_chunks():
            chunks1[(x, z)] = chunk.get_raw_blob()
        
        chunks2 = {}
        for x, z, chunk in r2.iter_chunks():
            chunks2[(x, z)] = chunk.get_raw_blob()
        
        for key in sorted(set(chunks1.keys()) & set(chunks2.keys())):
            b1, b2 = chunks1[key], chunks2[key]
            
            if hash_bytes(b1) == hash_bytes(b2):
                continue
            
            raw1 = decompress_chunk_blob(b1)
            raw2 = decompress_chunk_blob(b2)
            if not raw1 or not raw2:
                continue
            
            _, nbt1 = parse_nbt(raw1, compressed=False)
            _, nbt2 = parse_nbt(raw2, compressed=False)
            
            level1 = nbt1.get('Level', nbt1)
            level2 = nbt2.get('Level', nbt2)
            
            biomes1 = level1.get('Biomes')
            biomes2 = level2.get('Biomes')
            
            if biomes1 is None and biomes2 is None:
                continue
            
            # Compare biomes
            data1 = biomes1.data if hasattr(biomes1, 'data') else biomes1
            data2 = biomes2.data if hasattr(biomes2, 'data') else biomes2
            
            if data1 == data2:
                continue
            
            biome_diff_count += 1
            cx, cz = key
            
            print(f"\n{'=' * 60}")
            print(f"Chunk ({cx}, {cz}) in {region_key}")
            print(f"{'=' * 60}")
            
            print(f"  Biomes type: {type(biomes1).__name__}")
            
            if hasattr(biomes1, 'data') and hasattr(biomes2, 'data'):
                d1 = biomes1.data
                d2 = biomes2.data
                
                print(f"  Length: {len(d1)} vs {len(d2)}")
                
                if len(d1) != len(d2):
                    print(f"  DIFFERENT LENGTHS!")
                    continue
                
                # For IntArray biomes (1.14+), each value is a biome ID
                # Count differences
                import numpy as np
                if isinstance(d1, bytes):
                    arr1 = np.frombuffer(d1, dtype=np.int8)
                    arr2 = np.frombuffer(d2, dtype=np.int8)
                else:
                    arr1 = np.asarray(d1)
                    arr2 = np.asarray(d2)
                
                diff_mask = arr1 != arr2
                diff_count = np.count_nonzero(diff_mask)
                diff_indices = np.where(diff_mask)[0]
                
                print(f"  Differences: {diff_count}/{len(arr1)}")
                
                # Show the actual differences
                for idx in diff_indices[:20]:
                    v1 = int(arr1[idx])
                    v2 = int(arr2[idx])
                    print(f"    Index {idx}: {v1} vs {v2}")
                
                if diff_count > 20:
                    print(f"    ... and {diff_count - 20} more")
                
                # Check if the values are the same but in different order
                sorted1 = sorted(arr1.tolist())
                sorted2 = sorted(arr2.tolist())
                if sorted1 == sorted2:
                    print(f"  NOTE: Same values but different ORDER (semantically equivalent?)")
                else:
                    # Check unique biome IDs
                    unique1 = set(arr1.tolist())
                    unique2 = set(arr2.tolist())
                    print(f"  Unique biome IDs in run1: {sorted(unique1)}")
                    print(f"  Unique biome IDs in run2: {sorted(unique2)}")
                    if unique1 != unique2:
                        print(f"  IDs only in run1: {unique1 - unique2}")
                        print(f"  IDs only in run2: {unique2 - unique1}")
                
                # Check if this chunk also has Section/BlockStates differences
                sections1 = level1.get('Sections', [])
                sections2 = level2.get('Sections', [])
                sec_diffs = []
                if isinstance(sections1, list) and isinstance(sections2, list) and len(sections1) == len(sections2):
                    for s1, s2 in zip(sections1, sections2):
                        if isinstance(s1, dict) and isinstance(s2, dict):
                            y = s1.get('Y', '?')
                            for k in set(s1.keys()) | set(s2.keys()):
                                v1 = s1.get(k)
                                v2 = s2.get(k)
                                if v1 is not None and v2 is not None:
                                    if hasattr(v1, 'data') and hasattr(v2, 'data'):
                                        if v1.data != v2.data:
                                            sec_diffs.append(f"Y={y}.{k}")
                                    elif isinstance(v1, list) and isinstance(v2, list):
                                        if v1 != v2:
                                            sec_diffs.append(f"Y={y}.{k}")
                                    elif v1 != v2:
                                        sec_diffs.append(f"Y={y}.{k}")
                
                if sec_diffs:
                    print(f"  Also has Section diffs: {sec_diffs}")
                
                # Check TileTicks/LiquidTicks
                tt1 = level1.get('TileTicks', [])
                tt2 = level2.get('TileTicks', [])
                lt1 = level1.get('LiquidTicks', [])
                lt2 = level2.get('LiquidTicks', [])
                
                if tt1 != tt2:
                    print(f"  Also has TileTicks diff ({len(tt1)} vs {len(tt2)} entries)")
                if lt1 != lt2:
                    print(f"  Also has LiquidTicks diff ({len(lt1)} vs {len(lt2)} entries)")
            else:
                print(f"  Raw biomes differ (not array type)")
                print(f"  Type1: {type(data1)}, Type2: {type(data2)}")
    
    print(f"\n{'=' * 60}")
    print(f"Total chunks with biome differences: {biome_diff_count}")
    print(f"{'=' * 60}")


if __name__ == "__main__":
    w1 = "tmp/determinism_test/run1/baseline_world"
    w2 = "tmp/determinism_test/run2/baseline_world"
    
    if len(sys.argv) > 2:
        w1, w2 = sys.argv[1], sys.argv[2]
    
    analyze_biome_diffs(w1, w2)
