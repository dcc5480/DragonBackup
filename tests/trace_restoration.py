#!/usr/bin/env python3
"""Trace the restoration process to identify block mismatch issues."""

from dragonbackup.chunk_diff import canonicalize_chunk_level2, _reencode_blocks, compute_nbt_diff, apply_nbt_diff
from dragonbackup.region import RegionFile
from dragonbackup.nbt import parse_nbt
from dragonbackup.normalize import decompress_chunk
import copy

# Load chunks from World 0 and World 1
rf0 = RegionFile('Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-0/DIM-1/region/r.-1.-1.mca')
rf1 = RegionFile('Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-1/DIM-1/region/r.-1.-1.mca')

blob0, _ = rf0.get_chunk_raw(21, 16)
blob1, _ = rf1.get_chunk_raw(21, 16)

raw0 = decompress_chunk(blob0[5:], 2)
raw1 = decompress_chunk(blob1[5:], 2)

_, nbt0 = parse_nbt(raw0, compressed=False)
_, nbt1 = parse_nbt(raw1, compressed=False)

# Step 1: Canonicalize both
canon0 = canonicalize_chunk_level2(copy.deepcopy(nbt0))
canon1 = canonicalize_chunk_level2(copy.deepcopy(nbt1))

# Step 2: Check section data after canonicalization
level0 = canon0.get('Level', canon0)
level1 = canon1.get('Level', canon1)
sections0 = {s.get('Y'): s for s in level0.get('Sections', [])}
sections1 = {s.get('Y'): s for s in level1.get('Sections', [])}

print("=== After Canonicalization ===")
# Check sections with changes (Y=2,3,4,5)
for y in [2, 3, 4, 5]:
    s0 = sections0.get(y, {})
    s1 = sections1.get(y, {})
    pal0 = s0.get('Palette', [])
    pal1 = s1.get('Palette', [])
    h0 = s0.get('block_hashes')
    h1 = s1.get('block_hashes')
    print(f"Y={y}: Palette0={len(pal0)}, Palette1={len(pal1)}, hashes0={h0 is not None}, hashes1={h1 is not None}")

# Step 3: Compute diff
diff = compute_nbt_diff(canon0, canon1, 'strict', '')
print(f"\n=== Diff Operations ({len(diff)} total) ===")
# Show ALL diff operations that involve sections
for path, op, value in diff:
    if 'Section' in path or 'Palette' in path or 'block_hashes' in path:
        if isinstance(value, dict) and 'changes' in value:
            print(f"  {path}: {op.value} changes={len(value['changes'])}")
        elif hasattr(value, '__len__') and not isinstance(value, str):
            print(f"  {path}: {op.value} (len={len(value)})")
        else:
            print(f"  {path}: {op.value}")

# Step 4: Apply diff to canon0
restored = apply_nbt_diff(copy.deepcopy(canon0), diff)

# Step 5: Check restored before reencode
level_r = restored.get('Level', restored)
sections_r = {s.get('Y'): s for s in level_r.get('Sections', [])}
print("\n=== After Apply Diff (before reencode) ===")
for y in [2, 3, 4, 5]:
    sr = sections_r.get(y, {})
    s1 = sections1.get(y, {})
    palr = sr.get('Palette', [])
    pal1 = s1.get('Palette', [])
    hr = sr.get('block_hashes')
    h1 = s1.get('block_hashes')
    if hr and h1:
        match = list(hr.data) == list(h1.data)
    else:
        match = hr == h1
    print(f"Y={y}: PaletteR={len(palr)}, Palette1={len(pal1)}, hashes_match={match}")
    if len(palr) != len(pal1):
        print(f"  Palette mismatch! R={[p.get('Name') for p in palr]}")
        print(f"                    1={[p.get('Name') for p in pal1]}")

# Step 6: Reencode
reencoded = _reencode_blocks(copy.deepcopy(restored))
target = _reencode_blocks(copy.deepcopy(canon1))

# Step 7: Compare block data
level_re = reencoded.get('Level', reencoded)
level_t = target.get('Level', target)
sections_re = {s.get('Y'): s for s in level_re.get('Sections', [])}
sections_t = {s.get('Y'): s for s in level_t.get('Sections', [])}

print("\n=== After Reencode ===")
for y in [2, 3, 4, 5]:
    sre = sections_re.get(y, {})
    st = sections_t.get(y, {})
    palre = sre.get('Palette', [])
    palt = st.get('Palette', [])
    bsre = sre.get('BlockStates')
    bst = st.get('BlockStates')
    if bsre and bst:
        bs_match = list(bsre.data) == list(bst.data)
    else:
        bs_match = bsre == bst
    print(f"Y={y}: PaletteRE={len(palre)}, PaletteT={len(palt)}, BlockStates_match={bs_match}")
