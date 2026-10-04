#!/usr/bin/env python3
"""Test 1.7.10 modded world errors."""

import sys
import json
from dragonbackup.region import RegionFile
from dragonbackup.normalize import decompress_chunk
from dragonbackup.nbt import parse_nbt, serialize_nbt
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2, _reencode_blocks, 
    compute_nbt_diff, apply_nbt_diff
)
from dragonbackup.store import ChunkStore
import copy
import traceback

# Test the specific failing chunk
STORE_PATH = 'tmp/test_1710_strict'
REGION = 'region/r.0.0.mca'
CHUNK_X, CHUNK_Z = 17, 19

# Load snapshot metadata
with open(f'{STORE_PATH}/snapshots/2026-03-08T14-34-18Z_0.json') as f:
    snap0 = json.load(f)
with open(f'{STORE_PATH}/snapshots/2026-03-08T14-51-59Z_1.json') as f:
    snap1 = json.load(f)

print(f"Snapshot 0: {snap0['world_path']}")
print(f"Snapshot 1: {snap1['world_path']}")

# Find the chunk in both snapshots
def find_chunk(snap, region, x, z):
    for r in snap.get('regions', []):
        if r['path'] == region:
            for c in r.get('chunks', []):
                if c['x'] == x and c['z'] == z:
                    return c
    return None

chunk0 = find_chunk(snap0, REGION, CHUNK_X, CHUNK_Z)
chunk1 = find_chunk(snap1, REGION, CHUNK_X, CHUNK_Z)

print(f"\nChunk in snap0: {chunk0 is not None}")
print(f"Chunk in snap1: {chunk1 is not None}")

if chunk0:
    print(f"  snap0 hash: {chunk0.get('hash', 'N/A')[:32]}...")
    print(f"  snap0 storage: {chunk0.get('storage_type', 'N/A')}")
    
if chunk1:
    print(f"  snap1 hash: {chunk1.get('hash', 'N/A')[:32]}...")
    print(f"  snap1 storage: {chunk1.get('storage_type', 'N/A')}")
    if chunk1.get('storage_type') == 'diff':
        print(f"  snap1 base_version: {chunk1.get('base_version', 'N/A')}")

# Open the store and try to restore
store = ChunkStore(STORE_PATH)

# Get original chunk from world files
world0_path = snap0['world_path']
world1_path = snap1['world_path']

print(f"\nLoading original chunks from world files...")

try:
    rf0 = RegionFile(f"{world0_path}/{REGION}")
    blob0, _ = rf0.get_chunk_raw(CHUNK_X, CHUNK_Z)
    if blob0:
        raw0 = decompress_chunk(blob0[5:], 2)
        _, nbt0 = parse_nbt(raw0, compressed=False)
        print(f"  World0 chunk loaded, keys: {list(nbt0.get('Level', nbt0).keys())[:10]}...")
except Exception as e:
    print(f"  World0 error: {e}")
    nbt0 = None

try:
    rf1 = RegionFile(f"{world1_path}/{REGION}")
    blob1, _ = rf1.get_chunk_raw(CHUNK_X, CHUNK_Z)
    if blob1:
        raw1 = decompress_chunk(blob1[5:], 2)
        _, nbt1 = parse_nbt(raw1, compressed=False)
        print(f"  World1 chunk loaded, keys: {list(nbt1.get('Level', nbt1).keys())[:10]}...")
except Exception as e:
    print(f"  World1 error: {e}")
    nbt1 = None

# Try to restore from store
print(f"\nTrying to restore chunk from store...")
try:
    restored = store.restore_chunk(REGION, CHUNK_X, CHUNK_Z, 1)  # version 1
    print(f"  Restored successfully!")
except Exception as e:
    print(f"  Error: {e}")
    traceback.print_exc()
    
    # Try to understand the diff
    if chunk1 and chunk1.get('storage_type') == 'diff':
        print(f"\n=== Investigating diff ===")
        diff_key = chunk1.get('diff_key')
        base_version = chunk1.get('base_version')
        print(f"  diff_key: {diff_key}")
        print(f"  base_version: {base_version}")
        
        # Load the diff
        diff_data = store.get_diff(diff_key)
        if diff_data:
            print(f"  Diff loaded, {len(diff_data)} operations")
            for i, (path, op, val) in enumerate(diff_data[:20]):
                val_str = str(val)[:50] if val is not None else 'None'
                print(f"    {path}: {op.value} = {val_str}")
            if len(diff_data) > 20:
                print(f"    ... and {len(diff_data) - 20} more")
                
            # Check for 'tile' in paths
            tile_ops = [(p, o, v) for p, o, v in diff_data if 'tile' in p.lower()]
            if tile_ops:
                print(f"\n  Operations involving 'tile': {len(tile_ops)}")
                for p, o, v in tile_ops[:5]:
                    print(f"    {p}: {o.value}")

# Check what 'tile' might refer to
if nbt0:
    level0 = nbt0.get('Level', nbt0)
    print(f"\n=== Checking for 'tile' related fields in nbt0 ===")
    for key in level0.keys():
        if 'tile' in key.lower():
            val = level0[key]
            print(f"  {key}: {type(val).__name__}, len={len(val) if hasattr(val, '__len__') else 'N/A'}")

if nbt1:
    level1 = nbt1.get('Level', nbt1)
    print(f"\n=== Checking for 'tile' related fields in nbt1 ===")
    for key in level1.keys():
        if 'tile' in key.lower():
            val = level1[key]
            print(f"  {key}: {type(val).__name__}, len={len(val) if hasattr(val, '__len__') else 'N/A'}")
