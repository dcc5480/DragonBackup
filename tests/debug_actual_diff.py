#!/usr/bin/env python3
"""Debug actual diff computation to see why REPLACE is chosen."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.region import RegionFile
from dragonbackup.nbt import parse_nbt
from dragonbackup.chunk_diff import compute_chunk_diff, serialize_diff
import msgpack
import zlib

# Load both region files
r1 = RegionFile('Sample Worlds/Tests/the-1710-pack/world-monthly.21/DIM6/region/r.4.3.mca')
r2 = RegionFile('Sample Worlds/Tests/the-1710-pack/world-monthly.11/DIM6/region/r.4.3.mca')

# Get chunk (26, 28) - showed REPLACE operations
chunk1 = r1.get_chunk(26, 28)
chunk2 = r2.get_chunk(26, 28)

print(f"Chunk1: {chunk1 is not None}")
print(f"Chunk2: {chunk2 is not None}")

if chunk1 and chunk2:
    # Get raw blobs in the correct format
    blob1 = chunk1.get_raw_blob()
    blob2 = chunk2.get_raw_blob()
    
    print(f"Blob1 length: {len(blob1)}")
    print(f"Blob2 length: {len(blob2)}")
    
    # Compute the diff
    from dragonbackup.hashing import hash_bytes
    old_hash = hash_bytes(blob1)
    
    print(f"\nAttempting to compute diff...")
    try:
        diff = compute_chunk_diff(
            blob1,
            blob2,
            old_hash,
            diff_normalize='strict',
            use_level2=False  # 1.7.10 doesn't use level2
        )
    except Exception as e:
        print(f"ERROR computing diff: {e}")
        import traceback
        traceback.print_exc()
        diff = None
    
    if diff is None:
        print("ERROR: diff is None!")
    else:
        print(f"Total operations: {len(diff.operations)}")
        print()
        
        # Show all operation paths to understand structure
        print("All operations:")
        for i, (path, op, value) in enumerate(diff.operations[:20]):  # First 20
            print(f"  {i}: {op.value:15s} {path[:60]}")
        if len(diff.operations) > 20:
            print(f"  ... and {len(diff.operations) - 20} more")
        print()
        
        # Look for Blocks-related operations
        for path, op, value in diff.operations:
            if 'Blocks' in path and 'BlockLight' not in path and 'block_' not in path:
                print(f"Operation: {op.value}")
                print(f"Path: {path}")
                
                if op.value == 'array_patch':
                    patches = value.get('patches', [])
                    print(f"  Patch count: {len(patches)}")
                    
                    # Serialize just this value to see actual size
                    test_data = {'v': value}
                    serialized = msgpack.packb(test_data, use_bin_type=True)
                    compressed = zlib.compress(serialized)
                    
                    print(f"  Serialized size (uncompressed): {len(serialized)} bytes")
                    print(f"  Serialized size (compressed): {len(compressed)} bytes")
                    
                elif op.value == 'replace':
                    # Serialize the replacement value
                    from dragonbackup.chunk_diff import _serialize_value
                    serialized_val = _serialize_value(value)
                    test_data = {'v': serialized_val}
                    serialized = msgpack.packb(test_data, use_bin_type=True)
                    compressed = zlib.compress(serialized)
                    
                    print(f"  Serialized size (uncompressed): {len(serialized)} bytes")
                    print(f"  Serialized size (compressed): {len(compressed)} bytes")
                    
                    if hasattr(value, 'data'):
                        print(f"  Array length: {len(value.data)} bytes")
                
                print()
else:
    print("Chunk not found!")
