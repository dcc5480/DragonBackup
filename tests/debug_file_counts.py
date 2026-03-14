#!/usr/bin/env python3
"""
Debug file count discrepancies between backup and validation.

User reported:
- Validation: 4320/4338 total, 3690/3708 NBT, 630/630 binary
- Backup:     4338 total, 3707 NBT, 631 binary

Issues:
1. 18 files unaccounted for in validation (4338-4320=18, 3708-3690=18)
2. 1 file counted differently (NBT vs binary): backup=3707+631=4338, validation=3708+630=4338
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

NBT_EXTENSIONS = {'.dat', '.dat_old', '.nbt', '.schematic'}
EXCLUDED_FILES = {'session.lock', '.DS_Store', 'Thumbs.db', 'desktop.ini', '.gitignore'}

store = BackupStoreV2(STORE_PATH)

# Load manifest for snapshot
manifest_path = store.get_snapshot_path(SNAPSHOT_ID)
if not manifest_path.exists():
    print(f"No manifest for snapshot {SNAPSHOT_ID}")
    sys.exit(1)

with open(manifest_path, 'r') as f:
    manifest = json.load(f)

manifest_files = set()
for file_key, ver_info in manifest.get("other_files", {}).items():
    if not isinstance(ver_info, dict):  # Skip error entries
        manifest_files.add(file_key)

print(f"Files in manifest: {len(manifest_files)}")

# Scan world directory
world_files = set()
for path in WORLD_PATH.rglob('*'):
    if path.is_file():
        if path.name in EXCLUDED_FILES:
            continue
        if path.suffix.lower() in {'.mca', '.mcr'}:
            continue
        if 'region' in str(path.relative_to(WORLD_PATH)).split('/'):
            # Skip files inside region directories
            if path.suffix.lower() in {'.mca', '.mcr'}:
                continue
        rel_path = str(path.relative_to(WORLD_PATH))
        world_files.add(rel_path)

print(f"Files in world: {len(world_files)}")

# Find differences
in_manifest_not_world = manifest_files - world_files
in_world_not_manifest = world_files - manifest_files

print(f"\nIn manifest but not in world ({len(in_manifest_not_world)}):")
for f in sorted(in_manifest_not_world)[:20]:
    print(f"  {f}")
if len(in_manifest_not_world) > 20:
    print(f"  ... and {len(in_manifest_not_world) - 20} more")

print(f"\nIn world but not in manifest ({len(in_world_not_manifest)}):")
for f in sorted(in_world_not_manifest)[:20]:
    print(f"  {f}")
if len(in_world_not_manifest) > 20:
    print(f"  ... and {len(in_world_not_manifest) - 20} more")

# Check NBT vs binary classification for files in both
print("\n\nChecking NBT vs binary classification for common files:")
nbt_by_ext = 0
nbt_by_content = 0
binary_by_ext = 0
nbt_ext_but_binary = []

for file_key in sorted(manifest_files & world_files):
    file_path = WORLD_PATH / file_key
    ext = file_path.suffix.lower()
    
    has_nbt_ext = ext in NBT_EXTENSIONS
    
    try:
        with open(file_path, 'rb') as f:
            data = f.read()
        has_nbt_content = is_nbt_data(data)
    except:
        has_nbt_content = False
    
    if has_nbt_ext:
        nbt_by_ext += 1
        if has_nbt_content:
            nbt_by_content += 1
        else:
            nbt_ext_but_binary.append(file_key)
    else:
        binary_by_ext += 1

print(f"Files with NBT extension: {nbt_by_ext}")
print(f"Files with NBT extension AND NBT content: {nbt_by_content}")
print(f"Files with NBT extension but binary content: {len(nbt_ext_but_binary)}")
print(f"Files with non-NBT extension: {binary_by_ext}")
print(f"\nExpected counts:")
print(f"  NBT files (by content): {nbt_by_content}")
print(f"  Binary files: {len(nbt_ext_but_binary) + binary_by_ext}")
print(f"  Total: {nbt_by_content + len(nbt_ext_but_binary) + binary_by_ext}")

# Check for version format issues
print("\n\nChecking for files with unknown version formats:")
unknown_format = []
for file_key, ver_info in manifest.get("other_files", {}).items():
    if isinstance(ver_info, dict):
        unknown_format.append((file_key, "dict (error entry)"))
    elif isinstance(ver_info, int):
        pass  # OK
    elif isinstance(ver_info, str) and ver_info.startswith("D:"):
        pass  # OK
    else:
        unknown_format.append((file_key, f"unknown: {type(ver_info).__name__} = {ver_info}"))

print(f"Files with unknown version format: {len(unknown_format)}")
for f, reason in unknown_format[:20]:
    print(f"  {f}: {reason}")
