"""The built-in diff dictionary (store format 3): every new diff is compressed with it,
both engines ship the same file, format 2 diffs stay readable, and damaged diffs are
reported with the chunk and versions involved."""
import hashlib
import shutil
import sqlite3
import zipfile
import zlib

import msgpack
import pytest
from conftest import CORPUS

from compare_worlds import compare
from mcbackup.chunk_diff import (CURRENT_DIFF_DICTIONARY, decode_diff_payload, deserialize_diff, diff_dictionary,
                                 encode_diff_payload, serialize_diff, uses_diff_dictionary)
from mcbackup.restore_v2 import RegionFileWriter
from test_chunk_hashes import _cli, _engines

# Shipped dictionaries never change (stored diffs name the one they use).
DICTIONARY_SHA256 = {1: '0bc93fe98b6325d2d434106d2c567d7c67e8b0c009973740d85c1424ff7e44ea'}


def write_pairs_world(root, side):
    """Every corpus chunk pair (all versions, one region each), on side 'a' or 'b'."""
    if root.exists():
        shutil.rmtree(root)
    for i, version_dir in enumerate(sorted(p for p in CORPUS.iterdir() if (p / 'pairs').is_dir())):
        writer = RegionFileWriter(root / 'region' / f'r.{i}.0.mca')
        for j, path in enumerate(sorted((version_dir / 'pairs').glob(f'*.{side}.bin'))):
            writer.add_chunk(j % 32, j // 32, path.read_bytes(), timestamp=1700000000)
        writer.finalize()


SIDES = 'abab'


def _backup_series(cli, store, world):
    for side in SIDES:
        write_pairs_world(world, side)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr


def _diff_rows(store):
    conn = sqlite3.connect(store / 'store.db')
    try:
        return conn.execute('SELECT rowid, version, data FROM chunks WHERE is_diff = 1').fetchall()
    finally:
        conn.close()


def _restores_exactly(cli, store, tmp_path, label):
    for index, side in enumerate(SIDES):
        expected, out = tmp_path / f'expected-{label}-{index}', tmp_path / f'restored-{label}-{index}'
        write_pairs_world(expected, side)
        proc = cli('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(expected, out)
        assert not problems, f'snapshot {index}: {summary}: {problems[:5]}'


def test_shipped_dictionaries_are_unchanged():
    for dict_id, digest in DICTIONARY_SHA256.items():
        assert hashlib.sha256(diff_dictionary(dict_id)).hexdigest() == digest, \
            f'diff dictionary {dict_id} changed: stored diffs would no longer decompress. Add a new id instead.'
    assert CURRENT_DIFF_DICTIONARY in DICTIONARY_SHA256


def test_java_engine_ships_the_same_dictionaries():
    from java_parity import CLI_JAR
    if not CLI_JAR.exists():
        pytest.skip('Java CLI not built')
    with zipfile.ZipFile(CLI_JAR) as jar:
        for dict_id in DICTIONARY_SHA256:
            assert jar.read(f'mcbackup/diff-dictionary-{dict_id}.bin') == diff_dictionary(dict_id)


@pytest.mark.parametrize('engine', _engines())
def test_new_diffs_use_the_built_in_dictionary(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(cli, store, world)
    rows = _diff_rows(store)
    assert rows
    for _, version, data in rows:
        data = bytes(data)
        assert data[:2] == bytes([1, CURRENT_DIFF_DICTIONARY])
        base = msgpack.unpackb(decode_diff_payload(data), raw=False, strict_map_key=False, ext_hook=msgpack.ExtType)['base']
        assert base.startswith(':') and int(base[1:]) < version, 'the base is named by version only'
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    _restores_exactly(cli, store, tmp_path, engine)


def test_engines_write_the_same_diffs_and_read_each_others_stores(tmp_path):
    from java_parity import CLI_JAR, compare_stores
    if not CLI_JAR.exists():
        pytest.skip('Java CLI not built')
    stores = {e: tmp_path / f'store-{e}' for e in ('python', 'java')}
    for engine, store in stores.items():
        _backup_series(_cli(engine), store, tmp_path / 'world')
    assert compare_stores(stores['python'], stores['java'], range(len(SIDES))) == []
    _restores_exactly(_cli('python'), stores['java'], tmp_path, 'python-reads-java')
    _restores_exactly(_cli('java'), stores['python'], tmp_path, 'java-reads-python')


@pytest.mark.parametrize('engine', _engines())
def test_format_2_diffs_stay_readable(tmp_path, engine):
    """Diffs as format 2 stored them (plain zlib, base named with its region and chunk)."""
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(_cli('python'), store, world)
    conn = sqlite3.connect(store / 'store.db')
    for rowid, _, data in _diff_rows(store):
        obj = msgpack.unpackb(decode_diff_payload(bytes(data)), raw=False, strict_map_key=False, ext_hook=msgpack.ExtType)
        obj['base'] = 'region/r.0.0.mca:1,2' + obj['base']
        conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?', (zlib.compress(msgpack.packb(obj, use_bin_type=True)), rowid))
    conn.commit()
    conn.close()
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    _restores_exactly(cli, store, tmp_path, 'format2')


def test_codec_round_trip():
    msg = b'\x82\xa4base\xa2:3\xa3ops\x91\x83\xa1p\xaaLastUpdate\xa1o\xa3set\xa1v\xc7\x01\x04\x05'
    stored = encode_diff_payload(msg)
    assert uses_diff_dictionary(stored) and decode_diff_payload(stored) == msg
    assert len(stored) < len(zlib.compress(msg, 6)) / 2, 'the dictionary knows the common keys and paths'
    assert decode_diff_payload(zlib.compress(msg)) == msg
    with pytest.raises(ValueError, match='dictionary 99'):
        decode_diff_payload(bytes([1, 99]) + stored[2:])


@pytest.mark.parametrize('engine', _engines())
def test_restore_rejects_a_diff_that_no_longer_matches_its_hash(tmp_path, engine):
    """A diff altered so that it still decodes (raw deflate has no checksum) must not be
    restored silently: the rebuilt chunk is checked against its recorded content hash, and
    the error names the chunk and the stored versions it was rebuilt from."""
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(cli, store, world)
    conn = sqlite3.connect(store / 'store.db')
    rowid, data, path, cx, cz = conn.execute(
        'SELECT c.rowid, c.data, r.path, c.cx, c.cz FROM chunks c JOIN regions r ON r.region_id = c.region_id '
        'WHERE c.is_diff = 1 AND c.version = 3 LIMIT 1').fetchone()
    diff = deserialize_diff(bytes(data))
    assert diff.operations
    diff.operations, diff.serialized = [], None
    conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?', (serialize_diff(diff), rowid))
    conn.commit()
    conn.close()
    proc = cli('--store', str(store), 'restore', '3', str(tmp_path / 'restored'))
    assert proc.returncode != 0, proc.stdout + proc.stderr
    output = proc.stdout + proc.stderr
    assert f'{path}:{cx},{cz} v3' in output and 'rebuilt from full v' in output, output[-2000:]
    proc = cli('--store', str(store), 'verify', '3', '--deep')
    assert proc.returncode != 0
    if engine == 'java':
        assert f'{path}:{cx},{cz} v3' in proc.stdout + proc.stderr
