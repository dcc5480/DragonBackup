#!/usr/bin/env python3
"""Debug why Blocks arrays are being replaced in 1.7.10 chunks."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.region import RegionFile
from dragonbackup.nbt import parse_nbt
from dragonbackup.hashing import decompress_chunk_blob
import numpy as np

# Load both region files
r1 = RegionFile('Sample Worlds/Tests/the-1710-pack/world-monthly.21/DIM6/region/r.4.3.mca')
r2 = RegionFile('Sample Worlds/Tests/the-1710-pack/world-monthly.11/DIM6/region/r.4.3.mca')

# Get chunk (26, 28) - showed REPLACE operations in investigation
chunk1 = r1.get_chunk(26, 28)
chunk2 = r2.get_chunk(26, 28)

if chunk1 and chunk2:
    # Parse NBT directly from compressed data
    _, nbt1 = parse_nbt(chunk1.compressed_data, compressed=True)
    _, nbt2 = parse_nbt(chunk2.compressed_data, compressed=True)
    
    level1 = nbt1.get('Level', nbt1)
    level2 = nbt2.get('Level', nbt2)
    
    sections1 = level1.get('Sections', [])
    sections2 = level2.get('Sections', [])
    
    print(f'V1 sections: {len(sections1)}')
    print(f'V2 sections: {len(sections2)}')
    print()
    
    # Check if sections match by Y
    for s1 in sections1:
        y = s1.get('Y')
        s2 = next((s for s in sections2 if s.get('Y') == y), None)
        if s2:
            blocks1 = s1.get('Blocks')
            blocks2 = s2.get('Blocks')
            if blocks1 and blocks2:
                if hasattr(blocks1, 'data'):
                    blocks1_data = blocks1.data
                else:
                    blocks1_data = blocks1
                if hasattr(blocks2, 'data'):
                    blocks2_data = blocks2.data
                else:
                    blocks2_data = blocks2
                    
                same = blocks1_data == blocks2_data
                print(f'Section Y={y}: Blocks same={same}, len={len(blocks1_data)}')
                
                if not same:
                    # Count differences
                    arr1 = np.frombuffer(blocks1_data, dtype=np.uint8)
                    arr2 = np.frombuffer(blocks2_data, dtype=np.uint8)
                    diff_count = np.count_nonzero(arr1 != arr2)
                    density = diff_count / len(arr1)
                    print(f'  Differences: {diff_count}/{len(arr1)} ({100*density:.1f}%)')
                    
                    # Check efficiency calculation
                    patch_size_estimate = diff_count * 12  # Old JSON estimate
                    msgpack_patch_estimate = diff_count * 3  # Better msgpack estimate
                    replace_size_estimate = len(arr1) // 2
                    
                    print(f'  Old JSON patch estimate: {patch_size_estimate} bytes')
                    print(f'  msgpack patch estimate: {msgpack_patch_estimate} bytes')
                    print(f'  Replace estimate: {replace_size_estimate} bytes')
                    print(f'  Old logic would use: {"PATCH" if patch_size_estimate < replace_size_estimate else "REPLACE"}')
                    print(f'  New logic should use: {"PATCH" if msgpack_patch_estimate < replace_size_estimate else "REPLACE"}')
else:
    print("Chunk not found!")
