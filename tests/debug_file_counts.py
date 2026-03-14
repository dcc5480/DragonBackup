#!/usr/bin/env python3
"""
Debug file count discrepancies between backup and validation.

Find which files are in the manifest but not being counted during validation.
"""

import sys
import json
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from mcbackup.store_v2 import BackupStoreV2
from mcbackup.nbt import parse_nbt
from mcbackup.chunk_diff import is_nbt_file, is_nbt_data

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

with open(manifest_path, 'r') as f:
    manifest = json.load(f)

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
