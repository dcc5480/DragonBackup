"""Files of THRESHOLD bytes or more (store format 6) are never held in memory whole.

They are read and stored as parts of PART_SIZE bytes (the last one shorter) in the store's
file_parts table, each under a 16-byte key (its XXH3-64 then its XXH64, big-endian), so a
part that is already stored is not stored again. The file's row holds the parts' keys in
order (files.parts = 1), and its content hash is the XXH3-64 of those keys. NBT diffs are
not made for them. Same layout as the Java engine (LargeFiles.java).

From store format 8, parts are kept compressed (file_parts.encoding) unless the file's
first bytes show an already compressed format, until a part does not compress by 10%. A
large file that only grew since its previous version, itself a large file's, by at most
PART_SIZE bytes (a log) is stored as an append diff instead (file_encoding.py); its
content hash is still that of its parts' keys. The base's recorded hash is checked
against the keys of the file's first base-size bytes, so the base is not read.
"""
from __future__ import annotations

from pathlib import Path
from typing import Callable, Iterator, List, Optional, Tuple

import xxhash

from .file_encoding import already_compressed

THRESHOLD = 64 << 20
PART_SIZE = 8 << 20
KEY_SIZE = 16


def is_large(size: int) -> bool:
    return size >= THRESHOLD


def part_key(data: bytes) -> bytes:
    return xxhash.xxh3_64(data).digest() + xxhash.xxh64(data).digest()


def content_hash(keys: bytes) -> bytes:
    """The content hash of a file stored in parts: the XXH3-64 of the parts' keys."""
    return xxhash.xxh3_64(keys).digest()


def read_parts(path: Path, consumer: Optional[Callable[[bytes, bytes], None]] = None) -> bytes:
    """Reads a file part by part (to consumer(key, data), if given); returns the parts' keys."""
    keys = bytearray()
    with open(path, 'rb') as handle:
        while True:
            data = handle.read(PART_SIZE)
            if not data:
                break
            key = part_key(data)
            keys += key
            if consumer is not None:
                consumer(key, data)
            if len(data) < PART_SIZE:
                break
    return bytes(keys)


def file_hash(path: Path) -> bytes:
    """The content hash recorded for a file on disk: by its parts if large, else of its bytes."""
    if is_large(path.stat().st_size):
        return content_hash(read_parts(path))
    return xxhash.xxh3_64(path.read_bytes()).digest()


def iter_stored(files, key: str, keys: bytes) -> Iterator[bytes]:
    """The stored bytes of a file kept in parts (files: the store's FileStore), part by part,
    each checked against its key."""
    for index in range(len(keys) // KEY_SIZE):
        k = keys[index * KEY_SIZE:(index + 1) * KEY_SIZE]
        try:
            data = files.get_part(k)
        except Exception as e:
            raise ValueError(f"{key}: part {index} cannot be read (damaged): {e}") from e
        if data is None:
            raise ValueError(f"{key}: part {index} is missing from the store")
        if part_key(data) != k:
            raise ValueError(f"{key}: part {index} does not match its key (damaged)")
        yield data


class PartWriter:
    """Stores a large file's parts, given in order, unless already stored: compressed unless
    its first part shows an already compressed format, until a part does not compress."""

    def __init__(self, files):
        self.files = files
        self.compress: Optional[bool] = None

    def put(self, key: bytes, data: bytes) -> None:
        if self.compress is None:
            self.compress = not already_compressed(data)
        if self.files.put_part(key, data, self.compress) is False:
            self.compress = False

    def first(self, data: bytes) -> None:
        """Decides from the file's first part, when that is not the first one put."""
        if self.compress is None:
            self.compress = not already_compressed(data)


class Scan:
    """A large file read for a backup (scan): its parts' keys, and for a possible append diff
    the content hash of its first base_size bytes and the bytes after them."""

    def __init__(self, path: Path, keys: bytes, prefix_hash: Optional[bytes], missing: List[Tuple[int, bytes]],
                 held: List[Tuple[bytes, bytes]], skip: int, writer: PartWriter):
        self.keys = keys
        self.prefix_hash = prefix_hash
        self._path = path
        self._missing = missing
        self._held = held
        self._skip = skip
        self._writer = writer

    def appended(self) -> bytes:
        return b''.join(data for _, data in self._held)[self._skip:]

    def store_held(self) -> None:
        """Stores the parts held back for a possible append diff, when none is made: those
        before it not stored yet (read again), then the held ones, in order."""
        if self._missing:
            with open(self._path, 'rb') as handle:
                for index, key in self._missing:
                    handle.seek(index * PART_SIZE)
                    self._writer.put(key, handle.read(PART_SIZE))
        for key, data in self._held:
            self._writer.put(key, data)
        self._missing, self._held = [], []


def scan(files, path: Path, base_size: Optional[int] = None) -> Scan:
    """Reads a large file part by part and stores its parts (PartWriter). With base_size, an
    append diff against a version of that length is possible, and nothing is stored yet:
    the parts from the one holding byte base_size on (at most two, as the file is at most
    PART_SIZE bytes longer) are held back, those before it not stored yet are noted (they
    are in the base, which may itself be an append diff, but not among the stored parts),
    and the content hash of the first base_size bytes is computed. A file in an already
    compressed format gets no append diff."""
    writer = PartWriter(files)
    keys = bytearray()
    missing: List[Tuple[int, bytes]] = []
    held: List[Tuple[bytes, bytes]] = []
    hold_from = None if base_size is None else base_size // PART_SIZE
    prefix_hash = None
    index = 0
    with open(path, 'rb') as handle:
        while True:
            data = handle.read(PART_SIZE)
            if not data:
                break
            key = part_key(data)
            keys += key
            if index == 0:
                writer.first(data)
                if already_compressed(data):
                    hold_from = None
            if hold_from is not None and index >= hold_from:
                if index == hold_from:
                    cut = base_size - index * PART_SIZE
                    prefix_hash = content_hash(bytes(keys[:-KEY_SIZE]) + (part_key(data[:cut]) if cut else b''))
                held.append((key, data))
            elif hold_from is not None:
                if not files.has_part(key):
                    missing.append((index, key))
            else:
                writer.put(key, data)
            index += 1
            if len(data) < PART_SIZE:
                break
    skip = 0 if hold_from is None else base_size - hold_from * PART_SIZE
    return Scan(path, bytes(keys), prefix_hash, missing, held, skip, writer)


class PartHasher:
    """The parts' keys of a large file's bytes given piece by piece (content_hash of them is
    its recorded hash), without holding a part."""

    def __init__(self):
        self.keys = bytearray()
        self._new_part()

    def _new_part(self):
        self._xxh3, self._xxh64, self._length = xxhash.xxh3_64(), xxhash.xxh64(), 0

    def update(self, data: bytes) -> None:
        view = memoryview(data)
        while len(view):
            take = min(len(view), PART_SIZE - self._length)
            self._xxh3.update(view[:take])
            self._xxh64.update(view[:take])
            self._length += take
            view = view[take:]
            if self._length == PART_SIZE:
                self.keys += self._xxh3.digest() + self._xxh64.digest()
                self._new_part()

    def finish(self) -> bytes:
        if self._length:
            self.keys += self._xxh3.digest() + self._xxh64.digest()
            self._new_part()
        return bytes(self.keys)


def same_as_file(parts: Iterator[bytes], path: Path) -> bool:
    """Whether stored parts hold exactly the bytes of the file at path."""
    with open(path, 'rb') as handle:
        for data in parts:
            if handle.read(len(data)) != data:
                return False
        return handle.read(1) == b''


def stored_or_part_keys(files, key: str, version: int) -> Optional[bytes]:
    """For a deep verify: a stored file's bytes, or for a large file its parts' keys once
    every part has been checked against its key (the recorded hash is of the keys)."""
    data = files.get(key, version)
    if data is not None and files.is_parts(key, version):
        for _ in iter_stored(files, key, data):
            pass
    return data
