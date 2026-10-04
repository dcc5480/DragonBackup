"""The built-in diff dictionaries and layouts: every new diff is in the compact layout of
store format 4 compressed with dictionary 2, both engines ship the same files and write
the same bytes, format 3 and format 2 diffs stay readable, and damaged diffs are reported
with the chunk and versions involved."""
import hashlib
import shutil
import sqlite3
import zipfile
import zlib

import msgpack
import pytest
from conftest import CORPUS

from compare_worlds import compare
from dragonbackup.chunk_diff import (CURRENT_COMPACT_DICTIONARY, CURRENT_DIFF_DICTIONARY, ChunkDiff, DiffOperation,
                                 decode_diff_payload, deserialize_diff, diff_dictionary, encode_diff_payload,
                                 pack_compact_diff, path_pieces, serialize_diff, serialize_diff_format3,
                                 unpack_compact_diff, uses_diff_dictionary)
from dragonbackup.restore_v2 import RegionFileWriter
from test_chunk_hashes import _cli, _engines

# Shipped dictionaries never change (stored diffs name the one they use).
DICTIONARY_SHA256 = {1: '0bc93fe98b6325d2d434106d2c567d7c67e8b0c009973740d85c1424ff7e44ea',
                     2: '133804ed2e88b283f6ecca3e9330988f2b025211d633831f9bdc3e3229c7f958'}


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
    assert CURRENT_DIFF_DICTIONARY in DICTIONARY_SHA256 and CURRENT_COMPACT_DICTIONARY in DICTIONARY_SHA256


def test_java_engine_ships_the_same_dictionaries():
    from java_parity import CLI_JAR
    if not CLI_JAR.exists():
        pytest.skip('Java CLI not built')
    with zipfile.ZipFile(CLI_JAR) as jar:
        for dict_id in DICTIONARY_SHA256:
            assert jar.read(f'dragonbackup/diff-dictionary-{dict_id}.bin') == diff_dictionary(dict_id)


@pytest.mark.parametrize('engine', _engines())
def test_new_diffs_use_the_compact_layout_and_dictionary_2(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(cli, store, world)
    rows = _diff_rows(store)
    assert rows
    for _, version, data in rows:
        data = bytes(data)
        assert data[:2] == bytes([2, CURRENT_COMPACT_DICTIONARY])
        layout = msgpack.unpackb(decode_diff_payload(data), raw=False, strict_map_key=False, ext_hook=msgpack.ExtType)
        assert isinstance(layout[0], int) and layout[0] < version, 'the base is the version number'
        assert deserialize_diff(data).base_hash == f':{layout[0]}'
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    _restores_exactly(cli, store, tmp_path, engine)


def _rewrite_diffs(store, rewrite):
    conn = sqlite3.connect(store / 'store.db')
    for rowid, _, data in _diff_rows(store):
        conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?', (rewrite(deserialize_diff(bytes(data))), rowid))
    conn.commit()
    conn.close()


@pytest.mark.parametrize('engine', _engines())
def test_format_3_diffs_stay_readable(tmp_path, engine):
    """Diffs as format 3 stored them (msgpack maps, dictionary 1), next to new ones."""
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(_cli('python'), store, world)

    def to_format3(diff):
        diff.serialized = None
        return serialize_diff_format3(diff)
    _rewrite_diffs(store, to_format3)
    assert all(bytes(d)[0] == 1 for _, _, d in _diff_rows(store))
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    _restores_exactly(cli, store, tmp_path, 'format3')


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

    def to_format2(diff):
        diff.serialized = None
        obj = msgpack.unpackb(decode_diff_payload(serialize_diff_format3(diff)), raw=False, strict_map_key=False,
                              ext_hook=msgpack.ExtType)
        obj['base'] = 'region/r.0.0.mca:1,2' + obj['base']
        return zlib.compress(msgpack.packb(obj, use_bin_type=True))
    _rewrite_diffs(store, to_format2)
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    _restores_exactly(cli, store, tmp_path, 'format2')


@pytest.mark.parametrize('path', [
    '', 'LastUpdate', 'Level.Sections[Y=3].BlockStates', 'Entities[0].Motion[2]', 'a\\.b.c\\\\.d[1]',
    '\\0.x', 'Level.TileTicks[54]', 'x[133,-17].y', 'data[uuid=1-2].z', '.lead', '[3]', '[07].a', 'a..b', 'a[', 'a]b',
    'k[2147483648]', 'Items[slot=3].tag.display.Name', 'a[1]b', 'trailing\\'])
def test_path_pieces_join_back_exactly(path):
    assert ''.join(path_pieces(path)) == path


def test_compact_layout_round_trips_ops_exactly():
    ops = [
        ('Level.Sections[Y=3].BlockLight', DiffOperation.ARRAY_PATCH, {'type': 'ByteArray', 'patches': [[5, -3], [9, 127], [2, 0]]}),
        ('Level.Sections[Y=3].SkyLight', DiffOperation.ARRAY_PATCH, {'type': 'IntArray', 'patches': [[0, -70000]]}),
        ('Level.Heightmaps.X', DiffOperation.ARRAY_PATCH, {'type': 'LongArray', 'patches': [[1, 2 ** 62], [3, -1]]}),
        ('Level.Odd', DiffOperation.ARRAY_PATCH, {'type': 'ByteArray', 'patches': [[1, 300]]}),  # kept as a map
        ('Level.Other', DiffOperation.ARRAY_PATCH, {'type': 'ByteArray', 'patches': [], 'extra': 1}),
        ('Level.Sections[Y=3]', DiffOperation.DELETE, None),
        ('Level.Entities[0].Pos[1]', DiffOperation.SET, 64.5),
        ('Level.Entities[0].Pos[2]', DiffOperation.SET, 1.25),
        ('x[133,-17].y', DiffOperation.SET, 'v'),
        ('', DiffOperation.REPLACE, {'a': 1}),
    ]
    diff = ChunkDiff(base_hash=':12', operations=ops, file_meta={'root': '', 'container': 'gzip'})
    base, decoded, file_meta = unpack_compact_diff(pack_compact_diff(diff))
    assert base == ':12' and file_meta == {'root': '', 'container': 'gzip'}
    assert [(p, o) for p, o, _ in decoded] == [(p, o) for p, o, _ in ops]
    assert decoded[0][2] == {'type': 'ByteArray', 'patches': [[5, -3], [9, 127], [2, 0]]}
    assert decoded[2][2] == {'type': 'LongArray', 'patches': [[1, 2 ** 62], [3, -1]]}
    assert decoded[3][2] == {'type': 'ByteArray', 'patches': [[1, 300]]}
    assert decoded[4][2] == {'type': 'ByteArray', 'patches': [], 'extra': 1}
    other = ChunkDiff(base_hash='region/r.0.0.mca:1,2:3', operations=ops[:1])
    assert unpack_compact_diff(pack_compact_diff(other))[0] == 'region/r.0.0.mca:1,2:3'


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
