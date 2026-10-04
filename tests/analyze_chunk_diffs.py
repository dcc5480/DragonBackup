#!/usr/bin/env python
"""Analyze what fields differ between chunks across world versions."""

import sys
import json
from pathlib import Path
from collections import defaultdict

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import load_snapshot
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.nbt import parse_nbt

def deep_diff(d1, d2, path=""):
    """Find all differences between two dicts/values recursively."""
    diffs = []
    
    if type(d1) != type(d2):
        diffs.append((path, f"type: {type(d1).__name__} vs {type(d2).__name__}"))
        return diffs
    
    if isinstance(d1, dict):
        all_keys = set(d1.keys()) | set(d2.keys())
        for key in all_keys:
            new_path = f"{path}.{key}" if path else key
            if key not in d1:
                diffs.append((new_path, "added"))
            elif key not in d2:
                diffs.append((new_path, "removed"))
            else:
                diffs.extend(deep_diff(d1[key], d2[key], new_path))
    elif isinstance(d1, list):
        if len(d1) != len(d2):
            diffs.append((path, f"len: {len(d1)} vs {len(d2)}"))
        else:
            for i, (v1, v2) in enumerate(zip(d1, d2)):
                diffs.extend(deep_diff(v1, v2, f"{path}[{i}]"))
    else:
        if d1 != d2:
            diffs.append((path, f"value: {repr(d1)[:50]} vs {repr(d2)[:50]}"))
    
    return diffs

def main():
    store_path = Path("src/test_backups_agg")
    store = BackupStore(store_path)
    
    # Load all three snapshots
    snapshot_ids = sorted(store.list_snapshots())
    print(f"Found {len(snapshot_ids)} snapshots:")
    for sid in snapshot_ids:
        print(f"  {sid}")
    print()
    
    manifests = [load_snapshot(store, sid) for sid in snapshot_ids]
    
    # Find chunks that exist in all versions
    all_regions = set()
    for m in manifests:
        all_regions.update(m.get('regions', {}).keys())
    
    # Track field differences
    field_diff_counts = defaultdict(int)
    sample_diffs = defaultdict(list)  # Keep a few examples per field
    
    chunks_compared = 0
    chunks_same = 0
    chunks_different = 0
    
    print("Analyzing chunk differences...")
    for region_key in sorted(all_regions):
        # Get chunks for this region in each version
        region_chunks = []
        for m in manifests:
            rc = m.get('regions', {}).get(region_key, {})
            region_chunks.append(rc)
        
        # Find coords present in all versions
        all_coords = set()
        for rc in region_chunks:
            if isinstance(rc, dict):
                all_coords.update(k for k in rc.keys() if not k.startswith('_'))
        
        for coord in sorted(all_coords):
            hashes = []
            for rc in region_chunks:
                h = rc.get(coord) if isinstance(rc, dict) else None
                if h == "=":
                    h = None  # Skip incremental markers
                hashes.append(h)
            
            # Skip if not present in all versions
            if None in hashes:
                continue
            
            chunks_compared += 1
            
            # Check if all hashes are the same
            if len(set(hashes)) == 1:
                chunks_same += 1
                continue
            
            chunks_different += 1
            
            # Load and compare the NORMALIZED chunk data
            from dragonbackup.normalize import normalize_chunk_nbt, NormalizeProfile
            chunk_datas = []
            for h in hashes:
                blob = store.chunks.get(h)
                if blob is None:
                    chunk_datas.append(None)
                    continue
                decompressed = decompress_chunk_blob(blob)
                if decompressed is None:
                    chunk_datas.append(None)
                    continue
                try:
                    _, nbt = parse_nbt(decompressed, compressed=False)
                    # Apply AGGRESSIVE normalization to see what still differs
                    nbt = normalize_chunk_nbt(nbt, NormalizeProfile.AGGRESSIVE)
                    chunk_datas.append(nbt)
                except:
                    chunk_datas.append(None)
            
            if None in chunk_datas:
                continue
            
            # Compare version 0 vs 1 and 1 vs 2
            for i in range(len(chunk_datas) - 1):
                diffs = deep_diff(chunk_datas[i], chunk_datas[i+1])
                for path, change in diffs:
                    # Normalize path (remove array indices for counting)
                    import re
                    norm_path = re.sub(r'\[\d+\]', '[*]', path)
                    field_diff_counts[norm_path] += 1
                    if len(sample_diffs[norm_path]) < 3:
                        sample_diffs[norm_path].append({
                            'region': region_key,
                            'coord': coord,
                            'versions': f"{i}->{i+1}",
                            'change': change
                        })
    
    print(f"\nChunks compared: {chunks_compared}")
    print(f"  Same across versions: {chunks_same}")
    print(f"  Different: {chunks_different}")
    print()
    
    print("Top 30 fields that differ between versions:")
    print("-" * 70)
    sorted_fields = sorted(field_diff_counts.items(), key=lambda x: -x[1])
    for field, count in sorted_fields[:30]:
        print(f"  {count:5d}x  {field}")
        # Show one example
        if sample_diffs[field]:
            ex = sample_diffs[field][0]
            print(f"          Example: {ex['region']} {ex['coord']} ({ex['versions']})")
            print(f"          {ex['change'][:80]}")
    
    print()
    print("Summary of top-level fields:")
    top_level = defaultdict(int)
    for field, count in field_diff_counts.items():
        top = field.split('.')[0].split('[')[0]
        top_level[top] += count
    for field, count in sorted(top_level.items(), key=lambda x: -x[1]):
        print(f"  {count:5d}x  {field}")

if __name__ == "__main__":
    main()
