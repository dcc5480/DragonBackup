"""Reading the stored bytes of file versions (store format 8; docs/java-engine.md), for tests
that check how the engine stored something. A reference reader of the documented format,
not part of the engine.

files.encoding: 0 raw, 1 raw deflate stream, 2 the content of another version (LEB128
version, then its UTF-8 path). Diffs: 0x03 append to the previous version (LEB128 base
version, raw deflate of the added bytes); 0x04 append to another file's version (LEB128
base version, LEB128 path length, UTF-8 path, raw deflate).
"""
import zlib

RAW, DEFLATE, SAME_AS = 0, 1, 2
APPEND_TAG, APPEND_OTHER_TAG = 0x03, 0x04


def deflate(data: bytes) -> bytes:
    """A raw deflate stream at level 6, as the engine writes."""
    c = zlib.compressobj(6, zlib.DEFLATED, -15)
    return c.compress(data) + c.flush()


def _read_leb128(data: bytes, pos: int):
    value = shift = 0
    while True:
        byte = data[pos]
        pos += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, pos
        shift += 7


def decode_same_as(data: bytes):
    """(path, version) of the version a SAME_AS row has the content of."""
    version, pos = _read_leb128(data, 0)
    return data[pos:].decode('utf-8'), version


def append_base(diff: bytes, path: str):
    """(path, version, start of the deflate stream) of an append diff of the file at path."""
    base, pos = _read_leb128(diff, 1)
    if diff[0] == APPEND_OTHER_TAG:
        length, pos = _read_leb128(diff, pos)
        path, pos = diff[pos:pos + length].decode('utf-8'), pos + length
    return path, base, pos


def decode_append(diff: bytes):
    """(base version, added bytes) of an append diff."""
    _, base, pos = append_base(diff, '')
    return base, zlib.decompress(diff[pos:], -15)
