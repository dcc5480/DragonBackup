#!/usr/bin/env python3
"""Debug the single remaining hash mismatch for chunk (0,0)."""
import os
import sys
import copy
import json

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.region import RegionFile
from dragonbackup.nbt import parse_nbt, serialize_nbt
from dragonbackup.hashing import hash_chunk_canonical, decompress_chunk_blob
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2,
    canonicalize_chunk_level2_for_hash,
    compute_nbt_diff,
    apply_nbt_diff,
    _reencode_blocks
)
import zlib
import struct

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')


def make_blob(nbt_data):
    raw = serialize_nbt('', nbt_data, compress=False)
    compressed = zlib.compress(raw)
    return struct.pack('>I', len(compressed) + 1) + bytes([2]) + compressed


def find_diff_keys(d1, d2, path=""):
    """Recursively find differences between two dicts."""
    diffs = []
    
    all_keys = set(d1.keys()) | set(d2.keys())
    for key in all_keys:
        current_path = f"{path}.{key}" if path else key
        
        if key not in d1:
            diffs.append(f"{current_path}: only in d2")
        elif key not in d2:
            diffs.append(f"{current_path}: only in d1")
        elif type(d1[key]) != type(d2[key]):
            diffs.append(f"{current_path}: type diff {type(d1[key]).__name__} vs {type(d2[key]).__name__}")
        elif isinstance(d1[key], dict):
            diffs.extend(find_diff_keys(d1[key], d2[key], current_path))
        elif isinstance(d1[key], list):
            if len(d1[key]) != len(d2[key]):
                diffs.append(f"{current_path}: list length {len(d1[key])} vs {len(d2[key])}")
            else:
                for i, (a, b) in enumerate(zip(d1[key], d2[key])):
                    if isinstance(a, dict) and isinstance(b, dict):
                        diffs.extend(find_diff_keys(a, b, f"{current_path}[{i}]"))
                    elif a != b:
                        diffs.append(f"{current_path}[{i}]: value diff")
        elif d1[key] != d2[key]:
            diffs.append(f"{current_path}: value diff {d1[key]} vs {d2[key]}")
    
    return diffs


def main():
    region_0 = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    region_1 = os.path.join(WORLD_1, 'region', 'r.0.0.mca')
    
    rf_0 = RegionFile(region_0)
    rf_1 = RegionFile(region_1)
    
    x, z = 0, 0
    
    result_0 = rf_0.get_chunk_raw(x, z)
    result_1 = rf_1.get_chunk_raw(x, z)
    
    blob_0, _ = result_0
    blob_1, _ = result_1
    
    # Get canonicalized forms for hashing
    raw_0 = decompress_chunk_blob(blob_0)
    raw_1 = decompress_chunk_blob(blob_1)
    _, nbt_0 = parse_nbt(raw_0, compressed=False)
    _, nbt_1 = parse_nbt(raw_1, compressed=False)
    
    # Simulate diff apply
    canon_0 = canonicalize_chunk_level2(copy.deepcopy(nbt_0))
    canon_1 = canonicalize_chunk_level2(copy.deepcopy(nbt_1))
    
    diff_ops = compute_nbt_diff(canon_0, canon_1)
    print(f"Diff operations: {len(diff_ops)}")
    
    restored = apply_nbt_diff(copy.deepcopy(canon_0), diff_ops)
    reencoded = _reencode_blocks(restored)
    
    # Now canonicalize for hash comparison
    orig_for_hash = canonicalize_chunk_level2_for_hash(copy.deepcopy(nbt_1))
    rest_for_hash = canonicalize_chunk_level2_for_hash(copy.deepcopy(reencoded))
    
    # Find key differences
    print("\nKey differences in canonicalized forms:")
    diffs = find_diff_keys(orig_for_hash, rest_for_hash)
    for d in diffs[:20]:
        print(f"  {d}")
    
    # Serialize both and compare bytes
    orig_bytes = serialize_nbt('', orig_for_hash, compress=False)
    rest_bytes = serialize_nbt('', rest_for_hash, compress=False)
    
    print(f"\nSerialized sizes: orig={len(orig_bytes)}, rest={len(rest_bytes)}")
    
    if orig_bytes != rest_bytes:
        # Find first difference
        for i, (a, b) in enumerate(zip(orig_bytes, rest_bytes)):
            if a != b:
                print(f"First byte difference at position {i}: {a} vs {b}")
                print(f"  Context: {orig_bytes[max(0,i-10):i+10]}")
                print(f"  vs:      {rest_bytes[max(0,i-10):i+10]}")
                break


if __name__ == '__main__':
    main()
