#!/usr/bin/env python3
"""Investigate remaining hash mismatches in 1.7.10 modded worlds."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.region import RegionFile
from dragonbackup.normalize import decompress_chunk
from dragonbackup.nbt import parse_nbt, serialize_nbt
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2, compute_nbt_diff, apply_nbt_diff,
    _reencode_blocks, canonicalize_chunk_level2_for_hash
)
from dragonbackup.hashing import hash_chunk_canonical, hash_bytes, decompress_chunk_blob
from dragonbackup.nbt import serialize_nbt_canonical
from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import _get_chunk_blob_v2, load_snapshot_v2
import copy

STORE_PATH = 'tmp/test_1710_strict'

# Test chunks - new mismatches
TEST_CHUNKS = [
    ("DIM1/region/r.1.1.mca", 4, 8),
    ("DIM1/region/r.1.1.mca", 4, 9),
    ("DIM6/region/r.3.0.mca", 24, 10),
    ("DIM6/region/r.4.1.mca", 21, 10),
    # New problematic chunk from snapshot 6 (last)
    ("DIM_SPACESTATION18/region/r.-1.-1.mca", 31, 30),
]

# World directories (oldest to newest order for snapshots)
# For testing last snapshot (snap 6), use world-hourly.1 -> world-hourly.0
WORLDS = [
    'Sample Worlds/Tests/the-1710-pack/world-hourly.1',  # base
    'Sample Worlds/Tests/the-1710-pack/world-hourly.0',  # target (most recent)
]

# Test mode: 'direct' uses world files, 'store' uses backup store
TEST_MODE = 'store'  # Change to 'direct' for direct world comparison
SNAPSHOT_VERSION = 6  # Last snapshot (0-indexed)

for region_path, cx, cz in TEST_CHUNKS:
    print(f"\n{'='*60}")
    print(f"Testing {region_path}:{cx},{cz} (mode={TEST_MODE})")
    print('='*60)
    
    if TEST_MODE == 'store':
        # Load from store - simulates what validation does
        store = BackupStoreV2(STORE_PATH)
        manifest = load_snapshot_v2(store, SNAPSHOT_VERSION)
        
        # Get chunk version from manifest
        chunk_versions = manifest.get("regions", {}).get(region_path, {})
        coord = f"{cx},{cz}"
        ver_info = chunk_versions.get(coord)
        
        if ver_info is None:
            print(f"  Chunk not in manifest for snapshot {SNAPSHOT_VERSION}")
            store.close()
            continue
        
        if isinstance(ver_info, int):
            chunk_version = ver_info
        elif isinstance(ver_info, str) and ver_info.startswith("D:"):
            chunk_version = int(ver_info[2:])
        else:
            print(f"  Invalid version info: {ver_info}")
            store.close()
            continue
        
        print(f"  Chunk version in manifest: {ver_info} -> {chunk_version}")
        
        # Get restored blob from store
        restored_blob = _get_chunk_blob_v2(store, region_path, cx, cz, chunk_version)
        store.close()
        
        if not restored_blob:
            print(f"  Could not restore chunk from store")
            continue
        
        # Get original blob from world file
        original_world = WORLDS[1]  # Most recent world for snapshot 6
        full_path = f"{original_world}/{region_path}"
        try:
            rf = RegionFile(full_path)
            orig_result = rf.get_chunk_raw(cx, cz)
            if not orig_result:
                print(f"  Original chunk not found in world")
                continue
            orig_blob, _ = orig_result
        except Exception as e:
            print(f"  Error loading original: {e}")
            continue
        
        # Parse both
        orig_raw = decompress_chunk_blob(orig_blob)
        rest_raw = decompress_chunk_blob(restored_blob)
        
        if not orig_raw or not rest_raw:
            print(f"  Decompression failed")
            continue
        
        _, nbt0 = parse_nbt(orig_raw, compressed=False)
        _, nbt1 = parse_nbt(rest_raw, compressed=False)
        
        print(f"  Original blob: {len(orig_blob)} bytes")
        print(f"  Restored blob: {len(restored_blob)} bytes")
        
        # Compare canonical hashes (what validation does)
        orig_hash = hash_chunk_canonical(orig_blob, 'aggressive', use_level2=True)
        rest_hash = hash_chunk_canonical(restored_blob, 'aggressive', use_level2=True)
        print(f"  Original hash:  {orig_hash[:32]}...")
        print(f"  Restored hash:  {rest_hash[:32]}...")
        print(f"  Hash match: {orig_hash == rest_hash}")
        
        if orig_hash != rest_hash:
            # Detailed comparison
            canon0 = canonicalize_chunk_level2(copy.deepcopy(nbt0))
            canon1 = canonicalize_chunk_level2(copy.deepcopy(nbt1))
            hash_canon0 = canonicalize_chunk_level2_for_hash(copy.deepcopy(canon0))
            hash_canon1 = canonicalize_chunk_level2_for_hash(copy.deepcopy(canon1))
            
            bytes0 = serialize_nbt_canonical('', hash_canon0)
            bytes1 = serialize_nbt_canonical('', hash_canon1)
            
            if bytes0 != bytes1:
                print(f"\n  Serialized sizes: {len(bytes0)} vs {len(bytes1)}")
                # Find first difference
                for i in range(min(len(bytes0), len(bytes1))):
                    if bytes0[i] != bytes1[i]:
                        print(f"  First diff at byte {i}")
                        print(f"    Original: {bytes0[max(0,i-5):i+10].hex()}")
                        print(f"    Restored: {bytes1[max(0,i-5):i+10].hex()}")
                        break
        continue
    
    # Direct mode - load from both worlds
    nbt_list = []
    for i, world in enumerate(WORLDS):
        full_path = f"{world}/{region_path}"
        try:
            rf = RegionFile(full_path)
            if rf.is_empty:
                print(f"  World{i}: empty region file")
                nbt_list.append(None)
                continue
            blob, _ = rf.get_chunk_raw(cx, cz)
            if not blob:
                print(f"  World{i}: chunk not present")
                nbt_list.append(None)
                continue
            raw = decompress_chunk(blob[5:], 2)
            _, nbt = parse_nbt(raw, compressed=False)
            nbt_list.append(nbt)
            print(f"  World{i}: loaded OK")
        except FileNotFoundError:
            print(f"  World{i}: region file not found")
            nbt_list.append(None)
        except Exception as e:
            print(f"  World{i}: error: {e}")
            nbt_list.append(None)
    
    if len(nbt_list) < 2 or nbt_list[0] is None or nbt_list[1] is None:
        print("  Skipping - missing data")
        continue
    
    nbt0, nbt1 = nbt_list[0], nbt_list[1]
    
    # Canonicalize both
    canon0 = canonicalize_chunk_level2(copy.deepcopy(nbt0))
    canon1 = canonicalize_chunk_level2(copy.deepcopy(nbt1))
    
    # Compute diff
    diff = compute_nbt_diff(canon0, canon1, 'strict', '')
    print(f"\n  Diff has {len(diff)} operations")
    
    # Apply diff
    restored = apply_nbt_diff(copy.deepcopy(canon0), diff)
    
    # Reencode
    try:
        restored = _reencode_blocks(restored)
    except Exception as e:
        print(f"  Reencode error: {e}")
    
    # Canonicalize for hash
    hash_canon0 = canonicalize_chunk_level2_for_hash(copy.deepcopy(canon0))
    hash_canon1 = canonicalize_chunk_level2_for_hash(copy.deepcopy(canon1))
    hash_restored = canonicalize_chunk_level2_for_hash(copy.deepcopy(restored))
    
    # Hash
    bytes0 = serialize_nbt_canonical('', hash_canon0)
    bytes1 = serialize_nbt_canonical('', hash_canon1)
    bytes_r = serialize_nbt_canonical('', hash_restored)
    
    h0 = hash_bytes(bytes0)
    h1 = hash_bytes(bytes1)
    hr = hash_bytes(bytes_r)
    
    print(f"\n  Hash canon0:    {h0[:32]}...")
    print(f"  Hash canon1:    {h1[:32]}...")
    print(f"  Hash restored:  {hr[:32]}...")
    print(f"  Match (r==1): {hr == h1}")
    
    if hr != h1:
        print(f"\n  === Investigating mismatch ===")
        
        # Find where the bytes differ
        min_len = min(len(bytes1), len(bytes_r))
        first_diff = None
        for i in range(min_len):
            if bytes1[i] != bytes_r[i]:
                first_diff = i
                break
        
        if first_diff is not None:
            print(f"  First byte difference at offset {first_diff}")
            print(f"    canon1:   {bytes1[max(0,first_diff-5):first_diff+10].hex()}")
            print(f"    restored: {bytes_r[max(0,first_diff-5):first_diff+10].hex()}")
        elif len(bytes1) != len(bytes_r):
            print(f"  Length difference: canon1={len(bytes1)}, restored={len(bytes_r)}")
        
        # Deep compare the structures
        def find_diff(d1, d2, path=""):
            if type(d1) != type(d2):
                return [(path, f"type mismatch: {type(d1).__name__} vs {type(d2).__name__}")]
            
            diffs = []
            if isinstance(d1, dict):
                all_keys = set(d1.keys()) | set(d2.keys())
                for k in all_keys:
                    if k not in d1:
                        diffs.append((f"{path}.{k}", "missing in d1"))
                    elif k not in d2:
                        diffs.append((f"{path}.{k}", "missing in d2"))
                    else:
                        diffs.extend(find_diff(d1[k], d2[k], f"{path}.{k}"))
            elif isinstance(d1, list):
                if len(d1) != len(d2):
                    diffs.append((path, f"list length: {len(d1)} vs {len(d2)}"))
                for i in range(min(len(d1), len(d2))):
                    diffs.extend(find_diff(d1[i], d2[i], f"{path}[{i}]"))
            elif d1 != d2:
                # Check for -0.0 vs 0.0
                if isinstance(d1, float) and isinstance(d2, float):
                    if d1 == d2:  # Equal but different bytes
                        import struct
                        b1 = struct.pack('>d', d1)
                        b2 = struct.pack('>d', d2)
                        if b1 != b2:
                            diffs.append((path, f"float byte diff: {b1.hex()} vs {b2.hex()}"))
                    else:
                        diffs.append((path, f"float: {d1} vs {d2}"))
                else:
                    diffs.append((path, f"value: {repr(d1)[:50]} vs {repr(d2)[:50]}"))
            return diffs
        
        diffs = find_diff(hash_canon1, hash_restored)
        print(f"\n  Structure differences: {len(diffs)}")
        for path, desc in diffs[:20]:
            print(f"    {path}: {desc}")
        if len(diffs) > 20:
            print(f"    ... and {len(diffs) - 20} more")
