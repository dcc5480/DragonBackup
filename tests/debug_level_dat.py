#!/usr/bin/env python3
"""Debug level.dat diffing and restoration."""
import os
import sys
import copy

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.nbt import parse_nbt, serialize_nbt
from dragonbackup.chunk_diff import (
    compute_nbt_diff,
    apply_nbt_diff,
    DiffOperation
)

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')
WORLD_2 = os.path.join(BASE_PATH, 'Test-1_14_1-2')


def load_level_dat(world_path):
    level_dat = os.path.join(world_path, 'level.dat')
    with open(level_dat, 'rb') as f:
        _, nbt = parse_nbt(f.read(), compressed=True)
    return nbt


def get_player_info(nbt):
    data = nbt.get('Data', nbt)
    player = data.get('Player', {})
    return {
        'Pos': list(player.get('Pos', [])),
        'Rotation': list(player.get('Rotation', [])),
        'Dimension': player.get('Dimension'),
        'SpawnX': player.get('SpawnX'),
        'SpawnY': player.get('SpawnY'),
        'SpawnZ': player.get('SpawnZ'),
    }


def test_level_dat_diff():
    print("=" * 60)
    print("Level.dat Diff Test")
    print("=" * 60)
    
    nbt_0 = load_level_dat(WORLD_0)
    nbt_1 = load_level_dat(WORLD_1)
    nbt_2 = load_level_dat(WORLD_2)
    
    print("\nOriginal player info:")
    print(f"World 0: {get_player_info(nbt_0)}")
    print(f"World 1: {get_player_info(nbt_1)}")
    print(f"World 2: {get_player_info(nbt_2)}")
    
    # Compute diff 0->1
    diff_0_1 = compute_nbt_diff(copy.deepcopy(nbt_0), copy.deepcopy(nbt_1))
    print(f"\nDiff 0->1: {len(diff_0_1)} operations")
    
    # Show player-related ops
    player_ops = [op for op in diff_0_1 if 'Player' in op[0] or 'Rotation' in op[0] or 'Pos' in op[0]]
    print(f"Player-related ops: {len(player_ops)}")
    for path, op, value in player_ops[:10]:
        print(f"  {path}: {op.name} = {value}")
    
    # Apply diff
    restored_1 = apply_nbt_diff(copy.deepcopy(nbt_0), diff_0_1)
    
    print("\nRestored player info:")
    print(f"Restored 1: {get_player_info(restored_1)}")
    
    # Compare
    orig_info = get_player_info(nbt_1)
    rest_info = get_player_info(restored_1)
    
    if orig_info == rest_info:
        print("\n*** SUCCESS: Player info matches! ***")
    else:
        print("\n*** MISMATCH: Player info differs! ***")
        for key in orig_info:
            if orig_info[key] != rest_info[key]:
                print(f"  {key}: {orig_info[key]} vs {rest_info[key]}")


def test_nether_chunk():
    print("\n" + "=" * 60)
    print("Nether Chunk Test (DIM-1)")
    print("=" * 60)
    
    from dragonbackup.region import RegionFile
    from dragonbackup.hashing import decompress_chunk_blob
    from dragonbackup.chunk_diff import canonicalize_chunk_level2, _reencode_blocks
    
    region_0 = os.path.join(WORLD_0, 'DIM-1', 'region', 'r.-1.-1.mca')
    region_1 = os.path.join(WORLD_1, 'DIM-1', 'region', 'r.-1.-1.mca')
    
    if not os.path.exists(region_0):
        print("No Nether region in World 0")
        return
    if not os.path.exists(region_1):
        print("No Nether region in World 1")
        return
    
    rf_0 = RegionFile(region_0)
    rf_1 = RegionFile(region_1)
    
    # Find a common chunk
    for x in range(32):
        for z in range(32):
            result_0 = rf_0.get_chunk_raw(x, z)
            result_1 = rf_1.get_chunk_raw(x, z)
            
            if result_0 and result_1:
                print(f"\nTesting chunk ({x}, {z})")
                
                blob_0, _ = result_0
                blob_1, _ = result_1
                
                raw_0 = decompress_chunk_blob(blob_0)
                raw_1 = decompress_chunk_blob(blob_1)
                
                _, nbt_0 = parse_nbt(raw_0, compressed=False)
                _, nbt_1 = parse_nbt(raw_1, compressed=False)
                
                # Check structure
                level_0 = nbt_0.get('Level', nbt_0)
                level_1 = nbt_1.get('Level', nbt_1)
                
                sections_0 = level_0.get('Sections', level_0.get('sections', []))
                sections_1 = level_1.get('Sections', level_1.get('sections', []))
                
                print(f"Sections in World 0: {len(sections_0)}")
                print(f"Sections in World 1: {len(sections_1)}")
                
                # Try canonicalize
                try:
                    canon_0 = canonicalize_chunk_level2(copy.deepcopy(nbt_0))
                    print("Canonicalize World 0: OK")
                except Exception as e:
                    print(f"Canonicalize World 0: FAILED - {e}")
                    continue
                
                try:
                    canon_1 = canonicalize_chunk_level2(copy.deepcopy(nbt_1))
                    print("Canonicalize World 1: OK")
                except Exception as e:
                    print(f"Canonicalize World 1: FAILED - {e}")
                    continue
                
                # Compute diff
                diff_ops = compute_nbt_diff(canon_0, canon_1)
                print(f"Diff ops: {len(diff_ops)}")
                
                # Show op types
                op_types = {}
                for _, op, _ in diff_ops:
                    op_types[op.name] = op_types.get(op.name, 0) + 1
                print(f"Op types: {op_types}")
                
                # Apply diff
                restored_1 = apply_nbt_diff(copy.deepcopy(canon_0), diff_ops)
                
                # Reencode
                try:
                    reenc = _reencode_blocks(restored_1)
                    print("Reencode: OK")
                except Exception as e:
                    print(f"Reencode: FAILED - {e}")
                
                # Only test first chunk
                return


if __name__ == '__main__':
    test_level_dat_diff()
    test_nether_chunk()
