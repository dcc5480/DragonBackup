#!/usr/bin/env python
"""Fast analysis of chunk diff potential using zlib-based comparison."""

import sys
import zlib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import load_snapshot, resolve_snapshot_hashes
from dragonbackup.hashing import decompress_chunk_blob

def main():
    store_path = Path("src/test_backups_agg")
    store = BackupStore(store_path)
    
    snapshot_ids = sorted(store.list_snapshots())
    print(f"Snapshots: {snapshot_ids}\n")
    
    # Load manifests
    manifests = []
    for sid in snapshot_ids:
        m = resolve_snapshot_hashes(store, load_snapshot(store, sid))
        manifests.append(m)
    
    # Compare first two versions
    m1, m2 = manifests[0], manifests[1]
    
    # Find changed chunks
    changed = []
    for region_key in m1.get('regions', {}):
        r1 = m1['regions'].get(region_key, {})
        r2 = m2.get('regions', {}).get(region_key, {})
        if not isinstance(r1, dict) or not isinstance(r2, dict):
            continue
        for coord in r1:
            if coord.startswith('_'):
                continue
            h1, h2 = r1.get(coord), r2.get(coord)
            if h1 and h2 and h1 != h2:
                changed.append((region_key, coord, h1, h2))
    
    print(f"Changed chunks between v0->v1: {len(changed)}")
    
    # Analyze sample - use zlib's compress with dictionary
    # Take samples from different regions for variety
    import random
    random.seed(42)
    random.shuffle(changed)
    sample = changed[:100]
    
    print(f"\nAnalyzing {len(sample)} chunks:\n")
    print(f"{'Region':<30} {'Coord':<8} {'Full':>8} {'Concat':>8} {'Ratio':>7}")
    print("-" * 70)
    
    total_full = 0
    total_concat = 0
    
    for region_key, coord, h1, h2 in sample:
        blob1 = store.chunks.get(h1)
        blob2 = store.chunks.get(h2)
        if not blob1 or not blob2:
            continue
        
        raw1 = decompress_chunk_blob(blob1)
        raw2 = decompress_chunk_blob(blob2)
        if not raw1 or not raw2:
            continue
        
        # Compress v2 alone
        compressed_full = zlib.compress(raw2, level=6)
        
        # Compress v1+v2 concatenated - zlib will find shared patterns
        # The diff is approximated by: compress(v1+v2) - compress(v1)
        compressed_v1 = zlib.compress(raw1, level=6)
        compressed_concat = zlib.compress(raw1 + raw2, level=6)
        approx_diff = len(compressed_concat) - len(compressed_v1)
        
        # Another approach: use v1 as a dictionary for v2
        compressor = zlib.compressobj(level=6, zdict=raw1[:32768])
        compressed_with_dict = compressor.compress(raw2) + compressor.flush()
        
        total_full += len(compressed_full)
        total_concat += len(compressed_with_dict)
        
        ratio = len(compressed_with_dict) / len(compressed_full) * 100
        region_short = region_key[-25:] if len(region_key) > 25 else region_key
        print(f"{region_short:<30} {coord:<8} {len(compressed_full):>8} {len(compressed_with_dict):>8} {ratio:>6.1f}%")
    
    print("-" * 70)
    overall_ratio = total_concat / total_full * 100
    print(f"{'TOTAL':<30} {'':<8} {total_full:>8} {total_concat:>8} {overall_ratio:>6.1f}%")
    print(f"\nPotential savings with diff: {100 - overall_ratio:.1f}%")

if __name__ == "__main__":
    main()
