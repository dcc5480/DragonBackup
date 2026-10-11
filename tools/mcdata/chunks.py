"""Chunk blobs as region files hold them (length, compression type, data) and block palettes."""
import gzip
import struct
import zlib
from typing import List, Optional

from .lz4block import compress as lz4block_compress, decompress as lz4block_decompress
from .nbt import java_gzip

# First data version (20w17a, 1.16) whose block-state storage never splits an entry across
# two longs. Earlier palettes pack entries continuously across long boundaries.
PADDED_PACKING_DATA_VERSION = 2529


def decompress_chunk_blob(blob: bytes) -> Optional[bytes]:
    """The raw NBT of a chunk blob, or None if it cannot be read."""
    if len(blob) < 5:
        return None
    length = struct.unpack('>I', blob[:4])[0]
    kind, data = blob[4], blob[5:4 + length]
    try:
        if kind == 1:
            return gzip.decompress(data)
        if kind == 2:
            return zlib.decompress(data)
        if kind == 3:
            return data
        if kind == 4:
            return lz4block_decompress(data)
    except Exception:
        return None
    return None


def compress_chunk_payload(raw: bytes, compression_type: int) -> Optional[bytes]:
    """A chunk blob the way Minecraft writes it (zlib level 6 is Java's Deflater default and
    reproduces Minecraft's bytes; LZ4 uses lz4-java's LZ4Block framing), or None for other
    (custom) types."""
    if compression_type == 2:
        data = zlib.compress(raw, 6)
    elif compression_type == 1:
        data = java_gzip(raw)
    elif compression_type == 3:
        data = raw
    elif compression_type == 4:
        data = lz4block_compress(raw)
    else:
        return None
    return struct.pack('>I', len(data) + 1) + bytes((compression_type,)) + data


# Python's zlib is zlib-ng on some systems (3.14 on Windows): it deflates to other bytes than
# Java's zlib, so the engine stores such chunks whole instead of as diffs (it restores them
# by compressing again).
ZLIB_NG = 'ng' in zlib.ZLIB_RUNTIME_VERSION


def engine_reproducible_chunk(raw: bytes, compression_type: int = 2) -> Optional[bytes]:
    """A chunk blob the engine can rebuild byte for byte: compression_type, or uncompressed
    (type 3) where zlib types would come out of zlib-ng."""
    return compress_chunk_payload(raw, 3 if ZLIB_NG and compression_type in (1, 2) else compression_type)


def uses_padded_packing(chunk) -> bool:
    """Whether section-level BlockStates use padded packing (1.16-1.17). The 1.18+
    block_states and biomes compounds are always padded."""
    try:
        return int(chunk.get('DataVersion')) >= PADDED_PACKING_DATA_VERSION
    except (AttributeError, TypeError, ValueError):
        return False


def decode_palette_indices(data, bits: int, count: int, padded: bool = False) -> List[int]:
    """Palette indices from a packed long array: padded (1.16+, no entry spans two longs)
    or continuous (1.13-1.15)."""
    longs = [v & 0xFFFFFFFFFFFFFFFF for v in (data.data if hasattr(data, 'data') else data or [])]
    if not longs or bits <= 0 or count <= 0:
        return []
    mask = (1 << bits) - 1
    out = []
    if padded:
        per_long = max(1, 64 // bits)
        for value in longs:
            for i in range(per_long):
                out.append((value >> (i * bits)) & mask)
        return out[:count]
    for i in range(min(count, len(longs) * 64 // bits)):
        pos = i * bits
        index, offset = pos >> 6, pos & 63
        value = longs[index] >> offset
        if offset + bits > 64 and index + 1 < len(longs):
            value |= longs[index + 1] << (64 - offset)
        out.append(value & mask)
    return out
