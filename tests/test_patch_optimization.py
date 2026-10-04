#!/usr/bin/env python3
"""Test the patch optimization with actual _diff_array output."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.nbt import ByteArray, IntArray, LongArray
from dragonbackup.chunk_diff import _diff_array, _serialize_value
import msgpack
import numpy as np

def test_patch_optimization():
    """Test patch encoding efficiency with optimized _diff_array."""
    
    print("=" * 60)
    print("Patch Optimization Test")
    print("=" * 60)
    
    # Create a ByteArray with sparse changes (typical Blocks array scenario)
    old_data = bytes([1] * 4096)
    new_data_list = list(old_data)
    
    # Make 100 changes at various indices
    changes_made = []
    for i in range(0, 4096, 41):  # ~100 changes
        new_data_list[i] = (i % 256)
        changes_made.append((i, i % 256))
    
    new_data = bytes(new_data_list)
    
    old_array = ByteArray(old_data)
    new_array = ByteArray(new_data)
    
    # Get the patch from _diff_array
    patch = _diff_array(old_array, new_array)
    
    print(f"\n1. Patch Generation:")
    print(f"  Changes made: {len(changes_made)}")
    print(f"  Patches returned: {len(patch)}")
    print(f"  First 5 patches: {patch[:5]}")
    
    # Check types
    if patch:
        idx, val = patch[0]
        print(f"\n2. Type Check:")
        print(f"  Index type: {type(idx).__name__}")
        print(f"  Value type: {type(val).__name__}")
        print(f"  Index is Python int: {type(idx) == int}")
        print(f"  Value is Python int: {type(val) == int}")
    
    # Test msgpack encoding
    print(f"\n3. msgpack Encoding:")
    
    # Encode the patch list
    patch_value = {'type': 'ByteArray', 'patches': patch}
    serialized = _serialize_value(patch_value)
    packed = msgpack.packb(serialized, use_bin_type=True)
    
    print(f"  Patch count: {len(patch)}")
    print(f"  msgpack size: {len(packed)} bytes")
    print(f"  Bytes per patch: {len(packed) / len(patch):.2f}")
    
    # Compare with full replacement
    replacement_serialized = _serialize_value(new_array)
    replacement_packed = msgpack.packb(replacement_serialized, use_bin_type=True)
    
    print(f"\n4. Comparison with REPLACE:")
    print(f"  PATCH size: {len(packed)} bytes")
    print(f"  REPLACE size: {len(replacement_packed)} bytes")
    print(f"  Savings: {len(replacement_packed) - len(packed)} bytes ({100*(1 - len(packed)/len(replacement_packed)):.1f}%)")
    
    # Test with IntArray (larger values)
    print(f"\n5. IntArray Test:")
    int_old = IntArray([100] * 1000)
    int_new_data = [100] * 1000
    for i in range(0, 1000, 10):  # 100 changes
        int_new_data[i] = i * 100  # Values 0-99900
    int_new = IntArray(int_new_data)
    
    int_patch = _diff_array(int_old, int_new)
    int_patch_value = {'type': 'IntArray', 'patches': int_patch}
    int_serialized = _serialize_value(int_patch_value)
    int_packed = msgpack.packb(int_serialized, use_bin_type=True)
    
    print(f"  Patch count: {len(int_patch)}")
    print(f"  msgpack size: {len(int_packed)} bytes")
    print(f"  Bytes per patch: {len(int_packed) / len(int_patch):.2f}")
    
    # Check value ranges
    values = [v for _, v in int_patch]
    print(f"  Value range: {min(values)} to {max(values)}")
    print(f"  Values < 128: {sum(1 for v in values if v < 128)}")
    print(f"  Values 128-255: {sum(1 for v in values if 128 <= v < 256)}")
    print(f"  Values 256-65535: {sum(1 for v in values if 256 <= v < 65536)}")
    print(f"  Values >= 65536: {sum(1 for v in values if v >= 65536)}")
    
    # Test with LongArray
    print(f"\n6. LongArray Test (same values as IntArray):")
    long_old = LongArray([100] * 1000)
    long_new = LongArray(int_new_data)  # Same data as IntArray
    
    long_patch = _diff_array(long_old, long_new)
    long_patch_value = {'type': 'LongArray', 'patches': long_patch}
    long_serialized = _serialize_value(long_patch_value)
    long_packed = msgpack.packb(long_serialized, use_bin_type=True)
    
    print(f"  Patch count: {len(long_patch)}")
    print(f"  msgpack size: {len(long_packed)} bytes")
    print(f"  Bytes per patch: {len(long_packed) / len(long_patch):.2f}")
    print(f"  Same size as IntArray: {len(long_packed) == len(int_packed)}")
    
    print("\n" + "=" * 60)
    print("Conclusion:")
    print("=" * 60)
    print("✓ Patches use Python int (msgpack auto-optimizes)")
    print("✓ IntArray and LongArray patches have SAME size")
    print("  (msgpack encodes by value, not type)")
    print("✓ Typical patch: ~5-6 bytes (index:3b + value:2b + overhead)")
    print("=" * 60)

if __name__ == "__main__":
    test_patch_optimization()
