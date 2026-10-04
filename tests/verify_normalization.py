#!/usr/bin/env python
"""Verify that normalization is being applied during hash computation."""

import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import load_snapshot
from dragonbackup.hashing import decompress_chunk_blob, hash_chunk_canonical
from dragonbackup.nbt import parse_nbt
from dragonbackup.normalize import normalize_chunk_nbt, NormalizeProfile

store = BackupStore(Path("src/test_backups_agg"))
snapshots = sorted(store.list_snapshots())
manifest = load_snapshot(store, snapshots[0])

# Get one chunk
region = manifest['regions']['DIM-1/region/r.-1.-1.mca']
coord = '14,18'
chunk_hash = region[coord]

print(f"Chunk hash from manifest: {chunk_hash[:16]}...")
print()

# Load the chunk
blob = store.chunks.get(chunk_hash)
print(f"Blob size: {len(blob)} bytes")

# Decompress and parse
decompressed = decompress_chunk_blob(blob)
_, nbt = parse_nbt(decompressed, compressed=False)

# Show what fields exist at top level and under Level
print("\nTop-level fields:")
for k in sorted(nbt.keys()):
    print(f"  {k}")

if 'Level' in nbt:
    print("\nLevel fields:")
    for k in sorted(nbt['Level'].keys()):
        v = nbt['Level'][k]
        if isinstance(v, (int, float)):
            print(f"  {k}: {v}")
        elif isinstance(v, list):
            print(f"  {k}: list[{len(v)}]")
        else:
            print(f"  {k}: {type(v).__name__}")

# Apply normalization manually
print("\n--- After STANDARD normalization ---")
normalized = normalize_chunk_nbt(nbt, NormalizeProfile.STANDARD)
if 'Level' in normalized:
    level = normalized['Level']
    print(f"InhabitedTime present: {'InhabitedTime' in level}")
    print(f"LastUpdate present: {'LastUpdate' in level}")

print("\n--- After AGGRESSIVE normalization ---")
normalized = normalize_chunk_nbt(nbt, NormalizeProfile.AGGRESSIVE)
if 'Level' in normalized:
    level = normalized['Level']
    print(f"InhabitedTime present: {'InhabitedTime' in level}")
    print(f"LastUpdate present: {'LastUpdate' in level}")
    print(f"Heightmaps present: {'Heightmaps' in level}")
    
# Verify hash computation uses normalization
h_strict = hash_chunk_canonical(blob, 'strict')
h_standard = hash_chunk_canonical(blob, 'standard')
h_aggressive = hash_chunk_canonical(blob, 'aggressive')

print(f"\nHash (strict):     {h_strict[:24]}...")
print(f"Hash (standard):   {h_standard[:24]}...")
print(f"Hash (aggressive): {h_aggressive[:24]}...")
print(f"\nStrict != Standard: {h_strict != h_standard}")
print(f"Standard != Aggressive: {h_standard != h_aggressive}")
