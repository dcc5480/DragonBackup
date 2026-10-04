#!/usr/bin/env python3
"""Investigate 'tile' KeyError in 1.7.10 worlds."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.region import RegionFile
from dragonbackup.normalize import decompress_chunk
from dragonbackup.nbt import parse_nbt
from dragonbackup.chunk_diff import canonicalize_chunk_level2, compute_nbt_diff, _parse_path
from dragonbackup.store_v2 import BackupStoreV2
import copy

STORE_PATH = 'tmp/test_1710_strict'
REGION = 'region/r.0.0.mca'
CHUNK_X, CHUNK_Z = 17, 19

# Load worlds - snapshot 0 is oldest (monthly.21), snapshot 1 is next
# The order should be: m21 -> m11 -> m7 -> m5 -> m1 -> h1 -> h0
WORLD0 = 'Sample Worlds/Tests/the-1710-pack/world-monthly.21'
WORLD1 = 'Sample Worlds/Tests/the-1710-pack/world-monthly.11'

print(f"Loading chunk ({CHUNK_X},{CHUNK_Z}) from {REGION}")

# Load from world files
rf0 = RegionFile(f"{WORLD0}/{REGION}")
rf1 = RegionFile(f"{WORLD1}/{REGION}")

blob0, _ = rf0.get_chunk_raw(CHUNK_X, CHUNK_Z)
blob1, _ = rf1.get_chunk_raw(CHUNK_X, CHUNK_Z)

if not blob0:
    print("Chunk not in world0")
    sys.exit(1)
if not blob1:
    print("Chunk not in world1")
    sys.exit(1)

raw0 = decompress_chunk(blob0[5:], 2)
raw1 = decompress_chunk(blob1[5:], 2)
_, nbt0 = parse_nbt(raw0, compressed=False)
_, nbt1 = parse_nbt(raw1, compressed=False)

level0 = nbt0.get('Level', nbt0)
level1 = nbt1.get('Level', nbt1)

print(f"\n=== World0 Level keys ===")
for k, v in level0.items():
    if isinstance(v, list):
        print(f"  {k}: list[{len(v)}]")
    elif isinstance(v, dict):
        print(f"  {k}: dict")
    else:
        print(f"  {k}: {type(v).__name__}")

print(f"\n=== World1 Level keys ===")
for k, v in level1.items():
    if isinstance(v, list):
        print(f"  {k}: list[{len(v)}]")
    elif isinstance(v, dict):
        print(f"  {k}: dict")
    else:
        print(f"  {k}: {type(v).__name__}")

# Check for TileEntities
te0 = level0.get('TileEntities', [])
te1 = level1.get('TileEntities', [])
print(f"\n=== TileEntities ===")
print(f"  World0: {len(te0)} entities")
print(f"  World1: {len(te1)} entities")

if te0:
    print(f"  World0 first TE keys: {list(te0[0].keys())}")
if te1:
    print(f"  World1 first TE keys: {list(te1[0].keys())}")

# Canonicalize and compute diff
canon0 = canonicalize_chunk_level2(copy.deepcopy(nbt0))
canon1 = canonicalize_chunk_level2(copy.deepcopy(nbt1))

diff = compute_nbt_diff(canon0, canon1, 'strict', '')
print(f"\n=== Diff has {len(diff)} operations ===")

# Find operations with 'tile' in path
tile_ops = [(p, o, v) for p, o, v in diff if 'tile' in p.lower()]
print(f"\nOperations containing 'tile': {len(tile_ops)}")
for p, o, v in tile_ops[:10]:
    print(f"  {p}: {o.value}")
    # Parse the path to see what's happening
    parts = _parse_path(p)
    print(f"    Parsed: {parts}")

# Check TileEntities diff specifically
te_ops = [(p, o, v) for p, o, v in diff if p.startswith('Level.TileEntities')]
print(f"\nTileEntities operations: {len(te_ops)}")
for p, o, v in te_ops[:20]:
    print(f"  {p}: {o.value}")

# Check DenseOres in both chunks
print(f"\n=== Checking DenseOres ===")
print(f"DenseOres in canon0: {'DenseOres' in canon0}")
print(f"DenseOres in canon1: {'DenseOres' in canon1}")

if 'DenseOres' in canon0:
    do0 = canon0['DenseOres']
    print(f"  canon0 DenseOres type: {type(do0).__name__}")
    if isinstance(do0, dict):
        print(f"  canon0 DenseOres keys: {list(do0.keys())}")
        if 'tile' in do0:
            print(f"  canon0 DenseOres.tile: {type(do0['tile']).__name__}")

if 'DenseOres' in canon1:
    do1 = canon1['DenseOres']
    print(f"  canon1 DenseOres type: {type(do1).__name__}")
    if isinstance(do1, dict):
        print(f"  canon1 DenseOres keys: {list(do1.keys())}")
        if 'tile' in do1:
            print(f"  canon1 DenseOres.tile: {type(do1['tile']).__name__}")

# Test applying the diff
print(f"\n=== Testing diff application ===")
from dragonbackup.chunk_diff import apply_nbt_diff
try:
    restored = apply_nbt_diff(copy.deepcopy(canon0), diff)
    print(f"Diff applied successfully!")
    
    # Check DenseOres in restored
    if 'DenseOres' in restored:
        do_r = restored['DenseOres']
        print(f"  restored DenseOres keys: {list(do_r.keys())}")
        # Compare to canon1
        if 'DenseOres' in canon1:
            keys_match = set(do_r.keys()) == set(canon1['DenseOres'].keys())
            print(f"  Keys match canon1: {keys_match}")
except Exception as e:
    import traceback
    print(f"Diff application FAILED: {e}")
    traceback.print_exc()
