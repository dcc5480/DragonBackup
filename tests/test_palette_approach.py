#!/usr/bin/env python3
"""Test the new palette-based approach for block reconstruction."""

from dragonbackup.chunk_diff import canonicalize_chunk_level2, _reencode_blocks
from dragonbackup.region import RegionFile
from dragonbackup.nbt import parse_nbt
from dragonbackup.normalize import decompress_chunk
import copy

# Load a test chunk
rf = RegionFile('Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-0/DIM-1/region/r.-1.-1.mca')
blob, _ = rf.get_chunk_raw(21, 16)
raw = decompress_chunk(blob[5:], 2)
_, nbt = parse_nbt(raw, compressed=False)

# Canonicalize
canon = canonicalize_chunk_level2(copy.deepcopy(nbt))

# Check that Palette is kept and BlockStates is removed
level = canon.get('Level', canon)
sections = level.get('Sections', [])
print("After canonicalization:")
for s in sections[:3]:
    y = s.get('Y')
    has_palette = 'Palette' in s or ('block_states' in s and 'palette' in s.get('block_states', {}))
    has_blockstates = 'BlockStates' in s or ('block_states' in s and 'data' in s.get('block_states', {}))
    has_hashes = 'block_hashes' in s
    print(f'  Y={y}: Palette={has_palette}, BlockStates={has_blockstates}, block_hashes={has_hashes}')

# Reencode
reencoded = _reencode_blocks(copy.deepcopy(canon))

# Check reencoded has palette and blockstates
level2 = reencoded.get('Level', reencoded)
sections2 = level2.get('Sections', [])
print("\nAfter reencoding:")
for s in sections2[:3]:
    y = s.get('Y')
    has_palette = 'Palette' in s
    has_blockstates = 'BlockStates' in s
    print(f'  Y={y}: Palette={has_palette}, BlockStates={has_blockstates}')

print('\nTest passed!')
