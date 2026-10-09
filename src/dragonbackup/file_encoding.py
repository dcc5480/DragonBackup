"""How versions of files other than region files are stored (store format 8). The Java
engine's FileEncoding.java is the same.

A full version's row says how its data is kept (files.encoding):
  0  RAW: the file's bytes;
  1  DEFLATE: a raw deflate stream (level 6) of them, for a file that is not in an already
     compressed format (see already_compressed) when that keeps at most 90% of its size:
     logs, configs, scripts, text, uncompressed NBT;
  2  SAME_AS: the same content as another stored full version, of 4 KiB or more (a copied,
     moved or renamed file, or one changed back): LEB128 version, then that version's
     UTF-8 path. Such a version is never itself a SAME_AS one.
files.size is the file's length (rows written from format 8 on; NULL before).

A file that only grew since its previous version (a log) is stored as a diff (files.is_diff) of
APPEND_TAG, the base version (LEB128) and a raw deflate stream of the appended bytes.
A file of MIN_OTHER_APPEND_SIZE or more that is another file's version from the previous
snapshot, in the same folder, with bytes added (a log renamed on a restart, or renamed
again) is stored as a diff of APPEND_OTHER_TAG, the base version (LEB128), the length of
the base's UTF-8 path (LEB128), that path and a raw deflate stream of the appended bytes.
NBT diffs start with other bytes (see chunk_diff), so a diff says what it is.
"""
from __future__ import annotations

import zlib
from typing import Tuple

RAW, DEFLATE, SAME_AS = 0, 1, 2
APPEND_TAG = 0x03
APPEND_OTHER_TAG = 0x04
MIN_OTHER_APPEND_SIZE = 1 << 20
MIN_COMPRESS_SIZE = 64
COMPRESS_RATIO = 0.9
MIN_DEDUP_SIZE = 4096

# Leading bytes of formats that are compressed already (archives, jars, images, audio,
# gzip NBT), which deflate would not shrink.
_MAGIC = (
    b'\x1f\x8b',                                     # gzip (NBT files, .gz logs)
    b'PK\x03\x04', b'PK\x05\x06', b'PK\x07\x08',     # zip, jar
    b'\x89PNG', b'\xff\xd8\xff', b'GIF8',            # images
    b'OggS', b'fLaC', b'ID3',                        # audio
    b'\xfd7zXZ\x00', b"7z\xbc\xaf'\x1c", b'BZh', b'\x28\xb5\x2f\xfd', b'\x04\x22\x4d\x18', b'Rar!',
    b'wOF2', b'wOFF',                                # fonts
)
_ZLIB_SECOND = (0x01, 0x5E, 0x9C, 0xDA)


def already_compressed(data: bytes) -> bool:
    """Whether data is in a format that is compressed already."""
    if data.startswith(_MAGIC):
        return True
    if len(data) >= 2 and data[0] == 0x78 and data[1] in _ZLIB_SECOND:
        return True  # zlib (NBT files)
    if len(data) >= 12 and data[:4] == b'RIFF' and data[8:12] == b'WEBP':
        return True
    return len(data) >= 12 and data[4:8] == b'ftyp'  # mp4, m4a


def deflate(data: bytes) -> bytes:
    co = zlib.compressobj(6, zlib.DEFLATED, -15)
    return co.compress(data) + co.flush()


def inflate(data: bytes) -> bytes:
    do = zlib.decompressobj(-15)
    out = do.decompress(data) + do.flush()
    if not do.eof:
        raise ValueError("Incomplete or truncated compressed stream")
    return out


def compress_part(data: bytes) -> Tuple[int, bytes]:
    """The encoding and stored bytes of a large file's part (RAW or DEFLATE), whose file is
    not in an already compressed format."""
    compressed = deflate(data)
    if len(compressed) <= len(data) * COMPRESS_RATIO:
        return DEFLATE, compressed
    return RAW, data


def encode_full(data: bytes) -> Tuple[int, bytes]:
    """The encoding and stored bytes of a full version (RAW or DEFLATE)."""
    if len(data) < MIN_COMPRESS_SIZE or already_compressed(data):
        return RAW, data
    compressed = deflate(data)
    if len(compressed) <= len(data) * COMPRESS_RATIO:
        return DEFLATE, compressed
    return RAW, data


def _leb128(value: int) -> bytes:
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def _read_leb128(data: bytes, pos: int) -> Tuple[int, int]:
    value = shift = 0
    while True:
        if pos >= len(data) or shift > 63:
            raise ValueError("Truncated stored file reference")
        byte = data[pos]
        pos += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, pos
        shift += 7


def encode_same_as(path: str, version: int) -> bytes:
    return _leb128(version) + path.encode('utf-8')


def decode_same_as(data: bytes) -> Tuple[str, int]:
    """(path, version) of the version a SAME_AS row has the content of."""
    version, pos = _read_leb128(data, 0)
    return data[pos:].decode('utf-8'), version


def is_append(diff: bytes) -> bool:
    """Whether a diff is an append diff (of the same file or another)."""
    return bool(diff) and diff[0] in (APPEND_TAG, APPEND_OTHER_TAG)


def encode_append(base_version: int, appended: bytes) -> bytes:
    return bytes([APPEND_TAG]) + _leb128(base_version) + deflate(appended)


def encode_append_other(base_path: str, base_version: int, appended: bytes) -> bytes:
    name = base_path.encode('utf-8')
    return bytes([APPEND_OTHER_TAG]) + _leb128(base_version) + _leb128(len(name)) + name + deflate(appended)


def append_base(diff: bytes, path: str) -> Tuple[str, int, int]:
    """(path, version) of an append diff's base, a diff of the file at path, and where its
    deflate stream starts."""
    base, pos = _read_leb128(diff, 1)
    if diff[0] == APPEND_OTHER_TAG:
        length, pos = _read_leb128(diff, pos)
        if pos + length > len(diff):
            raise ValueError("Truncated stored file reference")
        path, pos = diff[pos:pos + length].decode('utf-8'), pos + length
    return path, base, pos


def decode_append(diff: bytes) -> Tuple[int, bytes]:
    """(base version, appended bytes) of an append diff (append_base names its file)."""
    _, base, pos = append_base(diff, '')
    return base, inflate(diff[pos:])
