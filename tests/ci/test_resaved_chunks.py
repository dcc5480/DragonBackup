"""Store format 5: chunks Minecraft saved again with only LastUpdate/InhabitedTime changed
keep their stored version; the two values go into one small row per region and snapshot,
and every snapshot still restores exactly, in both engines."""
import json
import shutil
import sqlite3

import pytest
from conftest import CORPUS

from compare_worlds import compare
from dragonbackup import volatile_fields
from dragonbackup.chunk_diff import compress_chunk_payload
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.restore_v2 import RegionFileWriter
from test_chunk_hashes import _cli, _engines

MODERN = 'region/r.0.0.mca'   # a 26.3 chunk: the fields are at the top level
OLD = 'region/r.1.0.mca'      # a 1.7.10 chunk: the fields are in its Level compound


def _pair():
    """A 26.3 terrain chunk and a later version of it (entity chunks have neither field)."""
    for a in sorted((CORPUS / '26.3' / 'pairs').glob('*.a.bin')):
        if volatile_fields.locate(decompress_chunk_blob(a.read_bytes())) is not None:
            return a.read_bytes(), a.with_name(a.name.replace('.a.bin', '.b.bin')).read_bytes()
    raise AssertionError('no 26.3 terrain chunk pair in the corpus')


def _old_chunk():
    return sorted((CORPUS / '1.7.10' / 'chunks').glob('*.bin'))[0].read_bytes()


def resave(blob, last_update=0, inhabited_time=0):
    """The chunk as Minecraft saves it again later: only the two fields changed."""
    raw = decompress_chunk_blob(blob)
    located = volatile_fields.locate(raw)
    values = dict(located.values)
    values['LastUpdate'] += last_update
    if 'InhabitedTime' in values:
        values['InhabitedTime'] += inhabited_time
    return compress_chunk_payload(volatile_fields.patch(raw, located, values), blob[4])


def _write(world, modern, old):
    if world.exists():
        shutil.rmtree(world)
    for key, blob in ((MODERN, modern), (OLD, old)):
        writer = RegionFileWriter(world / key)
        writer.add_chunk(0, 0, blob, timestamp=1700000000)
        writer.finalize()


def _series():
    a, b = _pair()
    old = _old_chunk()
    return [
        (a, old),                                          # 0
        (resave(a, 100), resave(old, 100)),                # 1: both re-saved
        (resave(a, 100), resave(old, 100)),                # 2: unchanged since 1
        (resave(a, 200, 50), old),                         # 3: new values; old back to its stored bytes
        (b, resave(old, 300)),                             # 4: a real change
        (resave(b, 100), resave(old, 300)),                # 5: re-saved on top of a stored diff
        (b, resave(old, 300)),                             # 6: back to the stored diff exactly
    ]


# Expected "_vol" entries per snapshot ({region: {"0,0": row version}}) and new rows.
EXPECTED_VOL = [
    {}, {MODERN: 1, OLD: 1}, {MODERN: 1, OLD: 1}, {MODERN: 3}, {OLD: 4}, {MODERN: 5, OLD: 4}, {OLD: 4},
]
EXPECTED_RESAVED = [0, 2, 0, 1, 1, 1, 0]


def _manifest(store, version):
    from dragonbackup.snapshot_v2 import load_payload_file
    path = next((store / 'snapshots').glob(f'*_{version}.json'))
    manifest = json.loads(path.read_text())
    return manifest, load_payload_file(store / 'snapshots', manifest['payload_file'])


def _backup_series(cli, store, tmp_path, engine):
    expected = []
    for index, (modern, old) in enumerate(_series()):
        world = tmp_path / f'world-{index}'
        _write(world, modern, old)
        expected.append(world)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        # Validation compares the snapshot with the world it was taken from (as mods do after
        # each backup); the Java engine's --full-validate also skips its quick hash checks.
        for extra in ([], ['--full-validate']) if engine == 'java' else ([],):
            proc = cli('--store', str(store), 'validate', str(index), str(world), *extra)
            assert proc.returncode == 0, proc.stdout + proc.stderr
    return expected


def test_rows_round_trip_and_detect_damage():
    entries = {0: {'LastUpdate': 123456789, 'InhabitedTime': 0},
               5: {'LastUpdate': -5, 'InhabitedTime': 2 ** 63 - 1},
               1023: {'LastUpdate': -(2 ** 63)},
               700: {'InhabitedTime': -1}}
    row = volatile_fields.encode_row(entries)
    assert volatile_fields.decode_row(row) == entries
    assert len(volatile_fields.encode_row({3: {'LastUpdate': 72000, 'InhabitedTime': 1200}})) < 20
    damaged = bytearray(row)
    damaged[3] ^= 1
    with pytest.raises(ValueError):
        volatile_fields.decode_row(bytes(damaged))


def test_fields_are_found_in_both_chunk_layouts():
    a, _ = _pair()
    assert volatile_fields.locate(decompress_chunk_blob(a)).prefix == ''
    old = volatile_fields.locate(decompress_chunk_blob(_old_chunk()))
    assert old.prefix == 'Level.' and set(old.values) == {'LastUpdate', 'InhabitedTime'}
    assert volatile_fields.locate(b'\x0a\x00\x00\x00') is None  # a compound without them


@pytest.mark.parametrize('engine', _engines())
def test_resaved_chunks_keep_their_stored_version_and_restore_exactly(tmp_path, engine):
    cli = _cli(engine)
    store = tmp_path / 'store'
    expected = _backup_series(cli, store, tmp_path, engine)

    conn = sqlite3.connect(store / 'store.db')
    rows = {(path, v) for path, v in conn.execute(
        'SELECT r.path, c.version FROM chunk_volatile c JOIN regions r ON r.region_id = c.region_id')}
    chunk_versions = sorted(v for v, in conn.execute('SELECT version FROM chunks'))
    conn.close()
    assert chunk_versions == [0, 0, 4], 'only the first snapshot and the real change store chunk versions'
    assert rows == {(MODERN, 1), (OLD, 1), (MODERN, 3), (OLD, 4), (MODERN, 5)}

    for index, (vol, resaved) in enumerate(zip(EXPECTED_VOL, EXPECTED_RESAVED)):
        manifest, payload = _manifest(store, index)
        for key in (MODERN, OLD):
            entry = payload['regions'][key]
            assert entry.get('_vol', {}) == ({'0,0': vol[key]} if key in vol else {}), (index, key, entry)
        assert manifest['stats'].get('resaved_chunks', 0) == resaved, (index, manifest['stats'])

    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    from java_parity import CLI_JAR
    for reader in ['python'] + (['java'] if CLI_JAR.exists() else []):
        for index, world in enumerate(expected):
            out = tmp_path / f'restored-{reader}-{index}'
            proc = _cli(reader)('--store', str(store), 'restore', str(index), str(out))
            assert proc.returncode == 0, proc.stdout + proc.stderr
            problems, summary = compare(world, out, exact=True)
            assert not problems, f'{reader} reading snapshot {index}: {summary}: {problems[:3]}'


@pytest.mark.parametrize('engine', _engines())
def test_a_damaged_or_missing_row_is_reported(tmp_path, engine):
    cli = _cli(engine)
    store = tmp_path / 'store'
    _backup_series(cli, store, tmp_path, engine)
    conn = sqlite3.connect(store / 'store.db')
    data = bytearray(conn.execute('SELECT data FROM chunk_volatile WHERE version = 1 LIMIT 1').fetchone()[0])
    data[2] ^= 0xFF
    conn.execute('UPDATE chunk_volatile SET data = ? WHERE version = 1', (bytes(data),))
    conn.execute('DELETE FROM chunk_volatile WHERE version = 3')
    conn.commit()
    conn.close()
    for snapshot in ('1', '3'):
        proc = cli('--store', str(store), 'verify', snapshot)
        assert proc.returncode != 0, proc.stdout + proc.stderr
        proc = cli('--store', str(store), 'restore', snapshot, str(tmp_path / f'out-{snapshot}'))
        assert proc.returncode != 0, proc.stdout + proc.stderr
        assert 'LastUpdate/InhabitedTime' in proc.stdout + proc.stderr


@pytest.mark.parametrize('engine', _engines())
def test_restoring_a_resaved_chunk_into_a_world_writes_its_values(tmp_path, engine):
    cli = _cli(engine)
    store = tmp_path / 'store'
    expected = _backup_series(cli, store, tmp_path, engine)
    world = tmp_path / 'live'
    shutil.copytree(expected[6], world)
    proc = cli('--store', str(store), 'restore-chunks', '3', str(world), '--from', '0,0', '--to', '0,0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    from dragonbackup.region import RegionFile
    restored = decompress_chunk_blob(RegionFile(world / MODERN).get_chunk_raw(0, 0)[0])
    wanted = decompress_chunk_blob(RegionFile(expected[3] / MODERN).get_chunk_raw(0, 0)[0])
    assert restored == wanted
