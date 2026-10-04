#!/usr/bin/env python3
"""
Debug file count discrepancies between backup and validation.

Find which files are in the manifest but not being counted during validation.
"""

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import load_snapshot_v2
from dragonbackup.nbt import parse_nbt
from dragonbackup.chunk_diff import is_nbt_file, is_nbt_data

STORE_PATH = 'tmp/test_1710_strict'
WORLD_PATH = Path('Sample Worlds/Tests/the-1710-pack/world-monthly.11')
SNAPSHOT_ID = 1  # Second snapshot

NBT_EXTENSIONS = {'.dat', '.dat_old', '.nbt', '.dat_mcr', '.schematic'}
EXCLUDED_FILES = {'session.lock', '.DS_Store', 'Thumbs.db', 'desktop.ini', '.gitignore'}

store = BackupStoreV2(STORE_PATH)

# Load manifest for snapshot
manifest_path = store.get_snapshot_path(SNAPSHOT_ID)
if not manifest_path.exists():
    print(f"No manifest for snapshot {SNAPSHOT_ID}")
    sys.exit(1)

manifest = load_snapshot_v2(store, SNAPSHOT_ID)

print(f"Manifest path: {manifest_path}")
print(f"World path: {WORLD_PATH}")
print()

# Simulate exactly what validation does - track every file and why it's skipped
files_in_manifest = 0
files_counted = 0
files_skipped_dict = []      # ver_info is dict (error entry)
files_skipped_not_exist = [] # orig_file doesn't exist
files_skipped_unknown_ver = [] # unknown version format

for file_key, ver_info in manifest.get("other_files", {}).items():
    files_in_manifest += 1
    
    # Check 1: Is ver_info a dict (error entry)?
    if isinstance(ver_info, dict):
        files_skipped_dict.append((file_key, ver_info))
        continue
    
    # Check 2: Does orig_file exist?
    orig_file = WORLD_PATH / file_key
    if not orig_file.exists():
        files_skipped_not_exist.append(file_key)
        continue
    
    # Check 3: Is version format valid?
    if isinstance(ver_info, int):
        files_counted += 1
    elif isinstance(ver_info, str) and ver_info.startswith("D:"):
        files_counted += 1
    else:
        files_skipped_unknown_ver.append((file_key, ver_info))
        continue

print(f"Files in manifest: {files_in_manifest}")
print(f"Files that would be counted: {files_counted}")
print(f"Files skipped (total): {files_in_manifest - files_counted}")
print()

print(f"=== Skipped: dict/error entries ({len(files_skipped_dict)}) ===")
for f, v in files_skipped_dict[:30]:
    print(f"  {f}: {v}")
if len(files_skipped_dict) > 30:
    print(f"  ... and {len(files_skipped_dict) - 30} more")
print()

print(f"=== Skipped: file doesn't exist in world ({len(files_skipped_not_exist)}) ===")
for f in files_skipped_not_exist[:30]:
    print(f"  {f}")
if len(files_skipped_not_exist) > 30:
    print(f"  ... and {len(files_skipped_not_exist) - 30} more")
print()

print(f"=== Skipped: unknown version format ({len(files_skipped_unknown_ver)}) ===")
for f, v in files_skipped_unknown_ver[:30]:
    print(f"  {f}: {type(v).__name__} = {v}")
if len(files_skipped_unknown_ver) > 30:
    print(f"  ... and {len(files_skipped_unknown_ver) - 30} more")

# Now do full validation simulation to find exactly which files fail
print("\n\n" + "="*60)
print("FULL VALIDATION SIMULATION")
print("="*60)

from dragonbackup.snapshot_v2 import _resolve_file_diff
from dragonbackup.validate import is_nbt_data, validate_file

files_valid = 0
files_invalid = 0
files_error = []

for file_key, ver_info in manifest.get("other_files", {}).items():
    if isinstance(ver_info, dict):
        continue
    
    orig_file = WORLD_PATH / file_key
    if not orig_file.exists():
        continue
    
    # Parse version info
    if isinstance(ver_info, int):
        file_version = ver_info
        is_diff = False
    elif isinstance(ver_info, str) and ver_info.startswith("D:"):
        file_version = int(ver_info[2:])
        is_diff = True
    else:
        continue
    
    # Load from store
    try:
        if is_diff:
            stored_data = _resolve_file_diff(store, file_key, file_version)
        else:
            stored_data = store.files.get(file_key, file_version)
    except Exception as e:
        files_invalid += 1
        files_error.append((file_key, f"Load error: {e}"))
        continue
    
    if stored_data is None:
        files_invalid += 1
        files_error.append((file_key, "Not found in store"))
        continue
    
    # Read original
    try:
        with open(orig_file, 'rb') as f:
            orig_data = f.read()
    except Exception as e:
        files_invalid += 1
        files_error.append((file_key, f"Read error: {e}"))
        continue
    
    # Validate
    is_valid, issues = validate_file(file_key, orig_data, stored_data)
    if is_valid:
        files_valid += 1
    else:
        files_invalid += 1
        files_error.append((file_key, "; ".join(issues[:3])))

print(f"Files validated: {files_valid + files_invalid}")
print(f"Files valid: {files_valid}")
print(f"Files invalid: {files_invalid}")
print()

print(f"=== Invalid files ({len(files_error)}) ===")
for f, reason in files_error[:3]:  # Just check first 3
    ver_info = manifest.get("other_files", {}).get(f)
    print(f"  {f}")
    print(f"    ver_info: {ver_info}")
    print(f"    Reason: {reason}")
    
    # Check actual key format in original NBT
    orig_file = WORLD_PATH / f
    if orig_file.exists():
        from dragonbackup.nbt import parse_nbt
        with open(orig_file, 'rb') as fp:
            _, orig_nbt = parse_nbt(fp.read(), compressed=True)
        features = orig_nbt.get('data', {}).get('Features', {})
        print(f"    Original Features keys (first 5): {list(features.keys())[:5]}")
    
    # Check if file exists in store at different versions
    if "Not found in store" in reason:
        print(f"    Checking store for this file...")
        for v in range(10):  # Check versions 0-9
            data = store.files.get(f, v)
            if data is not None:
                is_diff_flag = store.files.is_diff(f, v)
                print(f"      Version {v}: {len(data)} bytes, is_diff={is_diff_flag}")
                
                # If it's a diff, try to deserialize and apply it
                if is_diff_flag:
                    from dragonbackup.chunk_diff import deserialize_diff, apply_nbt_file_diff
                    try:
                        diff = deserialize_diff(data)
                        print(f"        base_hash: {diff.base_hash}")
                        print(f"        operations ({len(diff.operations)}):")
                        for path, op, val in diff.operations[:5]:
                            print(f"          {op.name}: {path}")
                        if len(diff.operations) > 5:
                            print(f"          ... and {len(diff.operations) - 5} more")
                        
                        # Try to apply the diff
                        base_ver = int(diff.base_hash.split(':')[-1])
                        base_data = store.files.get(f, base_ver)
                        if base_data:
                            print(f"        base_data: {len(base_data)} bytes")
                            try:
                                result = apply_nbt_file_diff(base_data, diff)
                                if result:
                                    print(f"        apply_nbt_file_diff: SUCCESS {len(result)} bytes")
                                else:
                                    print(f"        apply_nbt_file_diff: returned None")
                                    # Try to get more details
                                    import gzip
                                    from dragonbackup.nbt import parse_nbt
                                    from dragonbackup.chunk_diff import apply_nbt_diff
                                    _, base_nbt = parse_nbt(base_data, compressed=True)
                                    print(f"        base_nbt parsed OK, keys: {list(base_nbt.keys())[:5]}")
                                    result_nbt = apply_nbt_diff(base_nbt, diff.operations)
                                    print(f"        apply_nbt_diff returned: {type(result_nbt)}")
                            except Exception as e2:
                                import traceback
                                print(f"        apply_nbt_file_diff ERROR: {e2}")
                                traceback.print_exc()
                    except Exception as e:
                        print(f"        ERROR: {e}")
