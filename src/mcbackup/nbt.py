"""
NBT (Named Binary Tag) parser and serializer for Minecraft data.

NBT is Minecraft's binary serialization format. This module provides:
- Parsing of NBT data from bytes
- Serialization back to bytes
- Canonical serialization with sorted keys for hashing
"""

from __future__ import annotations

import gzip
import io
import struct
import zlib
from dataclasses import dataclass
from enum import IntEnum
from typing import Any, BinaryIO, Dict, List, Optional, Tuple, Union


class TagType(IntEnum):
    """NBT tag type identifiers."""
    END = 0
    BYTE = 1
    SHORT = 2
    INT = 3
    LONG = 4
    FLOAT = 5
    DOUBLE = 6
    BYTE_ARRAY = 7
    STRING = 8
    LIST = 9
    COMPOUND = 10
    INT_ARRAY = 11
    LONG_ARRAY = 12


# Type alias for NBT values
NBTValue = Union[
    int, float, str, bytes,
    List[Any],
    Dict[str, Any],
    'ByteArray', 'IntArray', 'LongArray'
]


@dataclass
class ByteArray:
    """Wrapper for NBT byte arrays to distinguish from regular bytes."""
    data: bytes
    
    def __eq__(self, other: object) -> bool:
        if isinstance(other, ByteArray):
            return self.data == other.data
        return False
    
    def __hash__(self) -> int:
        return hash(self.data)


@dataclass
class IntArray:
    """Wrapper for NBT int arrays."""
    data: List[int]
    
    def __eq__(self, other: object) -> bool:
        if isinstance(other, IntArray):
            return self.data == other.data
        return False
    
    def __hash__(self) -> int:
        return hash(tuple(self.data))


@dataclass  
class LongArray:
    """Wrapper for NBT long arrays."""
    data: List[int]
    
    def __eq__(self, other: object) -> bool:
        if isinstance(other, LongArray):
            return self.data == other.data
        return False
    
    def __hash__(self) -> int:
        return hash(tuple(self.data))


class NBTReader:
    """Reads NBT data from a binary stream."""
    
    def __init__(self, stream: BinaryIO):
        self.stream = stream
    
    def read_byte(self) -> int:
        data = self.stream.read(1)
        if len(data) < 1:
            raise EOFError("Unexpected end of NBT data")
        return struct.unpack('>b', data)[0]
    
    def read_ubyte(self) -> int:
        data = self.stream.read(1)
        if len(data) < 1:
            raise EOFError("Unexpected end of NBT data")
        return data[0]
    
    def read_short(self) -> int:
        data = self.stream.read(2)
        if len(data) < 2:
            raise EOFError("Unexpected end of NBT data")
        return struct.unpack('>h', data)[0]
    
    def read_ushort(self) -> int:
        data = self.stream.read(2)
        if len(data) < 2:
            raise EOFError("Unexpected end of NBT data")
        return struct.unpack('>H', data)[0]
    
    def read_int(self) -> int:
        data = self.stream.read(4)
        if len(data) < 4:
            raise EOFError("Unexpected end of NBT data")
        return struct.unpack('>i', data)[0]
    
    def read_long(self) -> int:
        data = self.stream.read(8)
        if len(data) < 8:
            raise EOFError("Unexpected end of NBT data")
        return struct.unpack('>q', data)[0]
    
    def read_float(self) -> float:
        data = self.stream.read(4)
        if len(data) < 4:
            raise EOFError("Unexpected end of NBT data")
        return struct.unpack('>f', data)[0]
    
    def read_double(self) -> float:
        data = self.stream.read(8)
        if len(data) < 8:
            raise EOFError("Unexpected end of NBT data")
        return struct.unpack('>d', data)[0]
    
    def read_string(self) -> str:
        length = self.read_ushort()
        data = self.stream.read(length)
        if len(data) < length:
            raise EOFError("Unexpected end of NBT data")
        return data.decode('utf-8', errors='replace')
    
    def read_byte_array(self) -> ByteArray:
        length = self.read_int()
        data = self.stream.read(length)
        if len(data) < length:
            raise EOFError("Unexpected end of NBT data")
        return ByteArray(data)
    
    def read_int_array(self) -> IntArray:
        length = self.read_int()
        data = self.stream.read(length * 4)
        if len(data) < length * 4:
            raise EOFError("Unexpected end of NBT data")
        values = list(struct.unpack(f'>{length}i', data))
        return IntArray(values)
    
    def read_long_array(self) -> LongArray:
        length = self.read_int()
        data = self.stream.read(length * 8)
        if len(data) < length * 8:
            raise EOFError("Unexpected end of NBT data")
        values = list(struct.unpack(f'>{length}q', data))
        return LongArray(values)
    
    def read_list(self) -> List[Any]:
        item_type = TagType(self.read_ubyte())
        length = self.read_int()
        
        if item_type == TagType.END:
            return []
        
        items = []
        for _ in range(length):
            items.append(self.read_payload(item_type))
        return items
    
    def read_compound(self) -> Dict[str, Any]:
        result: Dict[str, Any] = {}
        while True:
            tag_type = TagType(self.read_ubyte())
            if tag_type == TagType.END:
                break
            name = self.read_string()
            value = self.read_payload(tag_type)
            result[name] = value
        return result
    
    def read_payload(self, tag_type: TagType) -> NBTValue:
        """Read the payload for a given tag type."""
        if tag_type == TagType.BYTE:
            return self.read_byte()
        elif tag_type == TagType.SHORT:
            return self.read_short()
        elif tag_type == TagType.INT:
            return self.read_int()
        elif tag_type == TagType.LONG:
            return self.read_long()
        elif tag_type == TagType.FLOAT:
            return self.read_float()
        elif tag_type == TagType.DOUBLE:
            return self.read_double()
        elif tag_type == TagType.BYTE_ARRAY:
            return self.read_byte_array()
        elif tag_type == TagType.STRING:
            return self.read_string()
        elif tag_type == TagType.LIST:
            return self.read_list()
        elif tag_type == TagType.COMPOUND:
            return self.read_compound()
        elif tag_type == TagType.INT_ARRAY:
            return self.read_int_array()
        elif tag_type == TagType.LONG_ARRAY:
            return self.read_long_array()
        else:
            raise ValueError(f"Unknown tag type: {tag_type}")
    
    def read_named_tag(self) -> Tuple[str, Dict[str, Any]]:
        """Read a named tag (the root of an NBT structure)."""
        tag_type = TagType(self.read_ubyte())
        if tag_type != TagType.COMPOUND:
            raise ValueError(f"Root tag must be COMPOUND, got {tag_type}")
        name = self.read_string()
        value = self.read_compound()
        return name, value


class NBTWriter:
    """Writes NBT data to a binary stream."""
    
    def __init__(self, stream: BinaryIO):
        self.stream = stream
    
    def write_byte(self, value: int) -> None:
        self.stream.write(struct.pack('>b', value))
    
    def write_ubyte(self, value: int) -> None:
        self.stream.write(bytes([value]))
    
    def write_short(self, value: int) -> None:
        self.stream.write(struct.pack('>h', value))
    
    def write_ushort(self, value: int) -> None:
        self.stream.write(struct.pack('>H', value))
    
    def write_int(self, value: int) -> None:
        self.stream.write(struct.pack('>i', value))
    
    def write_long(self, value: int) -> None:
        self.stream.write(struct.pack('>q', value))
    
    def write_float(self, value: float) -> None:
        self.stream.write(struct.pack('>f', value))
    
    def write_double(self, value: float) -> None:
        self.stream.write(struct.pack('>d', value))
    
    def write_string(self, value: str) -> None:
        encoded = value.encode('utf-8')
        self.write_ushort(len(encoded))
        self.stream.write(encoded)
    
    def write_byte_array(self, value: ByteArray) -> None:
        self.write_int(len(value.data))
        self.stream.write(value.data)
    
    def write_int_array(self, value: IntArray) -> None:
        data = value.data
        self.write_int(len(data))
        # Bulk pack all ints at once instead of individual writes
        if data:
            self.stream.write(struct.pack(f'>{len(data)}i', *data))
    
    def write_long_array(self, value: LongArray) -> None:
        data = value.data
        self.write_int(len(data))
        # Bulk pack all longs at once instead of individual writes
        if data:
            self.stream.write(struct.pack(f'>{len(data)}q', *data))
    
    def get_tag_type(self, value: NBTValue) -> TagType:
        """Determine the tag type for a value."""
        if isinstance(value, bool):
            return TagType.BYTE
        elif isinstance(value, int):
            if -128 <= value <= 127:
                return TagType.BYTE
            elif -32768 <= value <= 32767:
                return TagType.SHORT
            elif -2147483648 <= value <= 2147483647:
                return TagType.INT
            else:
                return TagType.LONG
        elif isinstance(value, float):
            return TagType.DOUBLE
        elif isinstance(value, str):
            return TagType.STRING
        elif isinstance(value, ByteArray):
            return TagType.BYTE_ARRAY
        elif isinstance(value, IntArray):
            return TagType.INT_ARRAY
        elif isinstance(value, LongArray):
            return TagType.LONG_ARRAY
        elif isinstance(value, list):
            return TagType.LIST
        elif isinstance(value, dict):
            return TagType.COMPOUND
        else:
            raise ValueError(f"Cannot determine tag type for {type(value)}")
    
    def write_list(self, values: List[Any], sort_keys: bool = False) -> None:
        if not values:
            self.write_ubyte(TagType.END)
            self.write_int(0)
            return
        
        # Determine item type - for integer lists, find the widest type needed
        item_type = self.get_tag_type(values[0])
        
        # If it's a numeric type, check all values to find the widest needed
        if item_type in (TagType.BYTE, TagType.SHORT, TagType.INT, TagType.LONG):
            for value in values:
                val_type = self.get_tag_type(value)
                # Widen type if needed (BYTE < SHORT < INT < LONG)
                if val_type.value > item_type.value:
                    item_type = val_type
        
        self.write_ubyte(item_type)
        self.write_int(len(values))
        
        for value in values:
            self.write_payload(value, item_type, sort_keys)  # Pass sort_keys for nested compounds
    
    def write_compound(self, values: Dict[str, Any], sort_keys: bool = False) -> None:
        keys = sorted(values.keys()) if sort_keys else values.keys()
        for key in keys:
            value = values[key]
            tag_type = self.get_tag_type(value)
            self.write_ubyte(tag_type)
            self.write_string(key)
            self.write_payload(value, tag_type, sort_keys)  # Pass sort_keys to nested compounds
        self.write_ubyte(TagType.END)
    
    def write_payload(self, value: NBTValue, tag_type: TagType, sort_keys: bool = False) -> None:
        """Write the payload for a given value and tag type."""
        if tag_type == TagType.BYTE:
            self.write_byte(int(value))  # type: ignore
        elif tag_type == TagType.SHORT:
            self.write_short(int(value))  # type: ignore
        elif tag_type == TagType.INT:
            self.write_int(int(value))  # type: ignore
        elif tag_type == TagType.LONG:
            self.write_long(int(value))  # type: ignore
        elif tag_type == TagType.FLOAT:
            self.write_float(float(value))  # type: ignore
        elif tag_type == TagType.DOUBLE:
            self.write_double(float(value))  # type: ignore
        elif tag_type == TagType.BYTE_ARRAY:
            self.write_byte_array(value)  # type: ignore
        elif tag_type == TagType.STRING:
            self.write_string(str(value))
        elif tag_type == TagType.LIST:
            self.write_list(value, sort_keys)  # type: ignore
        elif tag_type == TagType.COMPOUND:
            self.write_compound(value, sort_keys)  # type: ignore
        elif tag_type == TagType.INT_ARRAY:
            self.write_int_array(value)  # type: ignore
        elif tag_type == TagType.LONG_ARRAY:
            self.write_long_array(value)  # type: ignore
        else:
            raise ValueError(f"Unknown tag type: {tag_type}")
    
    def write_named_tag(self, name: str, value: Dict[str, Any], sort_keys: bool = False) -> None:
        """Write a named compound tag (the root of an NBT structure)."""
        self.write_ubyte(TagType.COMPOUND)
        self.write_string(name)
        self.write_compound(value, sort_keys)


@dataclass
class TypedNBT:
    """
    NBT data with preserved type information.
    
    This is used when we need to preserve exact types during round-trip,
    since Python's type inference may not match the original NBT types.
    """
    tag_type: TagType
    value: NBTValue


class TypedNBTReader(NBTReader):
    """NBT reader that preserves type information."""
    
    def read_payload_typed(self, tag_type: TagType) -> TypedNBT:
        """Read payload and wrap with type information."""
        value = self.read_payload(tag_type)
        return TypedNBT(tag_type, value)
    
    def read_compound_typed(self) -> Dict[str, TypedNBT]:
        result: Dict[str, TypedNBT] = {}
        while True:
            tag_type = TagType(self.read_ubyte())
            if tag_type == TagType.END:
                break
            name = self.read_string()
            result[name] = self.read_payload_typed(tag_type)
        return result
    
    def read_list_typed(self) -> Tuple[TagType, List[Any]]:
        """Read list and return (item_type, items)."""
        item_type = TagType(self.read_ubyte())
        length = self.read_int()
        
        if item_type == TagType.END:
            return item_type, []
        
        items = []
        for _ in range(length):
            items.append(self.read_payload(item_type))
        return item_type, items


def parse_nbt(data: bytes, compressed: bool = True) -> Tuple[str, Dict[str, Any]]:
    """
    Parse NBT data from bytes.
    
    Args:
        data: Raw NBT bytes (possibly compressed)
        compressed: If True, try to decompress (gzip first, then zlib)
    
    Returns:
        Tuple of (root_name, root_compound)
    """
    if compressed:
        try:
            data = gzip.decompress(data)
        except gzip.BadGzipFile:
            try:
                data = zlib.decompress(data)
            except zlib.error:
                pass
    
    stream = io.BytesIO(data)
    reader = NBTReader(stream)
    return reader.read_named_tag()


def serialize_nbt(name: str, value: Dict[str, Any], compress: bool = True, 
                  compression_type: str = 'gzip') -> bytes:
    """
    Serialize NBT data to bytes.
    
    Args:
        name: Root tag name
        value: Root compound data
        compress: Whether to compress the output
        compression_type: 'gzip' or 'zlib'
    
    Returns:
        Serialized NBT bytes
    """
    stream = io.BytesIO()
    writer = NBTWriter(stream)
    writer.write_named_tag(name, value)
    data = stream.getvalue()
    
    if compress:
        if compression_type == 'gzip':
            return gzip.compress(data)
        elif compression_type == 'zlib':
            return zlib.compress(data)
    
    return data


def serialize_nbt_canonical(name: str, value: Dict[str, Any]) -> bytes:
    """
    Serialize NBT data with canonical (sorted) key ordering.
    
    This produces deterministic output suitable for hashing.
    Keys in compound tags are sorted alphabetically.
    
    Args:
        name: Root tag name
        value: Root compound data
    
    Returns:
        Canonical serialized NBT bytes (uncompressed)
    """
    stream = io.BytesIO()
    writer = NBTWriter(stream)
    writer.write_named_tag(name, value, sort_keys=True)
    return stream.getvalue()


def nbt_equals(a: NBTValue, b: NBTValue) -> bool:
    """
    Deep equality check for NBT values.
    
    Handles the special array wrapper types correctly.
    """
    if type(a) != type(b):
        return False
    
    if isinstance(a, dict):
        if set(a.keys()) != set(b.keys()):  # type: ignore
            return False
        return all(nbt_equals(a[k], b[k]) for k in a.keys())  # type: ignore
    
    if isinstance(a, list):
        if len(a) != len(b):  # type: ignore
            return False
        return all(nbt_equals(x, y) for x, y in zip(a, b))  # type: ignore
    
    return a == b
