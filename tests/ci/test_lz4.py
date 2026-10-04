"""LZ4 chunks (region-file-compression=lz4, Minecraft 1.20.5+) use lz4-java's LZ4Block framing."""
import os
from pathlib import Path

import pytest

from dragonbackup.chunk_diff import apply_chunk_diff, compute_chunk_diff, deserialize_diff
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.lz4block import compress, decompress

FIXTURES = Path(__file__).resolve().parents[1] / 'fixtures' / 'lz4'
PAIRS = sorted(FIXTURES.glob('*.a.bin'))


@pytest.mark.parametrize('size', [0, 1, 1000, 65536, 65537, 300000])
def test_lz4block_roundtrip(size):
    data = os.urandom(size // 2) + bytes(size - size // 2)
    assert decompress(compress(data)) == data


@pytest.mark.parametrize('a', PAIRS, ids=[p.name for p in PAIRS])
def test_real_lz4_chunks_decode_and_diff_exactly(a):
    old, new = a.read_bytes(), a.with_name(a.name.replace('.a.bin', '.b.bin')).read_bytes()
    assert old[4] == 4 and new[4] == 4
    diff = compute_chunk_diff(old, new, 'r:0,0:0')
    assert diff is not None
    rebuilt = apply_chunk_diff(old, deserialize_diff(diff.serialized))
    # lz4-java's compressor differs from the C library, so compare the NBT payload.
    assert decompress_chunk_blob(rebuilt) == decompress_chunk_blob(new)
