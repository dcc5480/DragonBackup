#!/usr/bin/env python3
"""Debug script to trace chunk restoration errors in 1.14.1 worlds."""

import sys
sys.path.insert(0, 'src')

from pathlib import Path
from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.chunk_diff import deserialize_diff, apply_nbt_diff
from dragonbackup.nbt import parse_nbt, serialize_nbt
from dragonbackup.region import RegionFile
import traceback

STORE_PATH = Path("tmp/test_1141_strict")
WORLD_PATH = Path("Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-2")
TEST_REGION = "DIM-1/region/r.-1.-1.mca"
TEST_CX, TEST_CZ = 3, 5

store = BackupStoreV2(STORE_PATH)

# Get chunk versions
print(f"Checking chunk {TEST_REGION}:{TEST_CX},{TEST_CZ}")
print()

for v in range(5):
    data = store.chunks.get(TEST_REGION, TEST_CX, TEST_CZ, v)
    if data is not None:
        is_diff = store.chunks.is_diff(TEST_REGION, TEST_CX, TEST_CZ, v)
        print(f"Version {v}: {len(data)} bytes, is_diff={is_diff}")
        
        if is_diff:
            diff = deserialize_diff(data)
            print(f"  base_hash: {diff.base_hash}")
            print(f"  operations ({len(diff.operations)}):")
            for path, op, val in diff.operations[:10]:
                val_preview = str(val)[:50] if val else None
                print(f"    {op.name}: {path} = {val_preview}")
            if len(diff.operations) > 10:
                print(f"    ... and {len(diff.operations) - 10} more")

print()

# Try to restore chunk at version 2 (third snapshot)
print("Attempting to restore chunk at version 2...")

def parse_stored_chunk(data: bytes):
    """Parse chunk data from store format (region format or 1-byte compression + raw NBT)."""
    if len(data) < 5:
        return parse_nbt(data, compressed=False)
    
    # Check if region format (4-byte length + 1-byte compression + compressed data)
    potential_len = int.from_bytes(data[:4], 'big')
    if 1 <= potential_len <= len(data) - 4:
        # Region format
        compression_type = data[4]
        compressed_data = data[5:5+potential_len-1]
        
        import zlib, gzip
        if compression_type == 1:  # GZip
            raw_nbt = gzip.decompress(compressed_data)
        elif compression_type == 2:  # Zlib
            raw_nbt = zlib.decompress(compressed_data)
        elif compression_type == 3:  # Uncompressed
            raw_nbt = compressed_data
        else:
            raise ValueError(f"Unknown compression type: {compression_type}")
        
        return parse_nbt(raw_nbt, compressed=False)
    else:
        # Store format: 1-byte compression type + raw NBT
        compression_type = data[0]
        raw_nbt = data[1:]
        return parse_nbt(raw_nbt, compressed=False)

# Get base chunk at version 0
base_data = store.chunks.get(TEST_REGION, TEST_CX, TEST_CZ, 0)
if base_data is None:
    print("ERROR: No base chunk at version 0")
    sys.exit(1)

print(f"Base chunk: {len(base_data)} bytes, first bytes: {base_data[:10].hex()}")
_, base_nbt = parse_stored_chunk(base_data)
print(f"Base NBT keys: {list(base_nbt.keys())}")

# Show Palette in stored version 0
sections_v0 = base_nbt.get('Level', {}).get('Sections', [])
if len(sections_v0) > 0:
    palette_v0 = sections_v0[0].get('Palette', [])
    print(f"Stored v0 Sections[0].Palette ({len(palette_v0)} items):")
    for i, item in enumerate(palette_v0[:5]):
        print(f"  [{i}]: {item}")
        
# Check if canonicalize_chunk_level2 changes the Palette
from dragonbackup.chunk_diff import canonicalize_chunk_level2
canon_v0 = canonicalize_chunk_level2(base_nbt)
canon_sections = canon_v0.get('Level', {}).get('Sections', [])
if len(canon_sections) > 0:
    canon_palette = canon_sections[0].get('Palette', [])
    print(f"Canonicalized v0 Sections[0].Palette ({len(canon_palette)} items):")
    for i, item in enumerate(canon_palette[:5]):
        print(f"  [{i}]: {item}")

# Also load actual worlds to compare
for world_idx in range(3):
    world_path = Path(f"Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-{world_idx}")
    region_path = world_path / TEST_REGION
    if region_path.exists():
        print(f"\nActual world {world_idx} chunk:")
        region = RegionFile(region_path)
        chunk = region.get_chunk(TEST_CX, TEST_CZ)
        if chunk:
            chunk_bytes = chunk.decompress()
            _, nbt = parse_nbt(chunk_bytes, compressed=False)
            sections = nbt.get('Level', {}).get('Sections', [])
            if len(sections) > 0:
                palette = sections[0].get('Palette', [])
                print(f"  Sections[0].Palette ({len(palette)} items):")
                for i, item in enumerate(palette[:5]):
                    print(f"    [{i}]: {item}")

# Check if version 1 exists and is a diff
v1_data = store.chunks.get(TEST_REGION, TEST_CX, TEST_CZ, 1)
if v1_data:
    is_diff_1 = store.chunks.is_diff(TEST_REGION, TEST_CX, TEST_CZ, 1)
    print(f"\nVersion 1: {len(v1_data)} bytes, is_diff={is_diff_1}")
    
    if is_diff_1:
        diff1 = deserialize_diff(v1_data)
        print(f"Applying diff 1 ({len(diff1.operations)} ops)...")
        try:
            result1 = apply_nbt_diff(base_nbt, diff1.operations)
            print(f"  Success! Result keys: {list(result1.keys())}")
            base_nbt = result1
        except Exception as e:
            print(f"  ERROR applying diff 1: {e}")
            traceback.print_exc()

# Check version 2
v2_data = store.chunks.get(TEST_REGION, TEST_CX, TEST_CZ, 2)
if v2_data:
    is_diff_2 = store.chunks.is_diff(TEST_REGION, TEST_CX, TEST_CZ, 2)
    print(f"\nVersion 2: {len(v2_data)} bytes, is_diff={is_diff_2}")
    
    if is_diff_2:
        diff2 = deserialize_diff(v2_data)
        print(f"Diff 2 operations ({len(diff2.operations)}):")
        
        # Find operations involving 'Properties'
        props_ops = [(p, o, v) for p, o, v in diff2.operations if 'Properties' in p]
        print(f"  Operations involving 'Properties': {len(props_ops)}")
        for path, op, val in props_ops[:5]:
            print(f"    {op.name}: {path}")
        
        print(f"\nApplying diff 2 ({len(diff2.operations)} ops)...")
        try:
            result2 = apply_nbt_diff(base_nbt, diff2.operations)
            print(f"  Success!")
        except KeyError as e:
            print(f"  KeyError: {e}")
            
            # Find which operation caused the error
            print("\n  Tracing error...")
            for i, (path, op, val) in enumerate(diff2.operations):
                try:
                    base_nbt = apply_nbt_diff(base_nbt, [(path, op, val)])
                except KeyError as e2:
                    print(f"  Failed on operation {i}: {op.name} {path}")
                    print(f"    KeyError: {e2}")
                    
                    # Show what the path looks like
                    from dragonbackup.chunk_diff import _parse_path
                    parts = _parse_path(path)
                    print(f"    Parsed path: {parts}")
                    
                    # Try to navigate manually
                    current = base_nbt
                    for j, part in enumerate(parts[:-1]):
                        try:
                            if isinstance(part, int):
                                current = current[part]
                            elif hasattr(part, 'y'):  # YIndexedSection
                                # Find section
                                found = False
                                for sec in current:
                                    if sec.get('Y') == part.y:
                                        current = sec
                                        found = True
                                        break
                                if not found:
                                    print(f"    Section Y={part.y} not found")
                                    break
                            else:
                                current = current[part]
                            print(f"    After part {j} ({part}): type={type(current).__name__}, keys={list(current.keys())[:5] if isinstance(current, dict) else 'N/A'}")
                        except Exception as nav_e:
                            print(f"    Navigation failed at part {j} ({part}): {nav_e}")
                            break
                    break
        except Exception as e:
            print(f"  ERROR: {e}")
            traceback.print_exc()
