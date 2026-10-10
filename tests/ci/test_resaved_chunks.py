"""Store format 5: chunks Minecraft saved again with only LastUpdate/InhabitedTime changed
keep their stored version; the two values go into one small row per region and snapshot,
and every snapshot still restores exactly. (The row format and finding the fields are
tested in VolatileFieldsTest.java.)"""
import shutil
import sqlite3

from conftest import CORPUS, cli, manifest, payload

from compare_worlds import compare
from mcdata.chunks import compress_chunk_payload, decompress_chunk_blob
from mcdata.nbt import Long, parse_nbt, serialize_nbt
from mcdata.region import RegionFile, RegionFileWriter

MODERN = 'region/r.0.0.mca'   # a 26.3 chunk: the fields are at the top level
OLD = 'region/r.1.0.mca'      # a 1.7.10 chunk: the fields are in its Level compound


def _fields(root):
    """The compound holding LastUpdate (and InhabitedTime): the chunk's own, or its Level
    compound (chunks before 1.18); None if it has neither."""
    for compound in (root, root.get('Level')):
        if isinstance(compound, dict) and 'LastUpdate' in compound:
            return compound
    return None


def _pair():
    """A 26.3 terrain chunk and a later version of it (entity chunks have neither field)."""
    for a in sorted((CORPUS / '26.3' / 'pairs').glob('*.a.bin')):
        if _fields(parse_nbt(decompress_chunk_blob(a.read_bytes()), compressed=False)[1]) is not None:
            return a.read_bytes(), a.with_name(a.name.replace('.a.bin', '.b.bin')).read_bytes()
    raise AssertionError('no 26.3 terrain chunk pair in the corpus')


def _old_chunk():
    return sorted((CORPUS / '1.7.10' / 'chunks').glob('*.bin'))[0].read_bytes()


def resave(blob, last_update=0, inhabited_time=0):
    """The chunk as Minecraft saves it again later: only the two fields changed (the NBT
    round trip is byte-exact, so nothing else moves)."""
    name, root = parse_nbt(decompress_chunk_blob(blob), compressed=False)
    fields = _fields(root)
    fields['LastUpdate'] = Long(fields['LastUpdate'] + last_update)
    if 'InhabitedTime' in fields:
        fields['InhabitedTime'] = Long(fields['InhabitedTime'] + inhabited_time)
    return compress_chunk_payload(serialize_nbt(name, root, compress=False), blob[4])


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
    return manifest(store, version), payload(store, version)


def _backup_series(store, tmp_path):
    expected = []
    for index, (modern, old) in enumerate(_series()):
        world = tmp_path / f'world-{index}'
        _write(world, modern, old)
        expected.append(world)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        # Validation compares the snapshot with the world it was taken from (as mods do after
        # each backup); --full-validate also skips the quick hash checks.
        for extra in ([], ['--full-validate']):
            proc = cli('--store', str(store), 'validate', str(index), str(world), *extra)
            assert proc.returncode == 0, proc.stdout + proc.stderr
    return expected


def test_resaved_chunks_keep_their_stored_version_and_restore_exactly(tmp_path):
    store = tmp_path / 'store'
    expected = _backup_series(store, tmp_path)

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
    for index, world in enumerate(expected):
        out = tmp_path / f'restored-{index}'
        proc = cli('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(world, out, exact=True)
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'


def test_a_damaged_or_missing_row_is_reported(tmp_path):
    store = tmp_path / 'store'
    _backup_series(store, tmp_path)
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


def test_restoring_a_resaved_chunk_into_a_world_writes_its_values(tmp_path):
    store = tmp_path / 'store'
    expected = _backup_series(store, tmp_path)
    world = tmp_path / 'live'
    shutil.copytree(expected[6], world)
    proc = cli('--store', str(store), 'restore-chunks', '3', str(world), '--from', '0,0', '--to', '0,0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    restored = decompress_chunk_blob(RegionFile(world / MODERN).get_chunk_raw(0, 0)[0])
    wanted = decompress_chunk_blob(RegionFile(expected[3] / MODERN).get_chunk_raw(0, 0)[0])
    assert restored == wanted
