"""lz4-java's LZ4Block stream format, used by Minecraft for LZ4-compressed chunks.

Minecraft 1.20.5+ can store region chunks with compression type 4
(`region-file-compression=lz4`), written with `new LZ4BlockOutputStream(out)`:
64 KiB blocks, LZ4 "fast" compression, and an XXHash32 checksum per block, followed
by an empty end block.

lz4-java compresses with its Java compressor on a server, and maybe its native library
(the LZ4 C library) on a client; `compress(data, compressor='java')` and
`compressor='native'` reproduce each byte for byte (pure Python, so slow: for a few
chunks). The default, the Python lz4 package, is fast but gives other valid bytes: its LZ4
build hashes 5 bytes where lz4-java hashes 4.

The compressor is a port of lz4-java's LZ4JavaSafeCompressor.compress64k
(https://github.com/lz4/lz4-java), Copyright 2020 Adrien Grand and the lz4-java
contributors, Apache License 2.0 (https://www.apache.org/licenses/LICENSE-2.0); changed:
written as one method over byte arrays. It is itself a port of LZ4's
(https://github.com/lz4/lz4), under the BSD 2-Clause License:

Copyright (c) 2011-2023, Yann Collet. All rights reserved.

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice, this
  list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright notice, this
  list of conditions and the following disclaimer in the documentation and/or
  other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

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


def _le32(b: bytes, i: int) -> int:
    return b[i] | b[i + 1] << 8 | b[i + 2] << 16 | b[i + 3] << 24


def _hash(b: bytes, i: int) -> int:
    return ((_le32(b, i) * 2654435761) & 0xFFFFFFFF) >> 19


def _write_length(n: int, out: bytearray) -> None:
    while n >= 255:
        out.append(255)
        n -= 255
    out.append(n)


def compress_block(src: bytes, native_library: bool = False) -> bytes:
    """One block (at most 64 KiB) as lz4-java's Java compressor or native library
    compresses it: they differ only in that the native one may also start a match 12
    bytes before the end (the Java one stops at 13)."""
    end = len(src)
    limit = end - 5
    mflimit = end - 12
    search_limit = mflimit + 1 if native_library else mflimit
    out = bytearray()
    s = anchor = 0
    if end >= 13:
        table = [0] * 8192
        s = 1
        while True:
            forward, step, attempts = s, 1, 64
            while True:
                s = forward
                forward += step
                step = attempts >> 6
                attempts += 1
                if forward > search_limit:
                    break
                h = _hash(src, s)
                ref = table[h]
                table[h] = s
                if src[ref:ref + 4] == src[s:s + 4]:
                    break
            if forward > search_limit:
                break
            while ref > 0 and s > anchor and src[ref - 1] == src[s - 1]:
                s -= 1
                ref -= 1
            run = s - anchor
            token = len(out)
            out.append(0)
            if run >= 15:
                out[token] = 0xF0
                _write_length(run - 15, out)
            else:
                out[token] = run << 4
            out += src[anchor:s]
            at_end = False
            while True:
                back = s - ref
                out += bytes((back & 255, back >> 8))
                s += 4
                ref += 4
                n = 0
                while s + n < limit and src[ref + n] == src[s + n]:
                    n += 1
                s += n
                if n >= 15:
                    out[token] |= 15
                    _write_length(n - 15, out)
                else:
                    out[token] |= n
                if s > mflimit:
                    at_end = True
                    break
                table[_hash(src, s - 2)] = s - 2
                h = _hash(src, s)
                ref = table[h]
                table[h] = s
                if src[s:s + 4] != src[ref:ref + 4]:
                    break
                token = len(out)
                out.append(0)  # a match right after the last one: no literals
            anchor = s
            if at_end:
                break
            s += 1
    run = end - anchor
    if run >= 15:
        out.append(0xF0)
        _write_length(run - 15, out)
    else:
        out.append(run << 4)
    out += src[anchor:]
    return bytes(out)


def compress(data: bytes, block_size: int = DEFAULT_BLOCK_SIZE, compressor: str = 'liblz4') -> bytes:
    """compressor: 'java' or 'native' for lz4-java's (see the module comment), 'liblz4'
    for the Python lz4 package."""
    level = _level(block_size)
    out = []
    for start in range(0, len(data), block_size):
        chunk = data[start:start + block_size]
        if compressor == 'liblz4':
            packed = lz4.block.compress(chunk, mode='default', store_size=False)
        elif compressor in ('java', 'native'):
            packed = compress_block(chunk, compressor == 'native')
        else:
            raise ValueError(f'Unknown compressor {compressor!r}')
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
