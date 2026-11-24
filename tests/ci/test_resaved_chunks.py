"""Store format 5: chunks Minecraft saved again with only LastUpdate/InhabitedTime changed
keep their stored version; the two values go into one small row per region and snapshot,
and every snapshot still restores exactly. (The row format and finding the fields are
tested in VolatileFieldsTest.java.)"""
import shutil
import sqlite3
import struct
import zlib

import pytest
from conftest import CORPUS, cli, manifest, payload

from compare_worlds import compare
from mcdata.chunks import compress_chunk_payload, decompress_chunk_blob, engine_reproducible_chunk
from mcdata.nbt import Long, parse_nbt, serialize_nbt
from mcdata.region import RegionFile, RegionFileWriter

MODERN = 'region/r.0.0.mca'   # a 26.3 chunk: the fields are at the top level
OLD = 'region/r.1.0.mca'      # a 1.7.10 chunk: the fields are in its Level compound

def _java_compatible(blob):
    """A re-saved chunk keeps its stored version only if compressing it again gives its bytes."""
    return engine_reproducible_chunk(decompress_chunk_blob(blob), blob[4])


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
            return _java_compatible(a.read_bytes()), _java_compatible(a.with_name(a.name.replace('.a.bin', '.b.bin')).read_bytes())
    raise AssertionError('no 26.3 terrain chunk pair in the corpus')


def _old_chunk():
    return _java_compatible(sorted((CORPUS / '1.7.10' / 'chunks').glob('*.bin'))[0].read_bytes())


def resave(blob, last_update=0, inhabited_time=0, compression=None):
    """The chunk as Minecraft saves it again later: only the two fields changed (the NBT
    round trip is byte-exact, so nothing else moves). compression: another type, or a
    function compressing the uncompressed NBT to a whole blob."""
    name, root = parse_nbt(decompress_chunk_blob(blob), compressed=False)
    fields = _fields(root)
    fields['LastUpdate'] = Long(fields['LastUpdate'] + last_update)
    if 'InhabitedTime' in fields:
        fields['InhabitedTime'] = Long(fields['InhabitedTime'] + inhabited_time)
    raw = serialize_nbt(name, root, compress=False)
    if callable(compression):
        return compression(raw)
    return compress_chunk_payload(raw, compression or blob[4])


def other_library(raw):
    """Zlib as another deflate library writes it (zlib-ng, libdeflate): other, equally valid bytes."""
    data = zlib.compress(raw, 1)
    return struct.pack('>I', len(data) + 1) + b'\x02' + data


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


def _restores_exactly(store, tmp_path, worlds):
    for index, world in enumerate(worlds):
        out = tmp_path / f'restored-{index}'
        proc = cli('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(world, out, exact=True)
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'


def _backups(store, tmp_path, series):
    worlds = []
    for index, (modern, old) in enumerate(series):
        world = tmp_path / f'world-{index}'
        _write(world, modern, old)
        worlds.append(world)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    return worlds, proc


def test_chunks_another_library_compressed_are_still_diffed(tmp_path):
    """Compressing them again (with Java's zlib) gives other bytes: they are stored as diffs
    and re-saved values all the same, restore with the same data, and the backup warns once."""
    a, b = _pair()
    store = tmp_path / 'store'
    series = [(a, _old_chunk()), (resave(a, 100, compression=other_library), _old_chunk()),
              (resave(b, 0, compression=other_library), _old_chunk())]
    worlds, _ = _backups(store, tmp_path, series)
    log = ''.join(f.read_text() for f in (store / 'private' / 'logs').glob('*.log'))
    assert log.count('compressed differently') == 2, 'one warning from each backup that found such chunks'
    stats = manifest(store, 1)['stats']
    assert stats.get('resaved_chunks', 0) + stats.get('diff_chunks', 0) == 1, stats
    stats = manifest(store, 2)['stats']
    assert stats['diff_chunks'] == 1 and stats['diff_verify']['compressed_differently'] is True, stats
    for index, world in enumerate(worlds):
        out = tmp_path / f'restored-{index}'
        assert cli('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(world, out)
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'


def test_a_chunk_saved_with_another_compression_is_diffed(tmp_path):
    """A server switched to LZ4 (region-file-compression) and back: each change is a diff
    whose row says which compression the restore writes."""
    a, b = _pair()
    store = tmp_path / 'store'
    series = [(a, _old_chunk()), (resave(a, 100, compression=4), _old_chunk()),
              (resave(b, 0, compression=4), _old_chunk()), (resave(b, 50), _old_chunk())]
    worlds, _ = _backups(store, tmp_path, series)
    for index in (1, 2, 3):
        assert manifest(store, index)['stats'].get('diff_chunks', 0) == 1, index
    conn = sqlite3.connect(store / 'store.db')
    types = [t for t, in conn.execute('SELECT c.compression FROM chunks c JOIN regions r ON r.region_id = c.region_id '
                                      "WHERE r.path = ? AND c.is_diff = 1 ORDER BY c.version", (MODERN,))]
    conn.close()
    assert types == [4, 4, a[4]]
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    # The test library's LZ4 is not lz4-java's byte for byte: the same data comes back, with
    # the compression the world had.
    for index, world in enumerate(worlds):
        out = tmp_path / f'restored-{index}'
        assert cli('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(world, out)
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'
        blob, = RegionFile(out / MODERN).get_chunk_raw(0, 0)[:1]
        assert blob[4] == series[index][0][4], index


OTHER_ZLIB = ['-Ddragonbackup.zlib=other']


def other_jvm_zlib(raw):
    """Zlib as the JVM -Ddragonbackup.zlib=other stands in for writes it (one whose zlib is not
    standard, as with zlib-ng): its Deflater with the filtered strategy."""
    c = zlib.compressobj(6, zlib.DEFLATED, 15, 8, zlib.Z_FILTERED)
    data = c.compress(raw) + c.flush()
    return struct.pack('>I', len(data) + 1) + b'\x02' + data


@pytest.mark.skipif('ng' in zlib.ZLIB_RUNTIME_VERSION.lower(), reason="this Python's zlib is zlib-ng, unlike Java's")
def test_chunks_a_jvm_with_other_zlib_wrote_restore_exactly_on_it(tmp_path):
    """Where Java's zlib is not standard the engine compresses with its port, which does not
    reproduce chunks that JVM's game wrote; diffs of them record that the JVM's zlib does,
    restores use it, and nothing warns. Re-saved chunks are patched with it too."""
    a, b = _pair()
    old = _old_chunk()
    b_other = resave(b, compression=other_jvm_zlib)
    assert b_other != resave(b, compression=2), 'the stand-in zlib writes other bytes than standard zlib'
    series = [(resave(a, compression=other_jvm_zlib), old), (b_other, old), (resave(b, 100, compression=other_jvm_zlib), old)]
    store = tmp_path / 'store'
    worlds = []
    for index, (modern, old_blob) in enumerate(series):
        world = tmp_path / f'world-{index}'
        _write(world, modern, old_blob)
        worlds.append(world)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment', jvm_args=OTHER_ZLIB)
        assert proc.returncode == 0, proc.stdout + proc.stderr
    stats = manifest(store, 1)['stats']
    assert stats['diff_chunks'] == 1 and 'compressed_differently' not in stats['diff_verify'], stats
    assert manifest(store, 2)['stats'].get('resaved_chunks') == 1, manifest(store, 2)['stats']
    conn = sqlite3.connect(store / 'store.db')
    codes = [c for c, in conn.execute('SELECT c.compression FROM chunks c JOIN regions r ON r.region_id = c.region_id '
                                      'WHERE r.path = ? AND c.is_diff = 1', (MODERN,))]
    conn.close()
    assert codes == [0x202], codes
    log = ''.join(f.read_text() for f in (store / 'private' / 'logs').glob('*.log'))
    assert 'compressed differently' not in log
    for index, world in enumerate(worlds):
        out = tmp_path / f'restored-{index}'
        proc = cli('--store', str(store), 'restore', str(index), str(out), jvm_args=OTHER_ZLIB)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(world, out, exact=True)
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'
