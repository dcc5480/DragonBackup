#!/usr/bin/env python3
"""Debug script to investigate shape and block mismatch errors."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.chunk_diff import deserialize_diff, apply_nbt_diff, canonicalize_chunk_level2, _reencode_blocks
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.nbt import parse_nbt, serialize_nbt

store = BackupStoreV2('tmp/test_1141_strict')

# Check a chunk that has 'shape' error
region_key = 'region/r.-1.-1.mca'
cx, cz = 0, 10

print(f"Checking {region_key}:{cx},{cz}")

# Get versions
for v in range(3):
    data = store.chunks.get(region_key, cx, cz, v)
    if data:
        is_diff = store.chunks.is_diff(region_key, cx, cz, v)
        print(f'Version {v}: {len(data)} bytes, is_diff={is_diff}')

# Try to restore
try:
    base = store.chunks.get(region_key, cx, cz, 0)
    raw = decompress_chunk_blob(base)
    _, nbt = parse_nbt(raw, compressed=False)
    print(f'Base NBT keys: {list(nbt.keys())}')
    
    # Canonicalize
    canon = canonicalize_chunk_level2(nbt)
    sections = canon.get('Level', canon).get('Sections', [])
    if sections:
        s = sections[0]
        print(f'Section keys after canon: {list(s.keys())}')
        if 'decoded_blocks' in s:
            db = s['decoded_blocks']
            print(f'decoded_blocks type: {type(db)}, len: {len(db)}')
            print(f'First decoded_block: {db[0]}')
    
    # Try applying diff 1
    diff1_data = store.chunks.get(region_key, cx, cz, 1)
    if diff1_data and store.chunks.is_diff(region_key, cx, cz, 1):
        diff1 = deserialize_diff(diff1_data)
        print(f'\nDiff 1 operations ({len(diff1.operations)}):')
        for op in diff1.operations[:5]:
            print(f'  {op[1].name}: {op[0]} = {str(op[2])[:50]}...' if len(str(op[2])) > 50 else f'  {op[1].name}: {op[0]} = {op[2]}')
        
        # Apply diff
        try:
            result = apply_nbt_diff(canon, diff1.operations)
            print(f'After diff 1: success')
        except Exception as e:
            print(f'Error applying diff 1: {e}')
            import traceback
            traceback.print_exc()
    
    # Try applying diff 2
    diff2_data = store.chunks.get(region_key, cx, cz, 2)
    if diff2_data and store.chunks.is_diff(region_key, cx, cz, 2):
        diff2 = deserialize_diff(diff2_data)
        print(f'\nDiff 2 operations ({len(diff2.operations)}):')
        for op in diff2.operations[:5]:
            print(f'  {op[1].name}: {op[0]} = {str(op[2])[:50]}...' if len(str(op[2])) > 50 else f'  {op[1].name}: {op[0]} = {op[2]}')

except Exception as e:
    import traceback
    traceback.print_exc()
