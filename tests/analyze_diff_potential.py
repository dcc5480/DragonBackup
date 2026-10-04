#!/usr/bin/env python
"""Analyze the potential effectiveness of chunk diffs for storage optimization."""

import sys
import difflib
import zlib
from pathlib import Path
from collections import defaultdict

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import load_snapshot, resolve_snapshot_hashes
from dragonbackup.hashing import decompress_chunk_blob

def compute_binary_diff(data1: bytes, data2: bytes) -> bytes:
    """Compute a simple binary diff using difflib."""
    # Use unified diff on byte sequences
    diff = list(difflib.unified_diff(
        [bytes([b]) for b in data1],
        [bytes([b]) for b in data2],
        lineterm=''
    ))
    return b''.join(d.encode() if isinstance(d, str) else d for d in diff)

def xdelta_style_diff(data1: bytes, data2: bytes) -> tuple:
    """
    Compute a simple copy/insert diff similar to xdelta/bsdiff.
    Returns (operations, estimated_size).
    """
    # Find common subsequences
    matcher = difflib.SequenceMatcher(None, data1, data2, autojunk=False)
    
    ops = []
    for tag, i1, i2, j1, j2 in matcher.get_opcodes():
        if tag == 'equal':
            ops.append(('copy', i1, i2 - i1))  # copy from source
        elif tag == 'replace':
            ops.append(('insert', data2[j1:j2]))  # insert new data
        elif tag == 'insert':
            ops.append(('insert', data2[j1:j2]))
        elif tag == 'delete':
            pass  # just skip source bytes
    
    # Estimate size: copy ops = ~6 bytes each, insert ops = len + 2 bytes
    size = 0
    for op in ops:
        if op[0] == 'copy':
            size += 6  # offset + length
        else:
            size += len(op[1]) + 2  # length prefix + data
    
    return ops, size

def main():
    store_path = Path("src/test_backups_agg")
    store = BackupStore(store_path)
    
    snapshot_ids = sorted(store.list_snapshots())
    print(f"Analyzing diff potential across {len(snapshot_ids)} snapshots\n")
    
    # Load and resolve all manifests
    manifests = []
    for sid in snapshot_ids:
        m = load_snapshot(store, sid)
        m = resolve_snapshot_hashes(store, m)
        manifests.append(m)
    
    # Find chunks that changed between consecutive versions
    results = []
    
    for i in range(len(manifests) - 1):
        m1, m2 = manifests[i], manifests[i + 1]
        print(f"=== Comparing {snapshot_ids[i]} -> {snapshot_ids[i+1]} ===\n")
        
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
        
        print(f"Changed chunks: {len(changed)}")
        
        # Analyze a sample of changed chunks
        sample_size = min(50, len(changed))
        sample = changed[:sample_size]
        
        total_full_size = 0
        total_diff_size = 0
        total_compressed_full = 0
        total_compressed_diff = 0
        
        for region_key, coord, h1, h2 in sample:
            blob1 = store.chunks.get(h1)
            blob2 = store.chunks.get(h2)
            
            if not blob1 or not blob2:
                continue
            
            # Decompress to get raw NBT
            raw1 = decompress_chunk_blob(blob1)
            raw2 = decompress_chunk_blob(blob2)
            
            if not raw1 or not raw2:
                continue
            
            # Compute diff
            ops, diff_size = xdelta_style_diff(raw1, raw2)
            
            # Also try compressing both
            compressed_full = zlib.compress(raw2)
            
            # Create a simple diff representation and compress it
            diff_data = []
            for op in ops:
                if op[0] == 'copy':
                    diff_data.append(b'\x00' + op[1].to_bytes(4, 'big') + op[2].to_bytes(4, 'big'))
                else:
                    diff_data.append(b'\x01' + len(op[1]).to_bytes(4, 'big') + op[1])
            diff_bytes = b''.join(diff_data)
            compressed_diff = zlib.compress(diff_bytes)
            
            total_full_size += len(raw2)
            total_diff_size += diff_size
            total_compressed_full += len(compressed_full)
            total_compressed_diff += len(compressed_diff)
            
            results.append({
                'region': region_key,
                'coord': coord,
                'full_size': len(raw2),
                'diff_size': diff_size,
                'compressed_full': len(compressed_full),
                'compressed_diff': len(compressed_diff),
                'copy_ops': sum(1 for op in ops if op[0] == 'copy'),
                'insert_ops': sum(1 for op in ops if op[0] == 'insert'),
            })
        
        print(f"\nSample analysis ({sample_size} chunks):")
        print(f"  Total full size (decompressed): {total_full_size:,} bytes")
        print(f"  Total diff size (estimated):    {total_diff_size:,} bytes")
        print(f"  Diff ratio (decompressed):      {total_diff_size / total_full_size * 100:.1f}%")
        print()
        print(f"  Compressed full:  {total_compressed_full:,} bytes")
        print(f"  Compressed diff:  {total_compressed_diff:,} bytes")
        print(f"  Diff ratio (compressed): {total_compressed_diff / total_compressed_full * 100:.1f}%")
        print()
    
    # Show some individual examples
    print("\n=== Individual chunk examples ===\n")
    
    # Sort by diff effectiveness
    results.sort(key=lambda x: x['compressed_diff'] / x['compressed_full'] if x['compressed_full'] > 0 else 1)
    
    print("Best cases (smallest diff ratio):")
    for r in results[:5]:
        ratio = r['compressed_diff'] / r['compressed_full'] * 100
        print(f"  {r['region']} {r['coord']}: {r['compressed_full']}B -> {r['compressed_diff']}B ({ratio:.1f}%)")
        print(f"    Ops: {r['copy_ops']} copy, {r['insert_ops']} insert")
    
    print("\nWorst cases (largest diff ratio):")
    for r in results[-5:]:
        ratio = r['compressed_diff'] / r['compressed_full'] * 100
        print(f"  {r['region']} {r['coord']}: {r['compressed_full']}B -> {r['compressed_diff']}B ({ratio:.1f}%)")
        print(f"    Ops: {r['copy_ops']} copy, {r['insert_ops']} insert")
    
    # Overall summary
    if results:
        avg_ratio = sum(r['compressed_diff'] / r['compressed_full'] for r in results) / len(results) * 100
        print(f"\n=== Summary ===")
        print(f"Average compressed diff ratio: {avg_ratio:.1f}%")
        print(f"Potential storage savings: {100 - avg_ratio:.1f}%")

if __name__ == "__main__":
    main()
