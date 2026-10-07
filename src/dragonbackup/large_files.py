"""Files of THRESHOLD bytes or more (store format 6) are never held in memory whole.

They are read and stored as parts of PART_SIZE bytes (the last one shorter) in the store's
file_parts table, each under a 16-byte key (its XXH3-64 then its XXH64, big-endian), so a
part that is already stored is not stored again. The file's row holds the parts' keys in
order (files.parts = 1), and its content hash is the XXH3-64 of those keys. NBT diffs are
not made for them. Same layout as the Java engine (LargeFiles.java).
"""
from __future__ import annotations

from pathlib import Path
from typing import Callable, Iterator, Optional

import xxhash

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
        data = files.get_part(k)
        if data is None:
            raise ValueError(f"{key}: part {index} is missing from the store")
        if part_key(data) != k:
            raise ValueError(f"{key}: part {index} does not match its key (damaged)")
        yield data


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
