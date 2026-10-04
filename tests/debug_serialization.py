#!/usr/bin/env python3
"""Debug serialization/deserialization of BLOCK_CHANGES diffs."""
import os
import sys
import copy

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.nbt import parse_nbt, LongArray
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2,
    compute_nbt_diff,
    apply_nbt_diff,
    _reencode_blocks,
    serialize_diff,
    deserialize_diff,
    ChunkDiff,
    DiffOperation
)
from dragonbackup.region import RegionFile

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')
WORLD_2 = os.path.join(BASE_PATH, 'Test-1_14_1-2')


def get_chunk_nbt(region_path: str, x: int, z: int):
    rf = RegionFile(region_path)
    result = rf.get_chunk_raw(x, z)
    if not result:
        return None
    blob, _ = result
    raw = decompress_chunk_blob(blob)
    _, nbt = parse_nbt(raw, compressed=False)
    return nbt


def test_full_cycle(region_0, region_1, region_2, chunk_x, chunk_z):
    """Test full snapshot cycle: 0 -> 1 -> 2 with serialize/deserialize."""
    print(f"\n{'='*60}")
    print(f"Full Cycle Test: Chunk ({chunk_x}, {chunk_z})")
    print('='*60)
    
    # Load chunks
    nbt_0 = get_chunk_nbt(region_0, chunk_x, chunk_z)
    nbt_1 = get_chunk_nbt(region_1, chunk_x, chunk_z)
    nbt_2 = get_chunk_nbt(region_2, chunk_x, chunk_z)
    
    if not all([nbt_0, nbt_1, nbt_2]):
        print("Chunks not found")
        return
    
    # Step 1: Canonicalize originals
    canon_0 = canonicalize_chunk_level2(copy.deepcopy(nbt_0))
    canon_1 = canonicalize_chunk_level2(copy.deepcopy(nbt_1))
    canon_2 = canonicalize_chunk_level2(copy.deepcopy(nbt_2))
    
    # Step 2: Compute diff 0->1
    diff_0_1_ops = compute_nbt_diff(canon_0, canon_1)
    diff_0_1 = ChunkDiff(base_hash="chunk0", operations=diff_0_1_ops)
    
    # Serialize and deserialize
    diff_0_1_bytes = serialize_diff(diff_0_1)
    diff_0_1_restored = deserialize_diff(diff_0_1_bytes)
    
    print(f"\nDiff 0->1: {len(diff_0_1_ops)} ops, {len(diff_0_1_bytes)} bytes")
    
    # Check BLOCK_CHANGES ops before/after serialization
    for i, (path, op, value) in enumerate(diff_0_1_ops):
        if op == DiffOperation.BLOCK_CHANGES:
            orig_changes = value.get('changes', {})
            orig_h2b = value.get('hash_to_block', {})
            
            rest_path, rest_op, rest_value = diff_0_1_restored.operations[i]
            rest_changes = rest_value.get('changes', {})
            rest_h2b = rest_value.get('hash_to_block', {})
            
            if orig_changes != rest_changes:
                print(f"  MISMATCH in changes for {path}")
            if orig_h2b != rest_h2b:
                print(f"  MISMATCH in hash_to_block for {path}")
                print(f"    Original: {len(orig_h2b)} entries")
                print(f"    Restored: {len(rest_h2b)} entries")
    
    # Step 3: Apply diff to get restored_1
    restored_1 = apply_nbt_diff(copy.deepcopy(canon_0), diff_0_1_restored.operations)
    
    # Step 4: Compute diff 1->2 from RESTORED chunk 1
    diff_1_2_restored_ops = compute_nbt_diff(restored_1, canon_2)
    
    # Also compute from original canon_1 for comparison
    diff_1_2_original_ops = compute_nbt_diff(copy.deepcopy(canon_1), canon_2)
    
    print(f"\nDiff 1->2 (from restored_1): {len(diff_1_2_restored_ops)} ops")
    print(f"Diff 1->2 (from original_1): {len(diff_1_2_original_ops)} ops")
    
    # Compare the diffs
    if len(diff_1_2_restored_ops) != len(diff_1_2_original_ops):
        print("*** DIFFERENT OP COUNTS ***")
        
        # Find what's different
        restored_paths = {p for p, _, _ in diff_1_2_restored_ops}
        original_paths = {p for p, _, _ in diff_1_2_original_ops}
        
        extra_in_restored = restored_paths - original_paths
        missing_in_restored = original_paths - restored_paths
        
        if extra_in_restored:
            print(f"  Extra paths in restored diff: {list(extra_in_restored)[:5]}")
        if missing_in_restored:
            print(f"  Missing paths in restored diff: {list(missing_in_restored)[:5]}")
    
    # Step 5: Apply diff 1->2 to restored_1 and compare with canon_2
    final_restored = apply_nbt_diff(copy.deepcopy(restored_1), diff_1_2_restored_ops)
    
    # Re-encode both and compare
    final_reenc = _reencode_blocks(final_restored)
    target_reenc = _reencode_blocks(copy.deepcopy(canon_2))
    
    # Compare block content
    def get_all_blocks(nbt):
        blocks = {}
        level = nbt.get('Level', nbt)
        sections = level.get('Sections', level.get('sections', []))
        for sect in sections:
            y = sect.get('Y', sect.get('y'))
            palette = sect.get('Palette', sect.get('palette', []))
            bs = sect.get('BlockStates')
            if 'block_states' in sect:
                bs_comp = sect['block_states']
                if isinstance(bs_comp, dict):
                    palette = bs_comp.get('palette', [])
                    bs = bs_comp.get('data')
            if palette and bs:
                from dragonbackup.chunk_diff import decode_block_states
                decoded = decode_block_states(palette, bs)
                blocks[y] = decoded
        return blocks
    
    final_blocks = get_all_blocks(final_reenc)
    target_blocks = get_all_blocks(target_reenc)
    
    total_mismatches = 0
    for y in set(final_blocks.keys()) | set(target_blocks.keys()):
        fb = final_blocks.get(y, [])
        tb = target_blocks.get(y, [])
        
        if len(fb) != len(tb):
            print(f"  Section Y={y}: Length mismatch {len(fb)} vs {len(tb)}")
            continue
        
        mismatches = sum(1 for a, b in zip(fb, tb) if a != b)
        if mismatches > 0:
            total_mismatches += mismatches
            print(f"  Section Y={y}: {mismatches} block mismatches")
            # Show first few
            for i, (a, b) in enumerate(zip(fb, tb)):
                if a != b:
                    print(f"    [{i}] {a.get('Name')} vs {b.get('Name')}")
                    break
    
    if total_mismatches == 0:
        print("\n*** SUCCESS: Final restored chunk matches target! ***")
    else:
        print(f"\n*** FAILURE: {total_mismatches} total block mismatches ***")


def main():
    region_0 = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    region_1 = os.path.join(WORLD_1, 'region', 'r.0.0.mca')
    region_2 = os.path.join(WORLD_2, 'region', 'r.0.0.mca')
    
    # Test a few chunks
    for x, z in [(0, 0), (5, 5), (15, 15)]:
        test_full_cycle(region_0, region_1, region_2, x, z)


if __name__ == '__main__':
    main()
