#!/usr/bin/env python3
"""Debug the chunk hash mismatch in DIM_SPACESTATION18."""

import sys
sys.path.insert(0, 'src')
import copy
from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import _get_chunk_blob_v2, load_snapshot_v2
from dragonbackup.hashing import decompress_chunk_blob, hash_bytes
from dragonbackup.nbt import parse_nbt, serialize_nbt
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2, canonicalize_chunk_level2_for_hash,
    compute_nbt_diff, apply_nbt_diff, _reencode_blocks
)
from dragonbackup.nbt import serialize_nbt_canonical
from dragonbackup.region import RegionFile

STORE_PATH = 'tmp/test_1710_strict'
region_path = 'DIM_SPACESTATION18/region/r.-1.-1.mca'
cx, cz = 31, 30

# Test 1: Direct diff/restore with current code (identity disabled)
print("=== Test 1: Direct diff/restore ===")
rf1 = RegionFile(f'Sample Worlds/Tests/the-1710-pack/world-hourly.1/{region_path}')
rf0 = RegionFile(f'Sample Worlds/Tests/the-1710-pack/world-hourly.0/{region_path}')
blob1, _ = rf1.get_chunk_raw(cx, cz)
blob0, _ = rf0.get_chunk_raw(cx, cz)

raw1 = decompress_chunk_blob(blob1)
raw0 = decompress_chunk_blob(blob0)
_, nbt1 = parse_nbt(raw1, compressed=False)
_, nbt0 = parse_nbt(raw0, compressed=False)

canon1 = canonicalize_chunk_level2(copy.deepcopy(nbt1))
canon0 = canonicalize_chunk_level2(copy.deepcopy(nbt0))

diff = compute_nbt_diff(canon1, canon0, 'strict', '')
print(f"Diff has {len(diff)} operations")
restored = apply_nbt_diff(copy.deepcopy(canon1), diff)
restored = _reencode_blocks(restored)

hash_canon0 = canonicalize_chunk_level2_for_hash(copy.deepcopy(canon0))
hash_restored = canonicalize_chunk_level2_for_hash(copy.deepcopy(restored))
bytes0 = serialize_nbt_canonical('', hash_canon0)
bytes_r = serialize_nbt_canonical('', hash_restored)
direct_match = hash_bytes(bytes0) == hash_bytes(bytes_r)
print(f"Direct diff/restore hash match: {direct_match}")

print("\n=== Test 2: Store-based restore ===")

# Load from store
store = BackupStoreV2(STORE_PATH)
manifest = load_snapshot_v2(store, 6)
chunk_versions = manifest.get('regions', {}).get(region_path, {})
ver_info = chunk_versions.get(f'{cx},{cz}')
chunk_version = int(ver_info[2:]) if ver_info.startswith('D:') else ver_info
print(f"Chunk version info: {ver_info}")

restored_blob = _get_chunk_blob_v2(store, region_path, cx, cz, chunk_version)
store.close()

# Load original
rf = RegionFile(f'Sample Worlds/Tests/the-1710-pack/world-hourly.0/{region_path}')
orig_blob, _ = rf.get_chunk_raw(cx, cz)

# Parse
orig_raw = decompress_chunk_blob(orig_blob)
rest_raw = decompress_chunk_blob(restored_blob)
_, orig_nbt = parse_nbt(orig_raw, compressed=False)
_, rest_nbt = parse_nbt(rest_raw, compressed=False)

# Canonicalize
canon_orig = canonicalize_chunk_level2_for_hash(canonicalize_chunk_level2(copy.deepcopy(orig_nbt)))
canon_rest = canonicalize_chunk_level2_for_hash(canonicalize_chunk_level2(copy.deepcopy(rest_nbt)))

# Deep compare to find differences
def find_diffs(d1, d2, path=''):
    diffs = []
    if type(d1) != type(d2):
        return [(path, f'type: {type(d1).__name__} vs {type(d2).__name__}')]
    if isinstance(d1, dict):
        for k in set(d1.keys()) | set(d2.keys()):
            if k not in d1:
                diffs.append((f'{path}.{k}', 'missing in orig'))
            elif k not in d2:
                diffs.append((f'{path}.{k}', 'missing in restored'))
            else:
                diffs.extend(find_diffs(d1[k], d2[k], f'{path}.{k}'))
    elif isinstance(d1, list):
        if len(d1) != len(d2):
            diffs.append((path, f'len: {len(d1)} vs {len(d2)}'))
        for i in range(min(len(d1), len(d2))):
            diffs.extend(find_diffs(d1[i], d2[i], f'{path}[{i}]'))
    elif d1 != d2:
        diffs.append((path, f'{repr(d1)[:50]} vs {repr(d2)[:50]}'))
    return diffs

diffs = find_diffs(canon_orig, canon_rest)
print(f'Found {len(diffs)} differences:')
for path, desc in diffs[:30]:
    print(f'  {path}: {desc}')

# Inspect the problematic inventory items
print("\n=== Investigating inventory items 234-236 ===")
orig_te = canon_orig.get('Level', {}).get('TileEntities', [])[407]
rest_te = canon_rest.get('Level', {}).get('TileEntities', [])[407]
orig_inv = orig_te.get('inventory', [])
rest_inv = rest_te.get('inventory', [])

print(f"Inventory sizes: orig={len(orig_inv)}, rest={len(rest_inv)}")

for i in [234, 235, 236]:
    print(f"\nItem {i}:")
    orig_item = orig_inv[i] if i < len(orig_inv) else None
    rest_item = rest_inv[i] if i < len(rest_inv) else None
    if orig_item:
        print(f"  Original: Slot={orig_item.get('Slot')}, id={orig_item.get('id')}, recipeType={orig_item.get('tag',{}).get('recipeType')}")
    if rest_item:
        print(f"  Restored: Slot={rest_item.get('Slot')}, id={rest_item.get('id')}, recipeType={rest_item.get('tag',{}).get('recipeType')}")

# Check if items were reordered by comparing Slot values
print("\n=== Checking Slot order ===")
orig_slots = [(i, item.get('Slot')) for i, item in enumerate(orig_inv[230:240])]
rest_slots = [(i, item.get('Slot')) for i, item in enumerate(rest_inv[230:240])]
print(f"Original slots: {orig_slots}")
print(f"Restored slots: {rest_slots}")

# Check what identity would be extracted for these items
print("\n=== Checking identity extraction ===")
from dragonbackup.chunk_diff import _get_item_identity
for i in [234, 235, 236]:
    orig_item = orig_inv[i]
    rest_item = rest_inv[i]
    print(f"Item {i}:")
    print(f"  Original identity: {_get_item_identity(orig_item)}")
    print(f"  Restored identity: {_get_item_identity(rest_item)}")
    print(f"  Original keys: {list(orig_item.keys())[:10]}")

# Check the diff chain - which versions are involved
print("\n=== Checking diff chain ===")
store = BackupStoreV2(STORE_PATH)
is_diff = store.chunks.is_diff(region_path, cx, cz, 6)
print(f"Version 6 is_diff: {is_diff}")
if is_diff:
    prev = store.chunks.get_previous_version(region_path, cx, cz, 6)
    print(f"Previous version: {prev}")
    # Check each version in chain
    ver = 6
    while ver is not None:
        is_d = store.chunks.is_diff(region_path, cx, cz, ver)
        print(f"  v{ver}: {'diff' if is_d else 'full'}")
        if is_d:
            ver = store.chunks.get_previous_version(region_path, cx, cz, ver)
        else:
            break
store.close()
