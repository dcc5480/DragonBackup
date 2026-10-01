"""Diff dictionaries (store format 3): built from a store's own diffs, then used for
later diffs. Both engines must build the same dictionary, read each other's stores and
restore every snapshot exactly."""
import shutil
import sqlite3
import zlib

import pytest
from conftest import CORPUS

from compare_worlds import compare
from mcbackup.chunk_diff import DiffDictionaries
from mcbackup.restore_v2 import RegionFileWriter
from test_chunk_hashes import _cli, _engines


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


def _dictionary_rows(store):
    conn = sqlite3.connect(store / 'store.db')
    try:
        return conn.execute('SELECT dict_id, data, created_version FROM diff_dictionaries').fetchall()
    finally:
        conn.close()


@pytest.mark.parametrize('engine', _engines())
def test_dictionary_is_built_once_and_used_by_later_diffs(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(cli, store, world)

    rows = _dictionary_rows(store)
    assert [(r[0], r[2]) for r in rows] == [(1, 1)], 'one dictionary, built from snapshot 1'
    assert 0 < len(rows[0][1]) <= DiffDictionaries.SIZE
    conn = sqlite3.connect(store / 'store.db')
    diffs = conn.execute('SELECT version, data FROM chunks WHERE is_diff = 1').fetchall()
    conn.close()
    later = [bytes(d) for v, d in diffs if v >= 2]
    assert later and all(DiffDictionaries.uses_dictionary(d) for d in later)
    assert any(DiffDictionaries.uses_dictionary(bytes(d)) for v, d in diffs if v == 1), \
        "snapshot 1's diffs are recompressed with the new dictionary"

    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, side in enumerate(SIDES):
        expected, out = tmp_path / f'expected-{index}', tmp_path / f'restored-{index}'
        write_pairs_world(expected, side)
        proc = cli('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(expected, out)
        assert not problems, f'snapshot {index}: {summary}: {problems[:5]}'


def test_engines_build_the_same_dictionary_and_read_each_others_stores(tmp_path):
    from java_parity import CLI_JAR, compare_stores
    if not CLI_JAR.exists():
        pytest.skip('Java CLI not built')
    stores = {e: tmp_path / f'store-{e}' for e in ('python', 'java')}
    for engine, store in stores.items():
        _backup_series(_cli(engine), store, tmp_path / 'world')
    assert compare_stores(stores['python'], stores['java'], range(len(SIDES))) == []
    for reader, store in (('python', stores['java']), ('java', stores['python'])):
        out = tmp_path / f'restored-by-{reader}'
        proc = _cli(reader)('--store', str(store), 'restore', str(len(SIDES) - 1), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        expected = tmp_path / 'expected'
        write_pairs_world(expected, SIDES[-1])
        problems, summary = compare(expected, out)
        assert not problems, f'{reader} reading the other store: {summary}: {problems[:5]}'


def test_codec_round_trip_and_formats():
    dicts = DiffDictionaries()
    msg = b'\x82\xa4base\xa5r:0:1\xa3ops\x90' * 3
    assert dicts.decode(dicts.encode(msg)) == msg
    assert dicts.encode(msg) == zlib.compress(msg, 6), 'no dictionary: plain zlib (format 2)'
    samples = [bytes([i % 7]) * 300 + msg for i in range(40)]
    built = DiffDictionaries.build(samples)
    assert built == DiffDictionaries.build(list(samples)) and len(built) <= DiffDictionaries.SIZE
    assert DiffDictionaries.build(samples[:DiffDictionaries.MIN_SAMPLES - 1]) is None
    for dict_id in (1, 200, 70000):
        d = DiffDictionaries()
        d.add(dict_id, built)
        stored = d.encode(msg)
        assert DiffDictionaries.uses_dictionary(stored) and d.decode(stored) == msg
        assert d.decode(zlib.compress(msg)) == msg, 'format 2 diffs stay readable'
        with pytest.raises(ValueError, match='dictionary'):
            DiffDictionaries().decode(stored)


def test_dictionary_is_rebuilt_when_the_data_version_changes(tmp_path):
    from mcbackup.store_v2 import BackupStoreV2
    store = BackupStoreV2(tmp_path / 'store')
    msg = b'\x82\xa4base\xa5r:0:1\xa3ops\x90'
    for i in range(20):
        store.chunks.put('region/r.0.0.mca', i, 0, 1, zlib.compress(bytes([i]) * 400 + msg), is_diff=True)
    assert store.train_diff_dictionary(1, 3465) is not None
    assert store.train_diff_dictionary(1, 3465) is None, 'same data version: keep the dictionary'
    assert store.train_diff_dictionary(1, None) is None
    assert store.train_diff_dictionary(1, 4189) is not None, 'new Minecraft version: rebuild'
    assert [r[0] for r in _dictionary_rows(tmp_path / 'store')] == [1, 2]


@pytest.mark.parametrize('engine', _engines())
def test_restore_rejects_a_diff_that_no_longer_matches_its_hash(tmp_path, engine):
    """A diff altered so that it still decodes (raw deflate has no checksum) must not be
    restored silently: the rebuilt chunk is checked against its recorded content hash."""
    from mcbackup.chunk_diff import deserialize_diff, serialize_diff
    from java_parity import dictionaries
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(cli, store, world)
    dicts, _ = dictionaries(store)
    conn = sqlite3.connect(store / 'store.db')
    rowid, data = conn.execute('SELECT rowid, data FROM chunks WHERE is_diff = 1 AND version = 3 LIMIT 1').fetchone()
    diff = deserialize_diff(bytes(data), dicts)
    assert diff.operations
    diff.operations, diff.serialized = [], None
    conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?', (serialize_diff(diff, dicts), rowid))
    conn.commit()
    conn.close()
    proc = cli('--store', str(store), 'restore', '3', str(tmp_path / 'restored'))
    assert proc.returncode != 0, proc.stdout + proc.stderr
    assert cli('--store', str(store), 'verify', '3', '--deep').returncode != 0
