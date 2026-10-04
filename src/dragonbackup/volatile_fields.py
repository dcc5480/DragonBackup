"""Chunk fields that change every time a chunk is saved (store format 5).

LastUpdate (the game time of the save) and InhabitedTime (how long players have been
near) change whenever Minecraft saves a chunk, even if nothing else in it changed. Such
a re-saved chunk keeps referring to its stored version; the two values go into one
small row per region and snapshot (table chunk_volatile), and the region's manifest
entry maps the chunk to that row: "_vol": {"x,z": snapshot}. A restore writes the values
back into the rebuilt chunk. Both fields are fixed-width longs, so the result is the
chunk exactly as it was saved.

The fields are read from the chunk's top-level compound, or from its "Level" compound
when it has one (chunks before 1.18). Row layout: a format byte (1), the entry count, then
per entry (chunk index ascending) the index delta, a flags byte (1: LastUpdate,
2: InhabitedTime), LastUpdate as a signed delta from the previous entry's, and
InhabitedTime; all varints (signed ones zigzag-encoded), then the xxh3-64 of everything
before. The Java engine (core/.../snapshot/VolatileFields.java) writes the same bytes.
"""
from __future__ import annotations

import struct
from typing import Dict, List, Optional, Tuple

import xxhash

FIELDS = ('LastUpdate', 'InhabitedTime')
_FLAGS = {'LastUpdate': 1, 'InhabitedTime': 2}
_ROW_FORMAT = 1
_MASK64 = (1 << 64) - 1

_FIXED = {1: 1, 2: 2, 3: 4, 4: 8, 5: 4, 6: 8}


class Located:
    """Where the volatile fields are in a chunk's uncompressed NBT."""

    __slots__ = ('prefix', 'offsets', 'values')

    def __init__(self, prefix: str, offsets: Dict[str, int], values: Dict[str, int]):
        self.prefix = prefix      # '' (1.18+) or 'Level.' (older chunks): the fields' diff path prefix
        self.offsets = offsets    # field -> offset of its 8-byte payload
        self.values = values      # field -> value


def _skip(buf: bytes, pos: int, tag: int) -> int:
    """Position after a payload of the given tag type."""
    size = _FIXED.get(tag)
    if size is not None:
        return pos + size
    if tag == 7:
        return pos + 4 + max(0, struct.unpack_from('>i', buf, pos)[0])
    if tag == 8:
        return pos + 2 + struct.unpack_from('>H', buf, pos)[0]
    if tag == 11:
        return pos + 4 + 4 * max(0, struct.unpack_from('>i', buf, pos)[0])
    if tag == 12:
        return pos + 4 + 8 * max(0, struct.unpack_from('>i', buf, pos)[0])
    if tag == 9:
        item = buf[pos]
        count = max(0, struct.unpack_from('>i', buf, pos + 1)[0])
        pos += 5
        size = _FIXED.get(item)
        if size is not None:
            return pos + size * count
        for _ in range(count):
            pos = _skip(buf, pos, item)
        return pos
    if tag == 10:
        while True:
            item = buf[pos]
            if item == 0:
                return pos + 1
            pos += 3 + struct.unpack_from('>H', buf, pos + 1)[0]
            pos = _skip(buf, pos, item)
    raise ValueError(f'Unknown NBT tag type {tag}')


def _compound_fields(buf: bytes, pos: int, want_level: bool):
    """Scan one compound's entries: (long fields of interest, offset of a "Level" compound)."""
    offsets: Dict[str, int] = {}
    level = None
    while True:
        tag = buf[pos]
        if tag == 0:
            return offsets, level
        name_len = struct.unpack_from('>H', buf, pos + 1)[0]
        name = buf[pos + 3:pos + 3 + name_len]
        pos += 3 + name_len
        if tag == 4 and name in (b'LastUpdate', b'InhabitedTime'):
            offsets.setdefault(name.decode(), pos)
        elif tag == 10 and want_level and name == b'Level' and level is None:
            level = pos
        pos = _skip(buf, pos, tag)


def locate(raw: Optional[bytes]) -> Optional[Located]:
    """The volatile fields of a chunk's uncompressed NBT; None if it has neither (entity and
    POI chunks) or is not a compound."""
    try:
        if not raw or raw[0] != 10:
            return None
        pos = 3 + struct.unpack_from('>H', raw, 1)[0]
        offsets, level = _compound_fields(raw, pos, True)
        prefix = ''
        if level is not None:
            offsets, _ = _compound_fields(raw, level, False)
            prefix = 'Level.'
    except (IndexError, struct.error, ValueError):
        return None
    if not offsets:
        return None
    values = {f: struct.unpack_from('>q', raw, off)[0] for f, off in offsets.items()}
    return Located(prefix, offsets, values)


def patch(raw: bytes, located: Located, values: Dict[str, int]) -> bytes:
    """raw with the located fields set to values (which must name exactly those fields)."""
    if set(values) != set(located.offsets):
        raise ValueError(f'volatile fields {sorted(values)} do not match the chunk\'s {sorted(located.offsets)}')
    out = bytearray(raw)
    for field, value in values.items():
        struct.pack_into('>q', out, located.offsets[field], value)
    return bytes(out)


# ---------------------------------------------------------------------------
# Rows
# ---------------------------------------------------------------------------

def _varint(out: bytearray, n: int) -> None:
    n &= _MASK64
    while n >= 0x80:
        out.append((n & 0x7F) | 0x80)
        n >>= 7
    out.append(n)


def _signed(n: int) -> int:
    n &= _MASK64
    return n - (1 << 64) if n >= 1 << 63 else n


def _zigzag(n: int) -> int:
    n = _signed(n)
    return ((n << 1) ^ (n >> 63)) & _MASK64


def _read_varint(data: bytes, pos: int) -> Tuple[int, int]:
    result = shift = 0
    while True:
        if shift > 63:
            raise ValueError('varint too long')
        byte = data[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if byte < 0x80:
            return result & _MASK64, pos
        shift += 7


def _unzigzag(n: int) -> int:
    return _signed((n >> 1) ^ -(n & 1))


def encode_row(entries: Dict[int, Dict[str, int]]) -> bytes:
    """{chunk index (x + 32 z): {field: value}} as a stored row."""
    out = bytearray((_ROW_FORMAT,))
    _varint(out, len(entries))
    prev_index = 0
    prev_last_update = 0
    for index in sorted(entries):
        values = entries[index]
        _varint(out, index - prev_index)
        prev_index = index
        flags = 0
        for field in values:
            flags |= _FLAGS[field]
        out.append(flags)
        if 'LastUpdate' in values:
            _varint(out, _zigzag(values['LastUpdate'] - prev_last_update))
            prev_last_update = values['LastUpdate']
        if 'InhabitedTime' in values:
            _varint(out, _zigzag(values['InhabitedTime']))
    out += xxhash.xxh3_64(bytes(out)).digest()
    return bytes(out)


def decode_row(data: bytes) -> Dict[int, Dict[str, int]]:
    """A stored row back as {chunk index: {field: value}}; ValueError if it is damaged."""
    if len(data) < 10 or xxhash.xxh3_64(data[:-8]).digest() != data[-8:]:
        raise ValueError('saved LastUpdate/InhabitedTime row is damaged (checksum mismatch)')
    body = data[:-8]
    if body[0] != _ROW_FORMAT:
        raise ValueError(f'unknown format of a saved LastUpdate/InhabitedTime row: {body[0]}')
    try:
        count, pos = _read_varint(body, 1)
        entries: Dict[int, Dict[str, int]] = {}
        index = 0
        last_update = 0
        for _ in range(count):
            delta, pos = _read_varint(body, pos)
            index += delta
            flags = body[pos]
            pos += 1
            values: Dict[str, int] = {}
            if flags & 1:
                d, pos = _read_varint(body, pos)
                last_update = _signed(last_update + _unzigzag(d))
                values['LastUpdate'] = last_update
            if flags & 2:
                v, pos = _read_varint(body, pos)
                values['InhabitedTime'] = _unzigzag(v)
            entries[index] = values
    except IndexError as e:
        raise ValueError('saved LastUpdate/InhabitedTime row is truncated') from e
    if pos != len(body):
        raise ValueError('saved LastUpdate/InhabitedTime row has trailing bytes')
    return entries


def chunk_index(coord: str) -> int:
    x, z = map(int, coord.split(','))
    return (x & 31) + (z & 31) * 32


# ---------------------------------------------------------------------------
# Values of a stored version
# ---------------------------------------------------------------------------

def stored_values(store, region_key: str, x: int, z: int, version: int,
                  prefix: str) -> Optional[Tuple[Dict[str, int], Optional[bytes]]]:
    """The volatile fields of a stored chunk version without rebuilding it: diffs that set
    them carry the values; otherwise the full version they start from has them.

    Returns ({field: value}, the full version's uncompressed NBT if the version is itself
    full, else None), or None when the diffs do not say (they replaced a parent compound).
    """
    from .chunk_diff import DiffOperation, deserialize_diff
    from .hashing import decompress_chunk_blob

    found: Dict[str, int] = {}
    absent = set()
    current = version
    visited = set()
    while True:
        if current in visited:
            return None
        visited.add(current)
        data = store.chunks.get(region_key, x, z, current)
        if data is None:
            return None
        if not store.chunks.is_diff(region_key, x, z, current):
            raw = decompress_chunk_blob(data)
            located = locate(raw)
            for field in FIELDS:
                if field not in found and field not in absent and located is not None \
                        and located.prefix == prefix and field in located.values:
                    found[field] = located.values[field]
            return found, (raw if current == version else None)
        diff = deserialize_diff(data)
        for field in FIELDS:
            if field in found or field in absent:
                continue
            target = prefix + field
            for path, op, value in reversed(diff.operations):
                if path == target and op in (DiffOperation.SET, DiffOperation.REPLACE):
                    found[field] = int(value)
                    break
                if path == target and op == DiffOperation.DELETE:
                    absent.add(field)
                    break
                if op in (DiffOperation.SET, DiffOperation.REPLACE, DiffOperation.DELETE) \
                        and (path == '' or target.startswith(path + '.')):
                    return None
        if len(found) + len(absent) == len(FIELDS):
            return found, None
        base = None
        if isinstance(diff.base_hash, str) and ':' in diff.base_hash:
            try:
                base = int(diff.base_hash.rsplit(':', 1)[1])
            except ValueError:
                base = None
        if base is None:
            base = store.chunks.get_previous_version(region_key, x, z, current)
        if base is None:
            return None
        current = base
