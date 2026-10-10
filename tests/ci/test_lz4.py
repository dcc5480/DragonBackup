"""LZ4 chunks (region-file-compression=lz4, Minecraft 1.20.5+) use lz4-java's LZ4Block framing.
The engine's diffs of them are tested in DiffTest.java; here, the test library's LZ4Block
(tools/mcdata) and whole backups of LZ4 worlds."""
import os
from pathlib import Path

import pytest
from conftest import cli

from compare_worlds import compare
from mcdata.lz4block import compress, decompress
from mcdata.region import RegionFileWriter

FIXTURES = Path(__file__).resolve().parents[1] / 'fixtures' / 'lz4'
PAIRS = sorted(FIXTURES.glob('*.a.bin'))


@pytest.mark.parametrize('size', [0, 1, 1000, 65536, 65537, 300000])
def test_lz4block_roundtrip(size):
    data = os.urandom(size // 2) + bytes(size - size // 2)
    assert decompress(compress(data)) == data


def _write(world, side):
    writer = RegionFileWriter(world / 'region' / 'r.0.0.mca')
    for i, a in enumerate(PAIRS):
        path = a if side == 'a' else a.with_name(a.name.replace('.a.bin', '.b.bin'))
        writer.add_chunk(i % 32, i // 32, path.read_bytes(), timestamp=1700000000)
    writer.finalize()


def test_lz4_worlds_back_up_and_restore(tmp_path):
    store = tmp_path / 'store'
    for side in 'ab':
        _write(tmp_path / f'world-{side}', side)
        proc = cli('--store', str(store), 'backup', str(tmp_path / f'world-{side}'), '--no-environment', '--name', 'w')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, side in enumerate('ab'):
        out = tmp_path / f'restored-{index}'
        assert cli('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        # lz4-java's compressor differs from the C library: compare the chunks' NBT.
        problems, summary = compare(tmp_path / f'world-{side}', out)
        assert not problems, f'snapshot {index}: {summary}: {problems[:5]}'
