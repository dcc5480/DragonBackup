"""LZ4 chunks (region-file-compression=lz4, Minecraft 1.20.5+) use lz4-java's LZ4Block framing.
The engine's diffs of them are tested in DiffTest.java; here, the test library's LZ4Block
(tools/mcdata) and whole backups of LZ4 worlds."""
import os
import sqlite3
from pathlib import Path

import pytest
from conftest import cli

from compare_worlds import compare
from mcdata.lz4block import compress, decompress
from mcdata.region import RegionFileWriter
from storeinfo import manifest

FIXTURES = Path(__file__).resolve().parents[1] / 'fixtures' / 'lz4'
PAIRS = sorted(FIXTURES.glob('*.a.bin'))


@pytest.mark.parametrize('size', [0, 1, 1000, 65536, 65537, 300000])
def test_lz4block_roundtrip(size):
    data = os.urandom(size // 2) + bytes(size - size // 2)
    assert decompress(compress(data)) == data


def _body(blob):
    return blob[5:4 + int.from_bytes(blob[:4], 'big')]


def test_test_library_compresses_as_lz4_java():
    """The fixture chunks (from a server) are what lz4-java's Java compressor writes; for the
    region chunks its native library would have written other bytes."""
    native_differs = 0
    for path in sorted(FIXTURES.glob('*.bin')):
        body = _body(path.read_bytes())
        raw = decompress(body)
        assert compress(raw, compressor='java') == body, path.name
        native = compress(raw, compressor='native')
        assert decompress(native) == raw
        native_differs += native != body
    assert native_differs == 2


def _write(world, side, compressor=None):
    writer = RegionFileWriter(world / 'region' / 'r.0.0.mca')
    for i, a in enumerate(PAIRS):
        path = a if side == 'a' else a.with_name(a.name.replace('.a.bin', '.b.bin'))
        blob = path.read_bytes()
        if compressor:
            body = compress(decompress(_body(blob)), compressor=compressor)
            blob = (len(body) + 1).to_bytes(4, 'big') + b'\x04' + body
        writer.add_chunk(i % 32, i // 32, blob, timestamp=1700000000)
    writer.finalize()


def _back_up_and_restore(tmp_path, compressor=None):
    store = tmp_path / 'store'
    for side in 'ab':
        _write(tmp_path / f'world-{side}', side, compressor)
        proc = cli('--store', str(store), 'backup', str(tmp_path / f'world-{side}'), '--no-environment', '--name', 'w')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    stats = manifest(store, 1)['stats']
    assert stats['diff_chunks'] > 0 and 'compressed_differently' not in stats['diff_verify'], stats
    for index, side in enumerate('ab'):
        out = tmp_path / f'restored-{index}'
        assert cli('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(tmp_path / f'world-{side}', out, exact=True)
        assert not problems, f'snapshot {index}: {summary}: {problems[:5]}'
    return store


def test_lz4_worlds_back_up_and_restore(tmp_path):
    _back_up_and_restore(tmp_path)


def test_lz4_from_lz4_javas_native_library_restores_exactly(tmp_path):
    """A client that loads lz4-java's native library writes other bytes than a server for
    some chunks: their diffs record that compressor, and restore the same bytes."""
    store = _back_up_and_restore(tmp_path, 'native')
    conn = sqlite3.connect(store / 'store.db')
    types = {t for t, in conn.execute('SELECT compression FROM chunks WHERE is_diff = 1')}
    conn.close()
    assert 0x104 in types, types
