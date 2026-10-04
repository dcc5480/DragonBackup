"""Full chunk versions are identified by their compressed bytes (store format 3).

New and byte-identical chunks are never decompressed; a chunk recompressed differently
but with the same NBT is still unchanged. Run with both engines.
"""
import os
import sqlite3
import struct
import subprocess
import sys
import zlib

import pytest
import xxhash
from conftest import REPO, corpus_versions

from dragonbackup.region import RegionFile
from dragonbackup.restore_v2 import RegionFileWriter
from test_end_to_end import write_world


def _python_cli(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    return subprocess.run([sys.executable, '-m', 'dragonbackup', '-q', *args], env=env, capture_output=True, text=True)


def _java_cli(*args):
    from java_parity import java_command, java_env
    return subprocess.run([*java_command(), '-q', *args], env=java_env(), capture_output=True, text=True)


def _engines():
    from java_parity import CLI_JAR
    return ['python', pytest.param('java', marks=pytest.mark.skipif(not CLI_JAR.exists(), reason='Java CLI not built'))]


def _cli(engine):
    return _python_cli if engine == 'python' else _java_cli


def _backup(cli, store, world):
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr


def _rows(store):
    conn = sqlite3.connect(store / 'store.db')
    try:
        return conn.execute('SELECT version, is_diff, data, content_hash, blob_hash FROM chunks').fetchall()
    finally:
        conn.close()


def _rewrite_region(path, transform):
    """Rewrites every chunk of a region file through transform(blob) -> blob."""
    region = RegionFile(path)
    chunks = [(x, z, transform(chunk.get_raw_blob())) for x, z, chunk in region.iter_chunks()]
    writer = RegionFileWriter(path)
    for x, z, blob in chunks:
        writer.add_chunk(x, z, blob, timestamp=1700000000)
    writer.finalize()


def _recompress(blob, level):
    if blob[4] != 2:
        return blob
    body = zlib.compress(zlib.decompress(blob[5:]), level)
    return struct.pack('>I', len(body) + 1) + blob[4:5] + body


@pytest.mark.parametrize('engine', _engines())
def test_full_versions_carry_blob_hash_and_diffs_content_hash(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    version = '26.3'  # its pairs change more than LastUpdate/InhabitedTime (older ones only those)
    write_world(world, version, 'a')
    _backup(cli, store, world)
    write_world(world, version, 'b')
    _backup(cli, store, world)

    rows = _rows(store)
    full = [r for r in rows if not r[1]]
    diffs = [r for r in rows if r[1]]
    assert full and diffs
    for _, _, data, content_hash, blob_hash in full:
        assert content_hash is None
        assert blob_hash == xxhash.xxh3_64(data).digest()
    for _, _, _, content_hash, blob_hash in diffs:
        assert content_hash is not None and len(content_hash) == 8
        assert blob_hash is None
    conn = sqlite3.connect(store / 'store.db')
    assert conn.execute("SELECT value FROM store_meta WHERE key = 'format_version'").fetchone()[0] == '5'
    conn.close()
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0


@pytest.mark.parametrize('engine', _engines())
def test_recompressed_chunks_with_same_nbt_are_unchanged(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, corpus_versions()[-1], 'a')
    _backup(cli, store, world)
    changed = []

    def recompress(blob):
        out = _recompress(blob, 1)
        changed.append(out != blob)
        return out

    for region in (world / 'region').glob('*.mca'):
        if region.stat().st_size:
            _rewrite_region(region, recompress)
    assert sum(changed) > 10, 'the test needs chunks whose compressed bytes change'
    _backup(cli, store, world)

    assert [r for r in _rows(store) if r[0] == 1] == [], 'recompressed chunks must not be stored again'
    proc = cli('--store', str(store), 'validate', '1', str(world))
    assert proc.returncode == 0, proc.stdout + proc.stderr


@pytest.mark.parametrize('engine', _engines())
def test_undecompressable_chunk_is_stored_and_recognised_by_its_bytes(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    garbage = struct.pack('>I', 41) + b'\x02' + bytes(range(40))  # zlib type, not a zlib stream
    writer = RegionFileWriter(world / 'region' / 'r.0.0.mca')
    writer.add_chunk(0, 0, garbage, timestamp=1700000000)
    writer.finalize()
    _backup(cli, store, world)
    _backup(cli, store, world)
    rows = _rows(store)
    assert len(rows) == 1 and rows[0][2] == garbage
    out = tmp_path / 'restored'
    assert cli('--store', str(store), 'restore', '1', str(out)).returncode == 0
    assert RegionFile(out / 'region' / 'r.0.0.mca').get_chunk(0, 0).get_raw_blob() == garbage


@pytest.mark.parametrize('engine', _engines())
def test_deep_verify_detects_a_changed_byte_in_a_full_version(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, corpus_versions()[0], 'a')
    _backup(cli, store, world)
    conn = sqlite3.connect(store / 'store.db')
    rowid, data = conn.execute('SELECT rowid, data FROM chunks WHERE is_diff = 0 LIMIT 1').fetchone()
    data = bytearray(data)
    data[len(data) // 2] ^= 0x10
    conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?', (bytes(data), rowid))
    conn.commit()
    conn.close()
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode != 0


@pytest.mark.parametrize('engine', _engines())
def test_store_from_a_newer_format_is_refused(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, corpus_versions()[0], 'a')
    _backup(cli, store, world)
    conn = sqlite3.connect(store / 'store.db')
    conn.execute("UPDATE store_meta SET value = '99' WHERE key = 'format_version'")
    conn.commit()
    conn.close()
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode != 0
    assert 'newer version' in proc.stdout + proc.stderr
