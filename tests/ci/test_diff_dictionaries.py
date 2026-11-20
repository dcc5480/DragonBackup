"""The built-in diff dictionaries and layouts: every new chunk diff is in the compact layout of
store format 4 compressed with dictionary 2, tagged 0x03 with its block palette form (store
format 12), the shipped dictionaries never change, format 3
and format 2 diffs stay readable, and damaged diffs are reported with the chunk and versions
involved. (Encoding and decoding diffs is tested in DiffCodecTest.java.)

The format 3 and format 2 diffs (tests/fixtures/legacy-diffs.json.gz) are the diffs of the
series below as those formats stored them, written by the engine of that time.
"""
import base64
import gzip
import hashlib
import json
import shutil
import sqlite3
import zipfile
import zlib

import msgpack
from conftest import CORPUS, REPO, cli

from compare_worlds import compare
from java_cli import CLI_JAR
from mcdata.region import RegionFileWriter

# Shipped dictionaries never change (stored diffs name the one they use).
DICTIONARY_SHA256 = {1: '0bc93fe98b6325d2d434106d2c567d7c67e8b0c009973740d85c1424ff7e44ea',
                     2: '133804ed2e88b283f6ecca3e9330988f2b025211d633831f9bdc3e3229c7f958'}
CURRENT_COMPACT_DICTIONARY = 2
DICTIONARIES = REPO / 'core' / 'src' / 'main' / 'resources' / 'dragonbackup'
LEGACY_DIFFS = REPO / 'tests' / 'fixtures' / 'legacy-diffs.json.gz'


def dictionary(dict_id):
    return (DICTIONARIES / f'diff-dictionary-{dict_id}.bin').read_bytes()


def unpack_compact(data):
    """The msgpack layout of a stored compact diff: tag 2 (or 3), dictionary id, raw deflate."""
    d = zlib.decompressobj(-15, zdict=dictionary(data[1]))
    return msgpack.unpackb(d.decompress(data[2:]) + d.flush(), raw=False, strict_map_key=False,
                           ext_hook=msgpack.ExtType)


def pack_compact(layout, dict_id=CURRENT_COMPACT_DICTIONARY, tag=2):
    c = zlib.compressobj(6, zlib.DEFLATED, -15, zdict=dictionary(dict_id))
    return bytes([tag, dict_id]) + c.compress(msgpack.packb(layout, use_bin_type=True)) + c.flush()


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
    with zipfile.ZipFile(CLI_JAR) as jar:
        for dict_id, digest in DICTIONARY_SHA256.items():
            assert hashlib.sha256(dictionary(dict_id)).hexdigest() == digest, \
                f'diff dictionary {dict_id} changed: stored diffs would no longer decompress. Add a new id instead.'
            assert jar.read(f'dragonbackup/diff-dictionary-{dict_id}.bin') == dictionary(dict_id)


def test_new_diffs_use_the_compact_layout_and_dictionary_2(tmp_path):
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(cli, store, world)
    rows = _diff_rows(store)
    assert rows
    for _, version, data in rows:
        data = bytes(data)
        # 0x03: made with block palettes in one form; the version's form (0 as written, 1 26.1's) last.
        assert data[:2] == bytes([3, CURRENT_COMPACT_DICTIONARY])
        layout = unpack_compact(data)
        assert isinstance(layout[0], int) and layout[0] < version, 'the base is the version number'
        assert len(layout) == 3 and layout[2] in (0, 1), layout[2:]
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    _restores_exactly(cli, store, tmp_path, 'compact')


def _replace_diffs(store, stored):
    """Replaces every diff row with its bytes from stored ({"path:x,z:version": base64})."""
    conn = sqlite3.connect(store / 'store.db')
    rows = conn.execute('SELECT c.rowid, r.path, c.cx, c.cz, c.version FROM chunks c '
                        'JOIN regions r ON r.region_id = c.region_id WHERE c.is_diff = 1').fetchall()
    assert sorted(f'{p}:{x},{z}:{v}' for _, p, x, z, v in rows) == sorted(stored), 'the series no longer makes the same diffs'
    for rowid, path, x, z, v in rows:
        conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?', (base64.b64decode(stored[f'{path}:{x},{z}:{v}']), rowid))
    conn.commit()
    conn.close()


def _legacy(kind):
    return json.loads(gzip.decompress(LEGACY_DIFFS.read_bytes()))[kind]


def test_format_3_diffs_stay_readable(tmp_path):
    """Diffs as format 3 stored them (msgpack maps, dictionary 1)."""
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(cli, store, world)
    _replace_diffs(store, _legacy('format3'))
    assert all(bytes(d)[0] == 1 for _, _, d in _diff_rows(store))
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    _restores_exactly(cli, store, tmp_path, 'format3')


def test_format_2_diffs_stay_readable(tmp_path):
    """Diffs as format 2 stored them (plain zlib, base named with its region and chunk)."""
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(cli, store, world)
    _replace_diffs(store, _legacy('format2'))
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    _restores_exactly(cli, store, tmp_path, 'format2')


def test_restore_rejects_a_diff_that_no_longer_matches_its_hash(tmp_path):
    """A diff altered so that it still decodes (raw deflate has no checksum) must not be
    restored silently: the rebuilt chunk is checked against its recorded content hash, and
    the error names the chunk and the stored versions it was rebuilt from."""
    store, world = tmp_path / 'store', tmp_path / 'world'
    _backup_series(cli, store, world)
    conn = sqlite3.connect(store / 'store.db')
    rowid, data, path, cx, cz = conn.execute(
        'SELECT c.rowid, c.data, r.path, c.cx, c.cz FROM chunks c JOIN regions r ON r.region_id = c.region_id '
        'WHERE c.is_diff = 1 AND c.version = 3 LIMIT 1').fetchone()
    layout = unpack_compact(bytes(data))
    assert layout[1], 'the diff has operations'
    layout[1] = []
    conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?', (pack_compact(layout, tag=bytes(data)[0]), rowid))
    conn.commit()
    conn.close()
    proc = cli('--store', str(store), 'restore', '3', str(tmp_path / 'restored'))
    assert proc.returncode != 0, proc.stdout + proc.stderr
    output = proc.stdout + proc.stderr
    assert f'{path}:{cx},{cz} v3' in output and 'rebuilt from full v' in output, output[-2000:]
    proc = cli('--store', str(store), 'verify', '3', '--deep')
    assert proc.returncode != 0
    assert f'{path}:{cx},{cz} v3' in proc.stdout + proc.stderr
