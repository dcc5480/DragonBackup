#!/usr/bin/env python3
"""Test hash mismatches in third snapshot (Test-1_14_1-1 -> Test-1_14_1-2)."""

import sys
from dragonbackup.region import RegionFile
from dragonbackup.normalize import decompress_chunk
from dragonbackup.nbt import parse_nbt, serialize_nbt_canonical
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2, _reencode_blocks, 
    compute_nbt_diff, apply_nbt_diff, canonicalize_chunk_level2_for_hash
)
from dragonbackup.hashing import hash_bytes
import copy

# Chunk coordinates from command line or defaults
CHUNK_X = int(sys.argv[1]) if len(sys.argv) > 1 else 0
CHUNK_Z = int(sys.argv[2]) if len(sys.argv) > 2 else 11

# Third snapshot: Test-1_14_1-1 (base) -> Test-1_14_1-2 (target)
rf1 = RegionFile('Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-1/region/r.-1.-1.mca')
rf2 = RegionFile('Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-2/region/r.-1.-1.mca')

print(f"Testing region/r.-1.-1.mca chunk ({CHUNK_X},{CHUNK_Z})")
print(f"Base: Test-1_14_1-1, Target: Test-1_14_1-2")

blob1, _ = rf1.get_chunk_raw(CHUNK_X, CHUNK_Z)
blob2, _ = rf2.get_chunk_raw(CHUNK_X, CHUNK_Z)

if not blob1:
    print(f"Chunk ({CHUNK_X},{CHUNK_Z}) not found in base (Test-1_14_1-1)")
    sys.exit(1)
if not blob2:
    print(f"Chunk ({CHUNK_X},{CHUNK_Z}) not found in target (Test-1_14_1-2)")
    sys.exit(1)

raw1 = decompress_chunk(blob1[5:], 2)
raw2 = decompress_chunk(blob2[5:], 2)
_, nbt1 = parse_nbt(raw1, compressed=False)
_, nbt2 = parse_nbt(raw2, compressed=False)

def hash_nbt(nbt):
    canon = canonicalize_chunk_level2_for_hash(copy.deepcopy(nbt))
    return hash_bytes(serialize_nbt_canonical('', canon))

# Direct hashes
hash1 = hash_nbt(nbt1)
hash2 = hash_nbt(nbt2)
print(f"\n=== Direct Hashes ===")
print(f"Base hash:   {hash1[:32]}")
print(f"Target hash: {hash2[:32]}")

# Canonicalize and compute diff
canon1 = canonicalize_chunk_level2(copy.deepcopy(nbt1))
canon2 = canonicalize_chunk_level2(copy.deepcopy(nbt2))
diff = compute_nbt_diff(canon1, canon2, 'strict', '')

print(f"\n=== Diff has {len(diff)} operations ===")
for path, op, val in diff[:20]:
    if val is not None and not isinstance(val, (dict, list)):
        print(f"  {path}: {op.value} = {val}")
    elif isinstance(val, list) and len(val) < 5:
        print(f"  {path}: {op.value} = {val}")
    else:
        print(f"  {path}: {op.value}")
if len(diff) > 20:
    print(f"  ... and {len(diff) - 20} more")

# Apply diff and reencode
restored_canon = apply_nbt_diff(copy.deepcopy(canon1), diff)
restored = _reencode_blocks(copy.deepcopy(restored_canon))
target = _reencode_blocks(copy.deepcopy(canon2))

# Hash after restoration
restored_hash = hash_nbt(restored)
target_hash = hash_nbt(target)

print(f"\n=== After Restoration ===")
print(f"Restored hash: {restored_hash[:32]}")
print(f"Target hash:   {target_hash[:32]}")
print(f"Match: {restored_hash == target_hash}")

if restored_hash != target_hash:
    print("\n=== Investigating Mismatch ===")
    
    # Deep compare
    restored_for_hash = canonicalize_chunk_level2_for_hash(copy.deepcopy(restored))
    target_for_hash = canonicalize_chunk_level2_for_hash(copy.deepcopy(target))
    
    def find_diff(a, b, path='', depth=0):
        if depth > 10:
            if a != b:
                print(f"  {path}: differs (depth limit)")
            return
        if type(a) != type(b):
            print(f"  {path}: type mismatch {type(a).__name__} vs {type(b).__name__}")
            return
        if isinstance(a, dict):
            for k in sorted(set(a.keys()) | set(b.keys())):
                if k not in a:
                    print(f"  {path}.{k}: missing in restored")
                elif k not in b:
                    print(f"  {path}.{k}: missing in target")
                elif a[k] != b[k]:
                    find_diff(a[k], b[k], f"{path}.{k}", depth+1)
        elif isinstance(a, list):
            if len(a) != len(b):
                print(f"  {path}: list length {len(a)} vs {len(b)}")
            else:
                for i, (x, y) in enumerate(zip(a, b)):
                    if x != y:
                        find_diff(x, y, f"{path}[{i}]", depth+1)
        elif hasattr(a, 'data') and hasattr(b, 'data'):
            if list(a.data) != list(b.data):
                print(f"  {path}: array data differs (len {len(a.data)} vs {len(b.data)})")
        elif a != b:
            print(f"  {path}: {repr(a)[:50]} vs {repr(b)[:50]}")
    
    find_diff(restored_for_hash, target_for_hash)
    
    # Also check Entities specifically
    level_r = restored_for_hash.get('Level', restored_for_hash)
    level_t = target_for_hash.get('Level', target_for_hash)
    ent_r = level_r.get('Entities', [])
    ent_t = level_t.get('Entities', [])
    print(f"\n  Entities count: restored={len(ent_r)}, target={len(ent_t)}")
    
    # Check serialized bytes
    restored_bytes = serialize_nbt_canonical('', restored_for_hash)
    target_bytes = serialize_nbt_canonical('', target_for_hash)
    print(f"  Serialized size: restored={len(restored_bytes)}, target={len(target_bytes)}")
    
    # Compare entities directly - check for 0.0 vs -0.0 specifically
    import struct
    print("\n  === Entity comparison (checking 0.0 vs -0.0) ===")
    for i, (er, et) in enumerate(zip(ent_r, ent_t)):
        uuid_r = (er.get('UUIDMost'), er.get('UUIDLeast'))
        uuid_t = (et.get('UUIDMost'), et.get('UUIDLeast'))
        motion_r = list(er.get('Motion', []))
        motion_t = list(et.get('Motion', []))
        
        # Check byte representation of Motion values
        for j, (mr, mt) in enumerate(zip(motion_r, motion_t)):
            bytes_r = struct.pack('>d', mr)
            bytes_t = struct.pack('>d', mt)
            if bytes_r != bytes_t:
                print(f"  Entity {i} Motion[{j}]: {mr} vs {mt}")
                print(f"    Bytes: {bytes_r.hex()} vs {bytes_t.hex()}")
        
        # Also check Pos and Rotation
        for field in ['Pos', 'Rotation']:
            val_r = list(er.get(field, []))
            val_t = list(et.get(field, []))
            for j, (vr, vt) in enumerate(zip(val_r, val_t)):
                bytes_r = struct.pack('>d' if field == 'Pos' else '>f', vr)
                bytes_t = struct.pack('>d' if field == 'Pos' else '>f', vt)
                if bytes_r != bytes_t:
                    print(f"  Entity {i} {field}[{j}]: {vr} vs {vt}")
                    print(f"    Bytes: {bytes_r.hex()} vs {bytes_t.hex()}")
    
    if restored_bytes != target_bytes:
        # Find first difference
        for i, (a, b) in enumerate(zip(restored_bytes, target_bytes)):
            if a != b:
                # Show context
                start = max(0, i - 30)
                end = min(len(restored_bytes), i + 30)
                print(f"  First diff at byte {i}")
                print(f"  Restored context: {restored_bytes[start:end]}")
                print(f"  Target context:   {target_bytes[start:end]}")
                break
        else:
            if len(restored_bytes) != len(target_bytes):
                print(f"  Bytes same up to min length, but sizes differ")
