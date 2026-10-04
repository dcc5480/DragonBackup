#!/usr/bin/env python3
"""Debug chunk hash mismatch errors."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import load_snapshot_v2, _get_chunk_blob_v2
from dragonbackup.region import RegionFile
from dragonbackup.hashing import decompress_chunk_blob, hash_chunk_canonical
from dragonbackup.nbt import parse_nbt
from dragonbackup.chunk_diff import canonicalize_chunk_level2, _reencode_blocks, deserialize_diff, apply_nbt_diff
import copy

STORE_PATH = 'tmp/test_1710_strict'

# Test chunks that have errors
TEST_CHUNKS = [
    # Second snapshot - Sections ordering issue (fixed by sorting Sections by Y)
    ('DIM-1/region/r.-1.0.mca', 12, 10, 1, 'Sample Worlds/Tests/the-1710-pack/world-monthly.11'),
    ('DIM-1/region/r.-1.0.mca', 12, 11, 1, 'Sample Worlds/Tests/the-1710-pack/world-monthly.11'),
    # 7th snapshot - TileEntities sorting issue (fixed by NOT sorting general lists)
    ('region/r.3.0.mca', 21, 10, 6, 'Sample Worlds/Tests/the-1710-pack/world-hourly.0'),
    ('DIM6/region/r.3.0.mca', 26, 9, 6, 'Sample Worlds/Tests/the-1710-pack/world-hourly.0'),
    ('DIM_SPACESTATION18/region/r.-1.-1.mca', 31, 30, 6, 'Sample Worlds/Tests/the-1710-pack/world-hourly.0'),
]

store = BackupStoreV2(STORE_PATH)

for region_key, cx, cz, snap_id, world_path in TEST_CHUNKS:
    print(f"\n{'='*60}")
    print(f"Chunk: {region_key}:{cx},{cz} (snapshot {snap_id})")
    print(f"{'='*60}")
    
    # Load manifest
    manifest = load_snapshot_v2(store, snap_id)
    chunk_versions = manifest.get('regions', {}).get(region_key, {})
    coord = f"{cx},{cz}"
    ver_info = chunk_versions.get(coord)
    print(f"Version info: {ver_info}")
    
    if ver_info is None:
        print("NOT IN MANIFEST")
        continue
    
    if isinstance(ver_info, str) and ver_info.startswith('D:'):
        version = int(ver_info[2:])
        is_diff = True
    else:
        version = ver_info
        is_diff = False
    
    print(f"Version: {version}, is_diff: {is_diff}")
    
    # Get original chunk from world
    region_path = f"{world_path}/{region_key}"
    try:
        rf = RegionFile(region_path)
        raw_result = rf.get_chunk_raw(cx, cz)
        if raw_result is None:
            print("Chunk not found in region")
            continue
        orig_blob, _ = raw_result
        print(f"Original blob size: {len(orig_blob)} bytes")
        
        orig_raw = decompress_chunk_blob(orig_blob)
        _, orig_nbt = parse_nbt(orig_raw, compressed=False)
        print(f"Original NBT keys: {list(orig_nbt.keys())}")
    except Exception as e:
        print(f"Error reading original: {e}")
        continue
    
    # Get restored chunk
    restored_blob = _get_chunk_blob_v2(store, region_key, cx, cz, version)
    if restored_blob is None:
        print("RESTORED BLOB IS NONE")
        continue
    
    print(f"Restored blob size: {len(restored_blob)} bytes")
    
    restored_raw = decompress_chunk_blob(restored_blob)
    _, restored_nbt = parse_nbt(restored_raw, compressed=False)
    print(f"Restored NBT keys: {list(restored_nbt.keys())}")
    
    # Compare hashes
    orig_hash = hash_chunk_canonical(orig_blob, 'aggressive', use_level2=True)
    rest_hash = hash_chunk_canonical(restored_blob, 'aggressive', use_level2=True)
    print(f"\nOriginal hash:  {orig_hash[:16]}...")
    print(f"Restored hash:  {rest_hash[:16]}...")
    print(f"Match: {orig_hash == rest_hash}")
    
    if orig_hash != rest_hash:
        # Find differences
        print("\nLooking for differences...")
        
        # Check if it's a diff chain issue
        if is_diff:
            # Get the diff operations
            diff_data = store.chunks.get(region_key, cx, cz, version)
            diff = deserialize_diff(diff_data)
            print(f"Diff operations: {len(diff.operations)}")
            
            # Check for TRUNCATE operations
            for path, op, value in diff.operations:
                if 'TRUNCATE' in op.name:
                    print(f"  TRUNCATE: {path} -> {value}")
                elif 'REMOVE' in op.name:
                    print(f"  REMOVE: {path}")
        
        # Compare Level data
        orig_level = orig_nbt.get('Level', orig_nbt)
        rest_level = restored_nbt.get('Level', restored_nbt)
        
        # Check Entities
        orig_entities = orig_level.get('Entities', [])
        rest_entities = rest_level.get('Entities', [])
        if len(orig_entities) != len(rest_entities):
            print(f"  Entity count: {len(orig_entities)} vs {len(rest_entities)}")
        
        # Check TileEntities
        orig_tiles = orig_level.get('TileEntities', [])
        rest_tiles = rest_level.get('TileEntities', [])
        if len(orig_tiles) != len(rest_tiles):
            print(f"  TileEntity count: {len(orig_tiles)} vs {len(rest_tiles)}")
        
        # Check all top-level keys in Level
        print("\nComparing Level keys:")
        all_keys = set(orig_level.keys()) | set(rest_level.keys())
        for key in sorted(all_keys):
            orig_val = orig_level.get(key)
            rest_val = rest_level.get(key)
            
            if orig_val is None and rest_val is not None:
                print(f"  {key}: MISSING in original, present in restored")
            elif orig_val is not None and rest_val is None:
                print(f"  {key}: Present in original, MISSING in restored")
            elif isinstance(orig_val, list) and isinstance(rest_val, list):
                if len(orig_val) != len(rest_val):
                    print(f"  {key}: list length {len(orig_val)} vs {len(rest_val)}")
            elif orig_val != rest_val:
                if isinstance(orig_val, (int, str, float)):
                    print(f"  {key}: {orig_val} vs {rest_val}")
                else:
                    print(f"  {key}: values differ (type: {type(orig_val).__name__})")
        
        # Show diff operations
        print("\nDiff operations (all):")
        for path, op, value in diff.operations:
            val_str = str(value)[:50] if value is not None else 'None'
            print(f"  {op.name}: {path} = {val_str}")
        
        # Deep comparison to find exact differences
        def find_diffs(orig, rest, path=""):
            diffs = []
            # Check exact type match (including array wrapper types)
            if type(orig).__name__ != type(rest).__name__:
                return [(path, f"type: {type(orig).__name__} vs {type(rest).__name__}")]
            
            if isinstance(orig, dict):
                all_keys = set(orig.keys()) | set(rest.keys())
                for k in all_keys:
                    if k not in orig:
                        diffs.append((f"{path}.{k}", "MISSING in original"))
                    elif k not in rest:
                        diffs.append((f"{path}.{k}", "MISSING in restored"))
                    else:
                        diffs.extend(find_diffs(orig[k], rest[k], f"{path}.{k}"))
            elif isinstance(orig, list):
                if len(orig) != len(rest):
                    diffs.append((path, f"len: {len(orig)} vs {len(rest)}"))
                for i in range(min(len(orig), len(rest))):
                    diffs.extend(find_diffs(orig[i], rest[i], f"{path}[{i}]"))
            elif hasattr(orig, 'data'):  # Array types
                if list(orig.data) != list(rest.data):
                    diffs.append((path, f"array data differs"))
            elif orig != rest:
                diffs.append((path, f"{orig} vs {rest}"))
            return diffs
        
        print("\nDetailed differences (first 20):")
        diffs = find_diffs(orig_nbt, restored_nbt)
        for path, desc in diffs[:20]:
            print(f"  {path}: {desc}")
        
        if not diffs:
            print("  (No NBT differences found - issue is in serialization)")
            # Check raw serialization
            from dragonbackup.nbt import serialize_nbt
            orig_reserialized = serialize_nbt('', orig_nbt, compress=False)
            rest_reserialized = serialize_nbt('', restored_nbt, compress=False)
            print(f"  Original re-serialized: {len(orig_reserialized)} bytes")
            print(f"  Restored re-serialized: {len(rest_reserialized)} bytes")
            
            # Check canonical serialization
            from dragonbackup.nbt import serialize_nbt_canonical
            orig_canonical = serialize_nbt_canonical('', orig_nbt)
            rest_canonical = serialize_nbt_canonical('', restored_nbt)
            print(f"  Original canonical: {len(orig_canonical)} bytes")
            print(f"  Restored canonical: {len(rest_canonical)} bytes")
            print(f"  Canonical match: {orig_canonical == rest_canonical}")
            
            # Check with Level2 canonicalization (what validation actually uses)
            from dragonbackup.chunk_diff import canonicalize_chunk_level2_for_hash
            orig_l2 = canonicalize_chunk_level2_for_hash(copy.deepcopy(orig_nbt))
            rest_l2 = canonicalize_chunk_level2_for_hash(copy.deepcopy(restored_nbt))
            orig_l2_canon = serialize_nbt_canonical('', orig_l2)
            rest_l2_canon = serialize_nbt_canonical('', rest_l2)
            print(f"  Level2 canonical orig: {len(orig_l2_canon)} bytes")
            print(f"  Level2 canonical rest: {len(rest_l2_canon)} bytes")
            print(f"  Level2 canonical match: {orig_l2_canon == rest_l2_canon}")
            
            if orig_l2_canon != rest_l2_canon:
                # Find where they differ
                for i in range(min(len(orig_l2_canon), len(rest_l2_canon))):
                    if orig_l2_canon[i] != rest_l2_canon[i]:
                        print(f"  First difference at byte {i}")
                        print(f"    orig: {orig_l2_canon[max(0,i-10):i+20]}")
                        print(f"    rest: {rest_l2_canon[max(0,i-10):i+20]}")
                        break
        
        # Check the full diff chain
        print("\n\nFull diff chain:")
        current_ver = version
        while True:
            chunk_data = store.chunks.get(region_key, cx, cz, current_ver)
            is_chain_diff = store.chunks.is_diff(region_key, cx, cz, current_ver)
            print(f"  Version {current_ver}: is_diff={is_chain_diff}, size={len(chunk_data)} bytes")
            
            if is_chain_diff:
                chain_diff = deserialize_diff(chunk_data)
                # Check for TRUNCATE/REMOVE
                for p, o, v in chain_diff.operations:
                    if 'TRUNCATE' in o.name or 'REMOVE' in o.name:
                        print(f"    {o.name}: {p}")
                
                # Get base version
                base_ref = chain_diff.base_hash
                if ':' in base_ref:
                    current_ver = int(base_ref.split(':')[-1])
                else:
                    break
            else:
                break

store.close()
