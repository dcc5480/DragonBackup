#!/usr/bin/env python3
"""Debug validation hash mismatch issue."""

from dragonbackup.region import RegionFile
from dragonbackup.normalize import decompress_chunk
from dragonbackup.nbt import parse_nbt, serialize_nbt_canonical
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2, _reencode_blocks, 
    compute_nbt_diff, apply_nbt_diff, canonicalize_chunk_level2_for_hash
)
from dragonbackup.hashing import hash_bytes
import copy

# Load chunks
rf0 = RegionFile('Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-0/DIM-1/region/r.-1.-1.mca')
rf1 = RegionFile('Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-1/DIM-1/region/r.-1.-1.mca')

blob0, _ = rf0.get_chunk_raw(3, 5)
blob1, _ = rf1.get_chunk_raw(3, 5)

raw0 = decompress_chunk(blob0[5:], 2)
raw1 = decompress_chunk(blob1[5:], 2)
_, nbt0 = parse_nbt(raw0, compressed=False)
_, nbt1 = parse_nbt(raw1, compressed=False)

def hash_nbt(nbt):
    canon = canonicalize_chunk_level2_for_hash(copy.deepcopy(nbt))
    return hash_bytes(serialize_nbt_canonical('', canon))

# Hash computed directly from original nbt1 (what backup would store)
stored_hash_1 = hash_nbt(nbt1)
print(f'Stored hash for snapshot 1: {stored_hash_1[:32]}')

# Simulate validation: apply diff to base, compare hash
canon0 = canonicalize_chunk_level2(copy.deepcopy(nbt0))
canon1 = canonicalize_chunk_level2(copy.deepcopy(nbt1))
diff = compute_nbt_diff(canon0, canon1, 'strict', '')

restored_canon = apply_nbt_diff(copy.deepcopy(canon0), diff)
restored = _reencode_blocks(copy.deepcopy(restored_canon))

restored_hash = hash_nbt(restored)
print(f'Restored hash: {restored_hash[:32]}')
print(f'Match: {stored_hash_1 == restored_hash}')

# Also check if target goes through same path
target_canon = _reencode_blocks(copy.deepcopy(canon1))
target_hash = hash_nbt(target_canon)
print(f'Target (reencoded) hash: {target_hash[:32]}')
print(f'Target matches stored: {target_hash == stored_hash_1}')

# Check if the issue is with reencode
print(f'\nRestored matches target: {restored_hash == target_hash}')

# Check direct nbt1 hash without any canonicalization/reencode
direct_hash = hash_nbt(nbt1)
print(f'Direct nbt1 hash: {direct_hash[:32]}')

# What does canonicalize_chunk_level2 + reencode do to nbt1?
canon1_only = canonicalize_chunk_level2(copy.deepcopy(nbt1))
canon1_reencoded = _reencode_blocks(copy.deepcopy(canon1_only))
canon1_re_hash = hash_nbt(canon1_reencoded)
print(f'\nnbt1 -> canonicalize -> reencode -> hash: {canon1_re_hash[:32]}')
print(f'This matches target hash: {canon1_re_hash == target_hash}')

# Compare sections between nbt1 and canon1_reencoded
level1 = nbt1.get('Level', nbt1)
level1_re = canon1_reencoded.get('Level', canon1_reencoded)
sections1 = level1.get('Sections', [])
sections1_re = level1_re.get('Sections', [])

print(f'\nOriginal sections: {len(sections1)}')
print(f'Reencoded sections: {len(sections1_re)}')

# Check if any keys differ
for s1, s1_re in zip(sections1, sections1_re):
    y = s1.get('Y')
    keys1 = set(s1.keys())
    keys1_re = set(s1_re.keys())
    if keys1 != keys1_re:
        print(f'Section Y={y}: keys differ')
        print(f'  Original: {sorted(keys1)}')
        print(f'  Reencoded: {sorted(keys1_re)}')

# Check the actual issue: is Palette being sorted before BlockStates decoding?
from dragonbackup.chunk_diff import _canonicalize_nbt_for_hash

# Apply ONLY _canonicalize_nbt_for_hash to see what it does to Palette
nbt1_sorted = _canonicalize_nbt_for_hash(copy.deepcopy(nbt1))
level1_sorted = nbt1_sorted.get('Level', nbt1_sorted)
sections1_sorted = level1_sorted.get('Sections', [])

# Compare Palette order
for s_orig, s_sorted in zip(sections1, sections1_sorted):
    y = s_orig.get('Y')
    pal_orig = s_orig.get('Palette', [])
    pal_sorted = s_sorted.get('Palette', [])
    if pal_orig and pal_sorted and pal_orig != pal_sorted:
        print(f'Section Y={y}: Palette ORDER changed by _canonicalize_nbt_for_hash!')
        print(f'  Original first: {pal_orig[0]}')
        print(f'  Sorted first: {pal_sorted[0]}')
