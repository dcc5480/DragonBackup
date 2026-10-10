"""lz4-java's LZ4Block stream format, used by Minecraft for LZ4-compressed chunks.

Minecraft 1.20.5+ can store region chunks with compression type 4
(`region-file-compression=lz4`), written with `new LZ4BlockOutputStream(out)`:
64 KiB blocks, LZ4 "fast" compression, and an XXHash32 checksum per block, followed
by an empty end block. `compress` reproduces that output byte-for-byte (lz4-java uses
the same C LZ4 routine as the Python lz4 package).

Block layout (little-endian integers):
    b'LZ4Block' | token | compressed length | original length | checksum | data
where token = method (0x10 raw, 0x20 LZ4) | (log2(block size) - 10).
"""
from __future__ import annotations

import struct

import lz4.block
import xxhash

MAGIC = b'LZ4Block'
METHOD_RAW = 0x10
METHOD_LZ4 = 0x20
DEFAULT_BLOCK_SIZE = 1 << 16
CHECKSUM_SEED = 0x9747B28C
_HEADER = struct.Struct('<iii')


def _level(block_size: int) -> int:
    return max(0, (block_size - 1).bit_length() - 10)


def _checksum(data: bytes) -> int:
    return xxhash.xxh32(data, seed=CHECKSUM_SEED).intdigest() & 0x0FFFFFFF


def compress(data: bytes, block_size: int = DEFAULT_BLOCK_SIZE) -> bytes:
    level = _level(block_size)
    out = []
    for start in range(0, len(data), block_size):
        chunk = data[start:start + block_size]
        packed = lz4.block.compress(chunk, mode='default', store_size=False)
        if len(packed) >= len(chunk):
            method, packed = METHOD_RAW, chunk
        else:
            method = METHOD_LZ4
        out.append(MAGIC + bytes((method | level,)) + _HEADER.pack(len(packed), len(chunk), _checksum(chunk)) + packed)
    # finish() writes an empty raw block as the end marker.
    out.append(MAGIC + bytes((METHOD_RAW | level,)) + _HEADER.pack(0, 0, 0))
    return b''.join(out)


def decompress(data: bytes) -> bytes:
    out = []
    pos = 0
    while pos < len(data):
        if data[pos:pos + 8] != MAGIC:
            raise ValueError('Not an LZ4Block stream')
        token = data[pos + 8]
        compressed_len, original_len, checksum = _HEADER.unpack_from(data, pos + 9)
        pos += 8 + 1 + _HEADER.size
        if original_len == 0:
            break  # end marker
        payload = data[pos:pos + compressed_len]
        pos += compressed_len
        method = token & 0xF0
        if method == METHOD_RAW:
            block = bytes(payload)
        elif method == METHOD_LZ4:
            block = lz4.block.decompress(payload, uncompressed_size=original_len)
        else:
            raise ValueError(f'Unknown LZ4Block method {method:#x}')
        if _checksum(block) != checksum:
            raise ValueError('LZ4Block checksum mismatch')
        out.append(block)
    return b''.join(out)
