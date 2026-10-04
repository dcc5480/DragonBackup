#!/usr/bin/env python3
"""Debug AE2 spawndata file corruption."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import load_snapshot_v2
from dragonbackup.nbt import parse_nbt
from dragonbackup.hashing import hash_bytes
import gzip

STORE_PATH = 'tmp/test_1710_strict'
TEST_FILES = [
    'AE2/spawndata/0_-1_-4.dat',
    'AE2/spawndata/0_0_-1.dat', 
    'AE2/spawndata/0_11_5.dat',
]

# World paths: monthly.21 is oldest (snapshot 0), monthly.11 is second (snapshot 1)
WORLD_OLDEST = 'Sample Worlds/Tests/the-1710-pack/world-monthly.21'
WORLD_SECOND = 'Sample Worlds/Tests/the-1710-pack/world-monthly.11'

# Check original files from both worlds
print("=== Checking files in OLDEST world (monthly.21, snapshot 0) ===")
for rel_path in TEST_FILES:
    orig_path = f'{WORLD_OLDEST}/{rel_path}'
    try:
        with open(orig_path, 'rb') as f:
            orig_data = f.read()
        print(f"\n{rel_path}:")
        print(f"  Size: {len(orig_data)} bytes")
        print(f"  First 20 bytes: {orig_data[:20].hex()}")
        
        # Check if gzipped
        if orig_data[:2] == b'\x1f\x8b':
            print("  Format: gzipped")
            decompressed = gzip.decompress(orig_data)
            print(f"  Decompressed size: {len(decompressed)} bytes")
            print(f"  Decompressed first 20: {decompressed[:20].hex()}")
            # Try parsing
            try:
                _, nbt = parse_nbt(decompressed, compressed=False)
                print(f"  Parse: SUCCESS - {len(nbt)} keys")
            except Exception as e:
                print(f"  Parse: FAILED - {e}")
        else:
            print(f"  Format: raw (first byte: {orig_data[0]:02x})")
            try:
                _, nbt = parse_nbt(orig_data, compressed=False)
                print(f"  Parse: SUCCESS - {len(nbt)} keys")
            except Exception as e:
                print(f"  Parse: FAILED - {e}")
    except FileNotFoundError:
        print(f"\n{rel_path}: FILE NOT FOUND")

print("\n\n=== Checking files in SECOND world (monthly.11, snapshot 1) ===")
for rel_path in TEST_FILES:
    orig_path = f'{WORLD_SECOND}/{rel_path}'
    try:
        with open(orig_path, 'rb') as f:
            orig_data = f.read()
        print(f"\n{rel_path}:")
        print(f"  Size: {len(orig_data)} bytes")
        print(f"  First 20 bytes: {orig_data[:20].hex()}")
        
        # Check if gzipped
        if orig_data[:2] == b'\x1f\x8b':
            print("  Format: gzipped")
            decompressed = gzip.decompress(orig_data)
            print(f"  Decompressed size: {len(decompressed)} bytes")
            print(f"  Decompressed first 20: {decompressed[:20].hex()}")
            # Try parsing
            try:
                _, nbt = parse_nbt(decompressed, compressed=False)
                print(f"  Parse: SUCCESS - {len(nbt)} keys")
            except Exception as e:
                print(f"  Parse: FAILED - {e}")
        else:
            print(f"  Format: raw (first byte: {orig_data[0]:02x})")
            try:
                _, nbt = parse_nbt(orig_data, compressed=False)
                print(f"  Parse: SUCCESS - {len(nbt)} keys")
            except Exception as e:
                print(f"  Parse: FAILED - {e}")
    except FileNotFoundError:
        print(f"\n{rel_path}: FILE NOT FOUND")

# Check what's stored in snapshot 1 (second snapshot, 0-indexed)
print("\n\n=== Checking stored files in snapshot 1 ===")
store = BackupStoreV2(STORE_PATH)
manifest = load_snapshot_v2(store, 1)

for rel_path in TEST_FILES:
    print(f"\n{rel_path}:")
    ver_info = manifest.get('other_files', {}).get(rel_path)
    print(f"  Version info: {ver_info}")
    
    if ver_info is None:
        print("  NOT IN MANIFEST")
        continue
    
    # Get the version number
    if isinstance(ver_info, str) and ver_info.startswith('D:'):
        version = int(ver_info[2:])
        is_diff = True
    else:
        version = ver_info
        is_diff = False
    
    print(f"  Version: {version}, is_diff: {is_diff}")
    
    # Get stored data
    stored_data = store.files.get(rel_path, version)
    if stored_data is None:
        print("  STORED DATA: None")
        continue
    
    print(f"  Stored size: {len(stored_data)} bytes")
    print(f"  Stored first 20: {stored_data[:20].hex()}")
    
    if is_diff:
        print("  Type: DIFF - checking diff structure")
        # Check if it starts with diff magic
        if stored_data[:4] == b'NDIF':
            print("  Has NDIF magic - valid diff format")
        else:
            print(f"  Missing NDIF magic! Starts with: {stored_data[:4]}")
    else:
        # Try to parse as NBT
        print("  Type: FULL - trying to parse")
        if stored_data[:2] == b'\x1f\x8b':
            print("  Stored as gzipped")
            try:
                decompressed = gzip.decompress(stored_data)
                _, nbt = parse_nbt(decompressed, compressed=False)
                print(f"  Parse: SUCCESS")
            except Exception as e:
                print(f"  Parse: FAILED - {e}")
        else:
            try:
                _, nbt = parse_nbt(stored_data, compressed=False)
                print(f"  Parse: SUCCESS")
            except Exception as e:
                print(f"  Parse: FAILED - {e}")

store.close()
