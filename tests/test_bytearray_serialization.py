#!/usr/bin/env python3
"""Test ByteArray serialization efficiency."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.nbt import ByteArray
from dragonbackup.chunk_diff import _serialize_value
import msgpack
import zlib

# Create a 4096-byte ByteArray (typical Blocks array)
test_data = bytes(range(256)) * 16  # 4096 bytes with pattern
test_array = ByteArray(test_data)

print(f"Original ByteArray size: {len(test_data)} bytes")

# Serialize it
serialized_value = _serialize_value(test_array)
print(f"Serialized value type: {type(serialized_value)}")
print(f"Serialized value keys: {serialized_value.keys() if isinstance(serialized_value, dict) else 'N/A'}")

# Pack with msgpack
msgpack_data = msgpack.packb(serialized_value, use_bin_type=True)
print(f"msgpack size (uncompressed): {len(msgpack_data)} bytes")

# Compress
compressed = zlib.compress(msgpack_data)
print(f"Compressed size: {len(compressed)} bytes")

# Check what's in the serialized value
if isinstance(serialized_value, dict) and '_type' in serialized_value:
    data_field = serialized_value['data']
    print(f"\nData field type: {type(data_field)}")
    print(f"Data field size: {len(data_field)} bytes")
    
    # Check msgpack encoding of just the data
    data_msgpack = msgpack.packb(data_field, use_bin_type=True)
    print(f"Data field msgpack size: {len(data_msgpack)} bytes")
    
    # Check if msgpack is storing it as binary or array
    unpacked = msgpack.unpackb(data_msgpack, raw=False)
    print(f"Unpacked data type: {type(unpacked)}")
