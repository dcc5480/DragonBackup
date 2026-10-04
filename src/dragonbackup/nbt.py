"""
NBT (Named Binary Tag) parser and serializer for Minecraft data.

Parsing then serializing is byte-exact: ``serialize_nbt(*parse_nbt(raw))`` returns the
original uncompressed bytes. To make that possible the parsed tree keeps everything
the binary format encodes:

- Tag types. Byte/Short/Int/Long/Float scalars parse to the ``int``/``float``
  subclasses below, so they behave like plain numbers but serialize with their original
  width. TAG_Double parses to a plain ``float``.
- Compound key order (``dict`` insertion order).
- The element type of empty lists (``EmptyList``).
- Exact string bytes. Java writes "modified UTF-8" (NUL as C0 80, supplementary
  characters as two 3-byte surrogates); strings are decoded to normal Python text and
  re-encoded the same way. Bytes that cannot round-trip parse to ``RawString``, which
  keeps the original bytes.

Values created by other code as plain ``int`` still serialize using the smallest tag
that fits (the historical behavior), so untyped callers keep working.
"""

from __future__ import annotations

import gzip
import io
import re
import struct
import zlib
from dataclasses import dataclass
from enum import IntEnum
from typing import Any, BinaryIO, Dict, List, Tuple, Union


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


class Byte(int):
    """TAG_Byte value."""
    __slots__ = ()


class Short(int):
    """TAG_Short value."""
    __slots__ = ()


class Int(int):
    """TAG_Int value."""
    __slots__ = ()


class Long(int):
    """TAG_Long value."""
    __slots__ = ()


class Float(float):
    """TAG_Float value (a float32 widened exactly to a Python float)."""
    __slots__ = ()


class Double(float):
    """Explicit TAG_Double. Parsing returns plain ``float`` for doubles; this exists so
    callers can force the double type where a plain float would be ambiguous."""
    __slots__ = ()


class EmptyList(list):
    """An empty TAG_List that remembers its declared element type."""
    __slots__ = ('elem_type',)

    def __init__(self, elem_type: int = 0, items=()):
        super().__init__(items)
        self.elem_type = int(elem_type)

    def __reduce_ex__(self, protocol):
        return (EmptyList, (self.elem_type, list(self)))


class RawString(str):
    """A TAG_String whose bytes are not valid modified UTF-8. Holds the exact bytes;
    the text value is a lossy decode for display only."""

    def __new__(cls, raw: bytes):
        obj = super().__new__(cls, raw.decode('utf-8', errors='replace'))
        obj.raw = bytes(raw)
        return obj

    def __eq__(self, other):
        if isinstance(other, RawString):
            return self.raw == other.raw
        return False

    def __ne__(self, other):
        return not self.__eq__(other)

    def __hash__(self):
        return hash(self.raw)

    def __reduce_ex__(self, protocol):
        return (RawString, (self.raw,))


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


SCALAR_TYPES = {
    Byte: TagType.BYTE,
    Short: TagType.SHORT,
    Int: TagType.INT,
    Long: TagType.LONG,
    Float: TagType.FLOAT,
    Double: TagType.DOUBLE,
}
SCALAR_CLASSES = {tag: cls for cls, tag in SCALAR_TYPES.items()}


# ---------------------------------------------------------------------------
# Modified UTF-8
# ---------------------------------------------------------------------------

_SUPPLEMENTARY = re.compile('[\U00010000-\U0010FFFF]')
_SURROGATE = re.compile('[\ud800-\udfff]')


def _split_surrogates(match: 're.Match') -> str:
    code = ord(match.group()) - 0x10000
    return chr(0xD800 + (code >> 10)) + chr(0xDC00 + (code & 0x3FF))


def encode_mutf8(value: str) -> bytes:
    """Encode text the way Java's DataOutput.writeUTF does."""
    if type(value) is RawString:
        return value.raw
    if value.isascii() and '\x00' not in value:
        return value.encode('ascii')
    text = _SUPPLEMENTARY.sub(_split_surrogates, value)
    return text.encode('utf-8', 'surrogatepass').replace(b'\x00', b'\xc0\x80')


def decode_mutf8(data: bytes) -> str:
    """Decode Java modified UTF-8. Returns RawString if the bytes would not re-encode
    identically (malformed data, standard 4-byte UTF-8, stray NUL bytes, ...)."""
    if data.isascii() and b'\x00' not in data:
        return data.decode('ascii')
    try:
        text = data.replace(b'\xc0\x80', b'\x00').decode('utf-8', 'surrogatepass')
        if _SURROGATE.search(text):
            # Pair up surrogate halves into real characters; lone halves are kept.
            text = text.encode('utf-16-le', 'surrogatepass').decode('utf-16-le', 'surrogatepass')
    except UnicodeDecodeError:
        return RawString(data)
    if encode_mutf8(text) != data:
        return RawString(data)
    return text


# ---------------------------------------------------------------------------
# Parsing
# ---------------------------------------------------------------------------

_BYTE = struct.Struct('>b').unpack_from
_SHORT = struct.Struct('>h').unpack_from
_USHORT = struct.Struct('>H').unpack_from
_INT = struct.Struct('>i').unpack_from
_LONG = struct.Struct('>q').unpack_from
_FLOAT = struct.Struct('>f').unpack_from
_DOUBLE = struct.Struct('>d').unpack_from

_LIST_FORMATS = {
    TagType.BYTE: ('b', 1, Byte),
    TagType.SHORT: ('h', 2, Short),
    TagType.INT: ('i', 4, Int),
    TagType.LONG: ('q', 8, Long),
    TagType.FLOAT: ('f', 4, Float),
    TagType.DOUBLE: ('d', 8, None),
}


class _Parser:
    __slots__ = ('data',)

    def __init__(self, data: bytes):
        self.data = data

    def _need(self, pos: int, size: int) -> None:
        if pos + size > len(self.data):
            raise EOFError("Unexpected end of NBT data")

    def string(self, pos: int) -> Tuple[str, int]:
        self._need(pos, 2)
        length = _USHORT(self.data, pos)[0]
        pos += 2
        self._need(pos, length)
        return decode_mutf8(self.data[pos:pos + length]), pos + length

    def payload(self, tag: int, pos: int) -> Tuple[Any, int]:
        data = self.data
        if tag == 10:
            return self.compound(pos)
        if tag == 8:
            return self.string(pos)
        if tag == 1:
            self._need(pos, 1)
            return Byte(_BYTE(data, pos)[0]), pos + 1
        if tag == 3:
            self._need(pos, 4)
            return Int(_INT(data, pos)[0]), pos + 4
        if tag == 9:
            return self.list(pos)
        if tag == 6:
            self._need(pos, 8)
            return _DOUBLE(data, pos)[0], pos + 8
        if tag == 4:
            self._need(pos, 8)
            return Long(_LONG(data, pos)[0]), pos + 8
        if tag == 5:
            self._need(pos, 4)
            return Float(_FLOAT(data, pos)[0]), pos + 4
        if tag == 2:
            self._need(pos, 2)
            return Short(_SHORT(data, pos)[0]), pos + 2
        if tag == 7:
            self._need(pos, 4)
            length = _INT(data, pos)[0]
            pos += 4
            self._need(pos, length)
            return ByteArray(bytes(data[pos:pos + length])), pos + length
        if tag == 11:
            self._need(pos, 4)
            length = _INT(data, pos)[0]
            pos += 4
            self._need(pos, length * 4)
            return IntArray(list(struct.unpack_from(f'>{length}i', data, pos))), pos + length * 4
        if tag == 12:
            self._need(pos, 4)
            length = _INT(data, pos)[0]
            pos += 4
            self._need(pos, length * 8)
            return LongArray(list(struct.unpack_from(f'>{length}q', data, pos))), pos + length * 8
        raise ValueError(f"Unknown tag type: {tag}")

    def compound(self, pos: int) -> Tuple[Dict[str, Any], int]:
        data = self.data
        result: Dict[str, Any] = {}
        while True:
            self._need(pos, 1)
            tag = data[pos]
            pos += 1
            if tag == 0:
                return result, pos
            name, pos = self.string(pos)
            result[name], pos = self.payload(tag, pos)

    def list(self, pos: int) -> Tuple[List[Any], int]:
        data = self.data
        self._need(pos, 5)
        elem = data[pos]
        length = _INT(data, pos + 1)[0]
        pos += 5
        if length <= 0:
            return (EmptyList(elem) if elem != 0 else []), pos
        numeric = _LIST_FORMATS.get(elem)
        if numeric is not None:
            code, size, cls = numeric
            self._need(pos, length * size)
            values = struct.unpack_from(f'>{length}{code}', data, pos)
            items = list(values) if cls is None else [cls(v) for v in values]
            return items, pos + length * size
        items = []
        payload = self.payload
        for _ in range(length):
            item, pos = payload(elem, pos)
            items.append(item)
        return items, pos


def _parse_root(data: bytes) -> Tuple[str, Dict[str, Any], int]:
    parser = _Parser(data)
    if not data:
        raise EOFError("Unexpected end of NBT data")
    tag = data[0]
    if tag != TagType.COMPOUND:
        raise ValueError(f"Root tag must be COMPOUND, got {tag}")
    name, pos = parser.string(1)
    value, pos = parser.compound(pos)
    return name, value, pos


def decompress_nbt_container(data: bytes) -> Tuple[bytes, str]:
    """Return (uncompressed bytes, container) for an NBT file.

    Containers: 'gzip:<os>' for Java-style gzip (no flags, zero mtime; <os> is the header's
    OS byte, 0 before Java 16 and 255 after), 'gziph:<header hex>' for other gzip files
    with a plain 10-byte header, 'gzip' for anything else, 'zlib', or 'raw'. compress_nbt_container reproduces Java's output byte-for-byte for 'gzip:<os>'
    and 'zlib' (both use zlib level 6, Java's Deflater default).
    """
    if data[:2] == b'\x1f\x8b':
        raw = gzip.decompress(data)
        if len(data) >= 10 and data[3:9] == b'\x00' * 6:
            return raw, f'gzip:{data[9]}'
        if len(data) >= 10 and data[3] == 0:
            # Plain header from another tool (e.g. Python's gzip): keep it verbatim.
            return raw, f'gziph:{data[:10].hex()}'
        return raw, 'gzip'
    if data[:1] == b'\x78':
        try:
            return zlib.decompress(data), 'zlib'
        except zlib.error:
            pass
    return data, 'raw'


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
    name, value, _ = _parse_root(data)
    return name, value


# ---------------------------------------------------------------------------
# Serialization
# ---------------------------------------------------------------------------

_P_BYTE = struct.Struct('>b').pack
_P_SHORT = struct.Struct('>h').pack
_P_USHORT = struct.Struct('>H').pack
_P_INT = struct.Struct('>i').pack
_P_LONG = struct.Struct('>q').pack
_P_FLOAT = struct.Struct('>f').pack
_P_DOUBLE = struct.Struct('>d').pack

_EXACT_TAGS = {
    Byte: 1, Short: 2, Int: 3, Long: 4, Float: 5, Double: 6, float: 6,
    str: 8, RawString: 8, bool: 1,
    ByteArray: 7, bytes: 7, IntArray: 11, LongArray: 12,
    list: 9, EmptyList: 9, dict: 10,
}


def _infer_int_tag(value: int) -> int:
    if -128 <= value <= 127:
        return 1
    if -32768 <= value <= 32767:
        return 2
    if -2147483648 <= value <= 2147483647:
        return 3
    return 4


def tag_type_of(value: Any) -> int:
    """NBT tag id for a value. Plain ints use the smallest type that fits."""
    tag = _EXACT_TAGS.get(type(value))
    if tag is not None:
        return tag
    if isinstance(value, int):
        for cls, cls_tag in SCALAR_TYPES.items():
            if isinstance(value, cls):
                return int(cls_tag)
        return _infer_int_tag(value)
    if isinstance(value, float):
        return 5 if isinstance(value, Float) else 6
    if isinstance(value, str):
        return 8
    if isinstance(value, dict):
        return 10
    if isinstance(value, list):
        return 9
    if isinstance(value, (bytes, bytearray)):
        return 7
    raise ValueError(f"Cannot determine tag type for {type(value)}")


def _list_elem_tag(values: List[Any]) -> int:
    if not values:
        return getattr(values, 'elem_type', 0)
    first = values[0]
    if type(first) is int:
        # Untyped ints: widen to the largest type any element needs.
        tag = 1
        for value in values:
            item_tag = tag_type_of(value)
            if item_tag > tag:
                tag = item_tag
        return tag
    return tag_type_of(first)


class _Writer:
    __slots__ = ('out', 'sort_keys')

    def __init__(self, sort_keys: bool = False):
        self.out: List[bytes] = []
        self.sort_keys = sort_keys

    def string(self, value: str) -> None:
        encoded = encode_mutf8(value)
        self.out.append(_P_USHORT(len(encoded)))
        self.out.append(encoded)

    def payload(self, tag: int, value: Any) -> None:
        out = self.out
        if tag == 10:
            self.compound(value)
        elif tag == 8:
            self.string(value)
        elif tag == 3:
            out.append(_P_INT(int(value)))
        elif tag == 1:
            out.append(_P_BYTE(int(value)))
        elif tag == 9:
            self.list(value)
        elif tag == 6:
            out.append(_P_DOUBLE(float(value)))
        elif tag == 4:
            out.append(_P_LONG(int(value)))
        elif tag == 5:
            out.append(_P_FLOAT(float(value)))
        elif tag == 2:
            out.append(_P_SHORT(int(value)))
        elif tag == 7:
            data = value.data if isinstance(value, ByteArray) else bytes(value)
            out.append(_P_INT(len(data)))
            out.append(data)
        elif tag == 11:
            data = value.data
            out.append(_P_INT(len(data)))
            if len(data):
                out.append(struct.pack(f'>{len(data)}i', *data))
        elif tag == 12:
            data = value.data
            out.append(_P_INT(len(data)))
            if len(data):
                out.append(struct.pack(f'>{len(data)}q', *data))
        else:
            raise ValueError(f"Unknown tag type: {tag}")

    def compound(self, values: Dict[str, Any]) -> None:
        out = self.out
        keys = sorted(values) if self.sort_keys else values
        for key in keys:
            value = values[key]
            tag = _EXACT_TAGS.get(type(value)) or tag_type_of(value)
            out.append(bytes((tag,)))
            self.string(key)
            self.payload(tag, value)
        out.append(b'\x00')

    def list(self, values: List[Any]) -> None:
        tag = _list_elem_tag(values)
        self.out.append(bytes((tag,)))
        self.out.append(_P_INT(len(values)))
        if not values:
            return
        numeric = _LIST_FORMATS.get(tag)
        if numeric is not None:
            code = numeric[0]
            if tag in (5, 6):
                self.out.append(struct.pack(f'>{len(values)}{code}', *[float(v) for v in values]))
            else:
                self.out.append(struct.pack(f'>{len(values)}{code}', *[int(v) for v in values]))
            return
        payload = self.payload
        for value in values:
            payload(tag, value)


def _serialize_root(name: str, value: Dict[str, Any], sort_keys: bool = False) -> bytes:
    writer = _Writer(sort_keys)
    writer.out.append(b'\x0a')
    writer.string(name)
    writer.compound(value)
    return b''.join(writer.out)


def java_gzip(data: bytes, os_byte: int = 0) -> bytes:
    """gzip exactly as java.util.zip.GZIPOutputStream writes it (level 6, zero mtime)."""
    compressor = zlib.compressobj(6, zlib.DEFLATED, -15)
    body = compressor.compress(data) + compressor.flush()
    header = b'\x1f\x8b\x08\x00\x00\x00\x00\x00\x00' + bytes((os_byte & 0xFF,))
    return header + body + struct.pack('<II', zlib.crc32(data), len(data) & 0xFFFFFFFF)


def compress_nbt_container(data: bytes, container: str) -> bytes:
    """Compress uncompressed NBT bytes for a container from decompress_nbt_container.
    Plain 'gzip' uses mtime=0 so identical content always produces identical files."""
    if container.startswith('gzip:'):
        return java_gzip(data, int(container[5:]))
    if container.startswith('gziph:'):
        header = bytes.fromhex(container[6:])
        level = {2: 9, 4: 1}.get(header[8], 6)  # XFL: 2 = max compression, 4 = fastest
        compressor = zlib.compressobj(level, zlib.DEFLATED, -15)
        body = compressor.compress(data) + compressor.flush()
        return header + body + struct.pack('<II', zlib.crc32(data), len(data) & 0xFFFFFFFF)
    if container == 'gzip':
        return gzip.compress(data, mtime=0)
    if container == 'zlib':
        return zlib.compress(data, 6)
    return data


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
    data = _serialize_root(name, value)
    if compress:
        return compress_nbt_container(data, 'gzip:0' if compression_type == 'gzip' else compression_type)
    return data


def serialize_nbt_canonical(name: str, value: Dict[str, Any]) -> bytes:
    """
    Serialize NBT data with canonical (sorted) key ordering.

    This produces deterministic output suitable for hashing.
    Keys in compound tags are sorted alphabetically.
    """
    return _serialize_root(name, value, sort_keys=True)


# ---------------------------------------------------------------------------
# Stream wrappers (kept for existing callers)
# ---------------------------------------------------------------------------

class NBTReader:
    """Reads one named root compound from a binary stream."""

    def __init__(self, stream: BinaryIO):
        self.stream = stream

    def read_named_tag(self) -> Tuple[str, Dict[str, Any]]:
        start = self.stream.tell() if self.stream.seekable() else None
        data = self.stream.read()
        name, value, consumed = _parse_root(data)
        if start is not None:
            self.stream.seek(start + consumed)
        return name, value


class NBTWriter:
    """Writes one named root compound to a binary stream."""

    def __init__(self, stream: BinaryIO):
        self.stream = stream

    def write_named_tag(self, name: str, value: Dict[str, Any], sort_keys: bool = False) -> None:
        self.stream.write(_serialize_root(name, value, sort_keys))


def nbt_equals(a: NBTValue, b: NBTValue) -> bool:
    """
    Deep equality check for NBT values, including tag types.
    """
    if type(a) != type(b):
        return False

    if isinstance(a, dict):
        if list(a.keys()) != list(b.keys()):  # type: ignore
            return False
        return all(nbt_equals(a[k], b[k]) for k in a.keys())  # type: ignore

    if isinstance(a, list):
        if len(a) != len(b):  # type: ignore
            return False
        if isinstance(a, EmptyList) and a.elem_type != b.elem_type:  # type: ignore
            return False
        return all(nbt_equals(x, y) for x, y in zip(a, b))  # type: ignore

    if isinstance(a, float):
        return _P_DOUBLE(a) == _P_DOUBLE(b)  # distinguishes -0.0 and NaN payloads

    return a == b
