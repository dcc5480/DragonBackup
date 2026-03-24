#!/usr/bin/env python3
"""Test msgpack integer encoding to understand size efficiency."""

import msgpack
import numpy as np

def test_integer_encoding():
    """Test how msgpack encodes different integer sizes."""
    
    print("=" * 60)
    print("msgpack Integer Encoding Analysis")
    print("=" * 60)
    
    # Test individual integers of different sizes
    test_values = [
        (0, "zero"),
        (127, "max positive fixint"),
        (128, "min uint8"),
        (255, "max uint8"),
        (256, "min uint16"),
        (4095, "typical array index"),
        (4096, "max typical index"),
        (65535, "max uint16"),
        (65536, "min uint32"),
        (-1, "negative fixint"),
        (-32, "min negative fixint"),
        (-33, "min int8"),
        (-128, "min int8"),
        (-129, "min int16"),
    ]
    
    print("\n1. Individual Integer Encoding:")
    print("-" * 60)
    for value, description in test_values:
        packed = msgpack.packb(value)
        print(f"  {value:8d} ({description:25s}): {len(packed)} bytes")
    
    # Test arrays of integers
    print("\n2. Array Encoding (list of integers):")
    print("-" * 60)
    
    # Small values (0-127) - should use fixint
    small_array = list(range(100))
    packed = msgpack.packb(small_array)
    print(f"  100 small ints (0-99):        {len(packed)} bytes ({len(packed)/100:.2f} bytes/int)")
    
    # Medium values (0-4095) - typical array indices
    medium_array = list(range(0, 4096, 41))  # 100 values
    packed = msgpack.packb(medium_array)
    print(f"  100 medium ints (0-4095):     {len(packed)} bytes ({len(packed)/100:.2f} bytes/int)")
    
    # Large values (0-65535)
    large_array = list(range(0, 65536, 655))  # 100 values
    packed = msgpack.packb(large_array)
    print(f"  100 large ints (0-65535):     {len(packed)} bytes ({len(packed)/100:.2f} bytes/int)")
    
    # Very large values
    vlarge_array = list(range(0, 1000000, 10000))  # 100 values
    packed = msgpack.packb(vlarge_array)
    print(f"  100 vlarge ints (0-1000000):  {len(packed)} bytes ({len(packed)/100:.2f} bytes/int)")
    
    # Test tuples (index, value) pairs - current patch format
    print("\n3. Patch Format: List of (index, value) tuples:")
    print("-" * 60)
    
    # Typical patch: indices 0-4095, values 0-255
    patch_tuples = [(i, i % 256) for i in range(0, 4096, 41)]  # 100 patches
    packed = msgpack.packb(patch_tuples)
    print(f"  100 patches (idx:0-4095, val:0-255): {len(packed)} bytes ({len(packed)/100:.2f} bytes/patch)")
    
    # Test with numpy int16 for indices (converted to Python int)
    print("\n4. Testing different patch formats:")
    print("-" * 60)
    
    # Note: msgpack can't serialize numpy types directly, must convert to Python int
    # This is actually GOOD - Python ints use variable-length encoding!
    
    # Test IntArray vs LongArray serialization
    print("\n5. IntArray vs LongArray serialization:")
    print("-" * 60)
    
    # IntArray - list of int32 values converted to Python int
    int_array = [int(np.int32(i)) for i in range(100)]
    packed = msgpack.packb(int_array)
    print(f"  100 int32->int values:  {len(packed)} bytes ({len(packed)/100:.2f} bytes/int)")
    
    # LongArray - list of int64 values converted to Python int
    long_array = [int(np.int64(i)) for i in range(100)]
    packed = msgpack.packb(long_array)
    print(f"  100 int64->int values:  {len(packed)} bytes ({len(packed)/100:.2f} bytes/int)")
    
    # Regular Python ints (msgpack optimizes these)
    py_int_array = list(range(100))
    packed = msgpack.packb(py_int_array)
    print(f"  100 Python ints:        {len(packed)} bytes ({len(packed)/100:.2f} bytes/int)")
    
    # Test what happens with large int32 values
    large_int32 = [int(np.int32(1000000 + i)) for i in range(100)]
    packed = msgpack.packb(large_int32)
    print(f"  100 large int32->int:   {len(packed)} bytes ({len(packed)/100:.2f} bytes/int)")
    
    # Test what happens with large int64 values
    large_int64 = [int(np.int64(1000000 + i)) for i in range(100)]
    packed = msgpack.packb(large_int64)
    print(f"  100 large int64->int:   {len(packed)} bytes ({len(packed)/100:.2f} bytes/int)")
    
    print("\n" + "=" * 60)
    print("Key Findings:")
    print("=" * 60)
    print("msgpack uses variable-length encoding:")
    print("  - Positive fixint (0-127): 1 byte")
    print("  - uint8 (128-255): 2 bytes")
    print("  - uint16 (256-65535): 3 bytes")
    print("  - uint32 (65536+): 5 bytes")
    print("  - Negative fixint (-1 to -32): 1 byte")
    print("  - int8 (-128 to -33): 2 bytes")
    print("  - int16 (-32768 to -129): 3 bytes")
    print("\nFor optimal patch storage:")
    print("  - Convert indices to Python int (msgpack auto-optimizes)")
    print("  - Convert values to Python int (msgpack auto-optimizes)")
    print("  - Avoid numpy types (they may force larger encodings)")
    print("=" * 60)

if __name__ == "__main__":
    test_integer_encoding()
