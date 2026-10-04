#!/usr/bin/env python3
"""Trace hash mismatches for chunk (21,16) in DIM-1/r.-1.-1.mca snapshot 1."""

from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2, _reencode_blocks, compute_nbt_diff, apply_nbt_diff,
    canonicalize_chunk_level2_for_hash
)
from dragonbackup.region import RegionFile
from dragonbackup.nbt import parse_nbt, serialize_nbt, serialize_nbt_canonical
from dragonbackup.normalize import decompress_chunk, normalize_chunk_nbt
from dragonbackup.hashing import hash_chunk_canonical, hash_bytes
import copy

def hash_nbt(nbt):
    """Hash NBT dict using canonical serialization."""
    canonical = serialize_nbt_canonical('', nbt)
    return hash_bytes(canonical)

# Test chunk coordinates - can be changed to test different chunks
# DIM-1/region/r.-1.-1.mca:31,31 or region/r.-1.-1.mca:21,24
import sys
DIMENSION = sys.argv[1] if len(sys.argv) > 1 else 'DIM-1'
CHUNK_X = int(sys.argv[2]) if len(sys.argv) > 2 else 31
CHUNK_Z = int(sys.argv[3]) if len(sys.argv) > 3 else 31

# Load chunks from World 0 and World 1
dim_path = f'{DIMENSION}/region' if DIMENSION else 'region'
rf0 = RegionFile(f'Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-0/{dim_path}/r.-1.-1.mca')
rf1 = RegionFile(f'Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-1/{dim_path}/r.-1.-1.mca')

print(f"Testing {dim_path}/r.-1.-1.mca chunk ({CHUNK_X},{CHUNK_Z})")
blob0, _ = rf0.get_chunk_raw(CHUNK_X, CHUNK_Z)
blob1, _ = rf1.get_chunk_raw(CHUNK_X, CHUNK_Z)

raw0 = decompress_chunk(blob0[5:], 2)
raw1 = decompress_chunk(blob1[5:], 2)

_, nbt0 = parse_nbt(raw0, compressed=False)
_, nbt1 = parse_nbt(raw1, compressed=False)

print("=== Original Chunk Hashes (using blob) ===")
hash0 = hash_chunk_canonical(blob0, use_level2=True, normalize_profile='strict')
hash1 = hash_chunk_canonical(blob1, use_level2=True, normalize_profile='strict')
print(f"World 0 hash: {hash0[:16]}...")
print(f"World 1 hash: {hash1[:16]}...")

# Canonicalize both
canon0 = canonicalize_chunk_level2(copy.deepcopy(nbt0))
canon1 = canonicalize_chunk_level2(copy.deepcopy(nbt1))

# Compute diff
diff = compute_nbt_diff(canon0, canon1, 'strict', '')
print(f"\n=== Diff has {len(diff)} operations ===")

# Check LiquidTicks specifically in original NBTs
level0 = nbt0.get('Level', nbt0)
level1 = nbt1.get('Level', nbt1)
lt0 = level0.get('LiquidTicks', [])
lt1 = level1.get('LiquidTicks', [])
print(f"\nLiquidTicks in World 0: {len(lt0)} items")
print(f"LiquidTicks in World 1: {len(lt1)} items")

# Check if LiquidTicks is in the diff
lt_ops = [(p, o, v) for p, o, v in diff if 'LiquidTicks' in p]
print(f"LiquidTicks diff operations: {len(lt_ops)}")
for p, o, v in lt_ops:
    print(f"  {p}: {o.value}")

# Apply diff to canon0
restored_canon = apply_nbt_diff(copy.deepcopy(canon0), diff)

# Check LiquidTicks after diff application
level_rc = restored_canon.get('Level', restored_canon)
lt_restored = level_rc.get('LiquidTicks', [])
print(f"\nLiquidTicks after diff: {len(lt_restored)} items")

# Compare with target
level_c1 = canon1.get('Level', canon1)
lt_target = level_c1.get('LiquidTicks', [])
print(f"LiquidTicks in target: {len(lt_target)} items")

# Show content
print("\nRestored LiquidTicks:")
for item in lt_restored:
    x, y, z = item.get('x'), item.get('y'), item.get('z')
    print(f"  xyz=({x},{y},{z})")

print("\nTarget LiquidTicks:")
for item in lt_target:
    x, y, z = item.get('x'), item.get('y'), item.get('z')
    print(f"  xyz=({x},{y},{z})")

# Reencode
restored = _reencode_blocks(copy.deepcopy(restored_canon))
target = _reencode_blocks(copy.deepcopy(canon1))

# Hash restored vs target (using hash_nbt since we have NBT dicts)
print("\n=== After Restoration ===")
# Apply same canonicalization as hash_chunk_canonical does
restored_for_hash = canonicalize_chunk_level2_for_hash(copy.deepcopy(restored))
target_for_hash = canonicalize_chunk_level2_for_hash(copy.deepcopy(target))
restored_hash = hash_nbt(restored_for_hash)
target_hash = hash_nbt(target_for_hash)
print(f"Restored hash: {restored_hash[:16]}...")
print(f"Target hash:   {target_hash[:16]}...")
print(f"Match: {restored_hash == target_hash}")

if restored_hash != target_hash:
    print("\n=== Investigating Mismatch ===")
    
    # Show all diff operations with values for small items
    print("All diff operations:")
    for p, o, v in diff:
        if v is not None and not isinstance(v, (dict, list)) or (isinstance(v, list) and len(v) < 10):
            print(f"  {p}: {o.value} = {v}")
        else:
            print(f"  {p}: {o.value}")
    
    # Deep compare restored_for_hash vs target_for_hash to find exact difference
    def find_diff(a, b, path=''):
        if type(a) != type(b):
            print(f"  {path}: type mismatch {type(a).__name__} vs {type(b).__name__}")
            return
        if isinstance(a, dict):
            for k in set(a.keys()) | set(b.keys()):
                if k not in a:
                    print(f"  {path}.{k}: missing in restored")
                elif k not in b:
                    print(f"  {path}.{k}: missing in target")
                else:
                    find_diff(a[k], b[k], f"{path}.{k}")
        elif isinstance(a, list):
            if len(a) != len(b):
                print(f"  {path}: list length {len(a)} vs {len(b)}")
            else:
                for i, (x, y) in enumerate(zip(a, b)):
                    if x != y:
                        find_diff(x, y, f"{path}[{i}]")
        elif hasattr(a, 'data') and hasattr(b, 'data'):
            # NBT arrays
            if list(a.data) != list(b.data):
                print(f"  {path}: array data differs")
        elif a != b:
            print(f"  {path}: {a} vs {b}")
    
    print("\n=== Deep comparison ===")
    find_diff(restored_for_hash, target_for_hash)
    
    # Check actual serialized bytes
    restored_bytes = serialize_nbt_canonical('', restored_for_hash)
    target_bytes = serialize_nbt_canonical('', target_for_hash)
    if restored_bytes != target_bytes:
        print(f"\nSerialized bytes differ: restored={len(restored_bytes)}, target={len(target_bytes)}")
        # Find first difference
        for i, (a, b) in enumerate(zip(restored_bytes, target_bytes)):
            if a != b:
                print(f"  First diff at byte {i}: {a} vs {b}")
                print(f"  Context: ...{restored_bytes[max(0,i-10):i+10]}...")
                break
    
    # Compare at Level key level (use the for_hash versions which is what's actually hashed)
    level_r = restored_for_hash.get('Level', restored_for_hash)
    level_t = target_for_hash.get('Level', target_for_hash)
    
    # Compare keys
    keys_r = set(level_r.keys())
    keys_t = set(level_t.keys())
    if keys_r != keys_t:
        print(f"Key difference: only in restored={keys_r - keys_t}, only in target={keys_t - keys_r}")
    
    # Compare each key
    for key in sorted(keys_r | keys_t):
        if key == 'Sections':
            continue  # Handle separately
        val_r = level_r.get(key)
        val_t = level_t.get(key)
        if val_r != val_t:
            print(f"  {key}: DIFFERS")
            if isinstance(val_r, (list, dict)) and len(str(val_r)) > 100:
                print(f"    restored type={type(val_r).__name__}, target type={type(val_t).__name__}")
            else:
                print(f"    restored={val_r}")
                print(f"    target={val_t}")
    
    # Compare sections
    sections_r = {s.get('Y'): s for s in level_r.get('Sections', [])}
    sections_t = {s.get('Y'): s for s in level_t.get('Sections', [])}
    
    all_ys = set(sections_r.keys()) | set(sections_t.keys())
    for y in sorted(all_ys):
        sr = sections_r.get(y)
        st = sections_t.get(y)
        if sr is None:
            print(f"  Section Y={y}: missing in restored")
        elif st is None:
            print(f"  Section Y={y}: missing in target")
        else:
            # Compare section keys
            for skey in sorted(set(sr.keys()) | set(st.keys())):
                vr = sr.get(skey)
                vt = st.get(skey)
                if vr != vt:
                    if hasattr(vr, 'data') and hasattr(vt, 'data'):
                        if list(vr.data) != list(vt.data):
                            print(f"  Section Y={y}.{skey}: array differs")
                    elif isinstance(vr, list) and isinstance(vt, list):
                        if len(vr) != len(vt):
                            print(f"  Section Y={y}.{skey}: list len {len(vr)} vs {len(vt)}")
                        else:
                            for i, (a, b) in enumerate(zip(vr, vt)):
                                if a != b:
                                    print(f"  Section Y={y}.{skey}[{i}]: {a} vs {b}")
                                    break
                    else:
                        print(f"  Section Y={y}.{skey}: {type(vr).__name__} differs")
