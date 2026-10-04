#!/usr/bin/env python
"""Test the chunk diff implementation."""

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import load_snapshot, resolve_snapshot_hashes
from dragonbackup.chunk_diff import (
    compute_chunk_diff, apply_chunk_diff, serialize_diff, deserialize_diff,
    DiffOperation
)
from dragonbackup.hashing import decompress_chunk_blob

def main():
    store = BackupStore(Path("src/test_backups_agg"))
    snapshots = sorted(store.list_snapshots())
    
    m1 = resolve_snapshot_hashes(store, load_snapshot(store, snapshots[0]))
    m2 = resolve_snapshot_hashes(store, load_snapshot(store, snapshots[1]))
    
    # Test with a Nether chunk that had actual block changes
    region_key = 'DIM-1/region/r.-1.-1.mca'
    coord = '15,23'
    
    h1 = m1['regions'][region_key][coord]
    h2 = m2['regions'][region_key][coord]
    
    blob1 = store.chunks.get(h1)
    blob2 = store.chunks.get(h2)
    
    print(f"=== Testing chunk diff: {region_key} {coord} ===\n")
    print(f"Old chunk: {len(blob1)} bytes (hash: {h1[:16]}...)")
    print(f"New chunk: {len(blob2)} bytes (hash: {h2[:16]}...)")
    
    # Compute diff with different normalization levels
    for diff_norm in ['strict', 'standard', 'aggressive']:
        diff = compute_chunk_diff(blob1, blob2, h1, diff_normalize=diff_norm)
        
        if diff:
            print(f"\n--- Diff normalize: {diff_norm} ---")
            print(f"Operations: {len(diff.operations)}")
            print(f"Diff size: {diff.compressed_size} bytes")
            print(f"Ratio: {diff.compressed_size / len(blob2) * 100:.1f}%")
            print(f"Efficient (< 50%): {diff.is_efficient(len(blob2))}")
            
            # Show first few operations
            print(f"\nSample operations:")
            for path, op, value in diff.operations[:5]:
                val_str = str(value)[:50] if value else "None"
                print(f"  {op.value}: {path} = {val_str}")
            if len(diff.operations) > 5:
                print(f"  ... and {len(diff.operations) - 5} more")
    
    # Test round-trip: apply diff to base (without Level 2 for byte-identical test)
    print("\n=== Testing diff application (no Level 2) ===")
    diff = compute_chunk_diff(blob1, blob2, h1, diff_normalize='strict', use_level2=False)
    
    # Serialize and deserialize
    serialized = serialize_diff(diff)
    diff_restored = deserialize_diff(serialized)
    
    print(f"Serialization round-trip: {len(diff.operations)} ops -> {len(diff_restored.operations)} ops")
    print(f"Diff size: {len(serialized)} bytes ({len(serialized) / len(blob2) * 100:.1f}%)")
    
    # Apply diff to base chunk
    try:
        result_blob = apply_chunk_diff(blob1, diff_restored, use_level2=False)
    except Exception as e:
        print(f"ERROR applying diff: {e}")
        import traceback
        traceback.print_exc()
        result_blob = None
    
    if result_blob:
        print(f"Result chunk: {len(result_blob)} bytes")
        
        # Compare decompressed content
        raw2 = decompress_chunk_blob(blob2)
        raw_result = decompress_chunk_blob(result_blob)
        
        if raw_result is None:
            print("ERROR: Could not decompress result chunk")
            print(f"Result blob starts with: {result_blob[:20].hex()}")
        elif raw2 == raw_result:
            print("SUCCESS: Applied diff produces byte-identical chunk!")
        else:
            print(f"Bytes differ - original: {len(raw2)}, result: {len(raw_result)}")
            
            # Check semantic equivalence (NBT content)
            from dragonbackup.nbt import parse_nbt
            _, nbt2 = parse_nbt(raw2, compressed=False)
            _, nbt_result = parse_nbt(raw_result, compressed=False)
            
            # Compare key fields
            level2 = nbt2.get('Level', nbt2)
            level_r = nbt_result.get('Level', nbt_result)
            
            sections2 = {s.get('Y'): s for s in level2.get('Sections', [])}
            sections_r = {s.get('Y'): s for s in level_r.get('Sections', [])}
            
            if set(sections2.keys()) == set(sections_r.keys()):
                print("SUCCESS: Semantically equivalent (same sections)")
                # Check block data in each section
                blocks_match = True
                for y in sections2:
                    s2, sr = sections2[y], sections_r[y]
                    if s2.get('BlockStates') != sr.get('BlockStates'):
                        blocks_match = False
                        break
                    if s2.get('Palette') != sr.get('Palette'):
                        blocks_match = False
                        break
                if blocks_match:
                    print("  Block data matches in all sections")
                else:
                    print("  WARNING: Block data differs in some sections")
            else:
                print(f"WARNING: Different sections - expected {set(sections2.keys())}, got {set(sections_r.keys())}")
    else:
        print("ERROR: Failed to apply diff")

if __name__ == "__main__":
    main()
