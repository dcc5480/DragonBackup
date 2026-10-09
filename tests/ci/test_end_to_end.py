"""Back up two versions of a world, restore, and require a byte-exact match.

Worlds are assembled from the corpus: version A holds the '.a' side of every chunk
pair, version B the '.b' side, plus unchanged chunks, an empty region file, NBT files
and a binary file. Everything runs through the real CLI.
"""
import os
import struct
import subprocess
import sys
from collections import defaultdict
from pathlib import Path

import pytest
from conftest import CORPUS, REPO, corpus_versions

from compare_worlds import compare
from dragonbackup.restore_v2 import RegionFileWriter


def write_world(root: Path, version: str, side: str):
    regions = defaultdict(dict)
    pairs = sorted((CORPUS / version / 'pairs').glob(f'*.{side}.bin')) if (CORPUS / version / 'pairs').exists() else []
    chunks = sorted((CORPUS / version / 'chunks').glob('*.bin'))
    # Changed chunks go in region r.0.0, unchanged corpus chunks in r.1.0.
    for i, path in enumerate(pairs):
        regions['region/r.0.0.mca'][(i % 32, i // 32)] = path.read_bytes()
    for i, path in enumerate(chunks):
        if side == 'b' and i % 5 == 0:
            continue  # some chunks disappear in version B
        regions['region/r.1.0.mca'][(i % 32, i // 32)] = path.read_bytes()
    for rel, chunk_map in regions.items():
        writer = RegionFileWriter(root / rel)
        for (x, z), blob in chunk_map.items():
            writer.add_chunk(x, z, blob, timestamp=1700000000 + x * 7 + z + (side == 'b'))
        writer.finalize()
    empty = RegionFileWriter(root / 'poi' / 'r.5.5.mca')
    empty.timestamps[3] = 12345
    empty.finalize()
    (root / 'region').mkdir(parents=True, exist_ok=True)
    (root / 'region' / 'r.9.9.mca').write_bytes(b'')  # zero-byte region file
    files = sorted((CORPUS / version / 'files').glob('*_level.dat'))
    if files:
        (root / 'level.dat').write_bytes(files[0 if side == 'a' else -1].read_bytes())
    (root / 'icon.png').write_bytes(b'\x89PNG' + (side * 100).encode())


def dragonbackup(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    proc = subprocess.run([sys.executable, '-m', 'dragonbackup', '-q', *args], env=env,
                          capture_output=True, text=True)
    return proc


@pytest.mark.parametrize('version', corpus_versions())
def test_backup_restore_is_byte_exact(tmp_path, version):
    store, world = tmp_path / 'store', tmp_path / 'world'
    for side in 'ab':
        if world.exists():
            import shutil
            shutil.rmtree(world)
        write_world(world, version, side)
        proc = dragonbackup('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr

    proc = dragonbackup('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr

    for snapshot, side in ((0, 'a'), (1, 'b')):
        expected = tmp_path / f'expected-{side}'
        write_world(expected, version, side)
        out = tmp_path / f'restored-{snapshot}'
        proc = dragonbackup('--store', str(store), 'restore', str(snapshot), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(expected, out, exact=True)
        assert not problems, f'{summary}: {problems[:5]}'

        # Validation must pass against the restored world (slow path: region bytes differ).
        proc = dragonbackup('--store', str(store), 'validate', str(snapshot), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr


def test_validation_detects_corrupted_store(tmp_path):
    import sqlite3
    version = corpus_versions()[0]
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, version, 'a')
    assert dragonbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    out = tmp_path / 'restored'
    assert dragonbackup('--store', str(store), 'restore', '0', str(out)).returncode == 0

    conn = sqlite3.connect(store / 'store.db')
    rowid, data = conn.execute('SELECT rowid, data FROM chunks LIMIT 1').fetchone()
    raw = bytearray(__import__('zlib').decompress(data[5:]))
    raw[-2] ^= 0x01  # flip one bit inside the NBT payload
    comp = __import__('zlib').compress(bytes(raw), 6)
    conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?',
                 (struct.pack('>I', len(comp) + 1) + data[4:5] + comp, rowid))
    conn.commit()
    conn.close()
    assert dragonbackup('--store', str(store), 'verify', '0').returncode == 0  # rows still exist
    assert dragonbackup('--store', str(store), 'verify', 'all', '--deep').returncode != 0


def series_versions():
    return sorted(p.parent.name for p in CORPUS.glob('*/series') if any(p.iterdir()))


def write_series_world(root: Path, version: str, index: int):
    blobs = sorted((CORPUS / version / 'series').glob(f'*.{index}.bin'))
    groups = defaultdict(dict)
    for i, path in enumerate(blobs):
        folder = 'entities' if path.name.startswith('entities_') else 'region'
        groups[f'{folder}/r.0.0.mca'][(i % 32, i // 32)] = path.read_bytes()
    for rel, chunk_map in groups.items():
        writer = RegionFileWriter(root / rel)
        for (x, z), blob in chunk_map.items():
            writer.add_chunk(x, z, blob, timestamp=1700000000 + index)
        writer.finalize()


@pytest.mark.parametrize('version', series_versions())
def test_multi_layer_diff_chains_restore_exactly(tmp_path, version):
    """8 snapshots: chunks that keep changing get diffs based on diffs (3->2, 7->6->4)."""
    import shutil
    import sqlite3
    store, world = tmp_path / 'store', tmp_path / 'world'
    count = len({p.name.rsplit('.', 2)[1] for p in (CORPUS / version / 'series').glob('*.bin')})
    for index in range(count):
        if world.exists():
            shutil.rmtree(world)
        write_series_world(world, version, index)
        proc = dragonbackup('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr

    # At least one diff must be based on another diff (a multi-layer chain).
    conn = sqlite3.connect(store / 'store.db')
    diffs = {(r, x, z, v) for r, x, z, v in conn.execute(
        'SELECT region_id, cx, cz, version FROM chunks WHERE is_diff = 1')}
    from dragonbackup.chunk_diff import deserialize_diff
    layered = 0
    for (r, x, z, v), data in ((k, conn.execute(
            'SELECT data FROM chunks WHERE region_id=? AND cx=? AND cz=? AND version=?', k).fetchone()[0]) for k in diffs):
        base = int(deserialize_diff(data).base_hash.rsplit(':', 1)[1])
        layered += (r, x, z, base) in diffs
    # A third diff of a chunk is based on its second. Series whose chunks later only get
    # saved again (old versions: just time passing) store those saves as LastUpdate/
    # InhabitedTime rows instead, and have no such chains.
    changing = conn.execute('SELECT COUNT(*) FROM (SELECT 1 FROM chunks WHERE is_diff = 1 '
                            'GROUP BY region_id, cx, cz HAVING COUNT(*) >= 3)').fetchone()[0]
    resaved_rows = conn.execute('SELECT COUNT(*) FROM chunk_volatile').fetchone()[0]
    conn.close()
    if changing:
        assert layered > 0, 'no multi-layer diff chains were exercised'
    else:
        assert resaved_rows > 0, 'neither multi-layer diff chains nor re-saved chunks were exercised'

    assert dragonbackup('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index in range(count):
        expected, out = tmp_path / f'expected-{index}', tmp_path / f'restored-{index}'
        write_series_world(expected, version, index)
        assert dragonbackup('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(expected, out)
        assert not problems, f'snapshot {index}: {summary}: {problems[:5]}'

    # Stores from before jump chains were the only kind name a diff's version alone ("D:7");
    # its base is read from the diff itself, so both engines restore them the same.
    import gzip
    import re
    for payload in (store / 'snapshots').rglob('*.gz'):
        text = gzip.decompress(payload.read_bytes()).decode()
        payload.write_bytes(gzip.compress(re.sub(r'"D:(\d+):\d+"', r'"D:\1"', text).encode()))
    for run in (dragonbackup, _java_cli) if _java_available() else (dragonbackup,):
        out = tmp_path / f'legacy-{run.__name__}'
        assert run('--store', str(store), 'restore', str(count - 1), str(out)).returncode == 0
        problems, summary = compare(expected, out)
        assert not problems, f'{run.__name__}, legacy refs: {summary}: {problems[:5]}'


def _java_available():
    from java_parity import CLI_JAR
    return CLI_JAR.exists()


def _java_cli(*args):
    from java_parity import java_command, java_env
    return subprocess.run([*java_command(), '-q', *args], env=java_env(), capture_output=True, text=True)


def _engine_params():
    from java_parity import CLI_JAR
    return ['python', pytest.param('java', marks=pytest.mark.skipif(not CLI_JAR.exists(), reason='Java CLI not built'))]


@pytest.mark.parametrize('engine', _engine_params())
def test_environment_backup_and_restore_via_cli(tmp_path, engine):
    """Environment snapshots: game files are backed up (worlds and backup stores are not)
    and restore byte-exactly (with each engine)."""
    dragonbackup = globals()['dragonbackup'] if engine == 'python' else _java_cli
    env = tmp_path / 'game'
    (env / 'mods').mkdir(parents=True)
    (env / 'mods' / 'somemod-1.0.jar').write_bytes(bytes(range(256)) * 40)
    (env / 'config').mkdir()
    (env / 'config' / 'somemod.cfg').write_text('enabled=true\n')
    (env / 'options.txt').write_text('fov:70\n')
    world = env / 'saves' / 'World'
    write_world(world, corpus_versions()[0], 'a')
    store = tmp_path / 'store'
    proc = dragonbackup('--store', str(store), 'backup', str(world), '--environment', str(env),
                    '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    (env / 'config' / 'somemod.cfg').write_text('enabled=false\n')
    (env / 'mods' / 'somemod-1.0.jar').unlink()
    (env / 'mods' / 'othermod.jar').write_bytes(b'new')
    proc = dragonbackup('--store', str(store), 'backup', str(world), '--environment', str(env),
                    '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr

    env_store = store.parent / '_environments' / 'game'  # sibling of the world store by default
    assert dragonbackup('--store', str(env_store), 'verify', 'all', '--deep').returncode == 0
    out = tmp_path / 'restored-env'
    assert dragonbackup('--store', str(env_store), 'restore', '0', str(out)).returncode == 0
    assert (out / 'config' / 'somemod.cfg').read_text() == 'enabled=true\n'
    assert (out / 'mods' / 'somemod-1.0.jar').read_bytes() == bytes(range(256)) * 40
    assert not (out / 'mods' / 'othermod.jar').exists()
    assert not (out / 'saves').exists(), 'worlds must not be part of environment snapshots'


def _java_cli_small_heap(*args):
    """The Java CLI with a heap far smaller than the large file: it must never hold it whole."""
    from java_parity import java_command, java_env
    java, *rest = java_command()
    return subprocess.run([java, '-Xmx96m', *rest, *args], env=java_env(), capture_output=True, text=True)


def _part_count(store: Path) -> int:
    import sqlite3
    with sqlite3.connect(store / 'store.db') as conn:
        return conn.execute('SELECT COUNT(*) FROM file_parts').fetchone()[0]


@pytest.mark.parametrize('engine', _engine_params())
def test_large_files_are_stored_in_parts(tmp_path, engine):
    """Files of 64 MiB or more are stored in 8 MiB parts and never held whole (the Java engine
    runs with a 96 MB heap): a changed byte stores one new part, an unchanged file nothing;
    restores are byte-exact with both engines, verify --deep finds a damaged part, and a large
    file or a world inside an environment gets a warning. That world keeps chunk-level
    storage, and restore-files rebuilds its region files."""
    from dragonbackup.large_files import PART_SIZE, THRESHOLD
    from java_parity import CLI_JAR
    if not CLI_JAR.exists():
        pytest.skip('Java CLI not built')
    own = globals()['dragonbackup'] if engine == 'python' else _java_cli_small_heap
    other = _java_cli if engine == 'python' else globals()['dragonbackup']
    env = tmp_path / 'game'
    (env / 'config').mkdir(parents=True)
    (env / 'config' / 'a.cfg').write_text('a=1\n')
    write_world(env / 'world backup 1', corpus_versions()[0], 'a')  # an old copy left in the folder
    big = bytearray(os.urandom(THRESHOLD + PART_SIZE + 1000))  # 10 parts, the last one short
    (env / 'world-old.zip').write_bytes(big)
    world = tmp_path / 'world'
    write_world(world, corpus_versions()[0], 'a')
    store = tmp_path / 'store'
    env_store = tmp_path / '_environments' / 'game'

    def backup():
        proc = own('--store', str(store), 'backup', str(world), '--environment', str(env), '--environment-name', 'game')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return proc.stderr

    out = backup()
    original = bytes(big)
    assert 'world-old.zip (0.08 GB) is backed up in parts' in out
    assert 'world backup 1/ holds a world' in out
    assert _part_count(env_store) == 10
    from dragonbackup.snapshot_v2 import load_snapshot_v2
    from dragonbackup.store_v2 import BackupStoreV2
    s = BackupStoreV2(env_store)
    try:
        assert any(k.startswith('world backup 1/region/') for k in load_snapshot_v2(s, 0)['regions'])
    finally:
        s.close()
    big[4 * PART_SIZE + 5] ^= 0xFF
    (env / 'world-old.zip').write_bytes(big)
    out = backup()
    assert _part_count(env_store) == 11, 'only the changed part is stored again'
    assert 'world backup 1/ holds a world' not in out, 'warned once'
    backup()
    assert _part_count(env_store) == 11, 'an unchanged large file stores nothing'

    for cli in (own, other):
        assert cli('--store', str(env_store), 'verify', 'all', '--deep').returncode == 0
        for snapshot, expected in ((0, original), (2, bytes(big))):
            restored = tmp_path / f'restored-{snapshot}-{cli.__name__}'
            proc = cli('--store', str(env_store), 'restore', str(snapshot), str(restored))
            assert proc.returncode == 0, proc.stdout + proc.stderr
            assert (restored / 'world-old.zip').read_bytes() == expected
            assert (restored / 'config' / 'a.cfg').read_text() == 'a=1\n'
            problems, summary = compare(env / 'world backup 1', restored / 'world backup 1', exact=True)
            assert not problems, f'{summary}: {problems[:5]}'
        picked = tmp_path / f'picked-{cli.__name__}'
        proc = cli('--store', str(env_store), 'restore-files', '2', str(picked), '--path', 'world backup 1/region')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(env / 'world backup 1' / 'region', picked / 'world backup 1' / 'region', exact=True)
        assert not problems, f'{summary}: {problems[:5]}'
        assert not (picked / 'config').exists()

    import sqlite3
    with sqlite3.connect(env_store / 'store.db') as conn:
        conn.execute("UPDATE file_parts SET data = zeroblob(length(data)) WHERE rowid = (SELECT MIN(rowid) FROM file_parts)")
    for cli in (own, other):
        proc = cli('--store', str(env_store), 'verify', 'all', '--deep')
        assert proc.returncode != 0, 'a damaged part must fail verify --deep'


@pytest.mark.parametrize('engine', _engine_params())
def test_short_region_files_restore_byte_exact(tmp_path, engine):
    """Region files too short to hold a chunk (crash leftovers, truncated copies) or with a
    chunk cut off are backed up as ordinary files and come back with their exact bytes, also
    when they turn into readable region files or back."""
    dragonbackup = globals()['dragonbackup'] if engine == 'python' else _java_cli
    chunk = sorted((CORPUS / corpus_versions()[0] / 'chunks').glob('*.bin'))[0].read_bytes()
    world, store = tmp_path / 'world', tmp_path / 'store'
    region = world / 'region'
    region.mkdir(parents=True)

    def real_region(path):
        writer = RegionFileWriter(path)
        writer.add_chunk(0, 0, chunk, timestamp=1700000000)
        writer.add_chunk(1, 0, chunk, timestamp=1700000001)
        writer.finalize()

    def damaged_region(path):  # the second chunk is cut off
        real_region(path)
        data = path.read_bytes()
        path.write_bytes(data[:len(data) - 4096 + len(chunk) // 2])

    def backup(damaged):
        proc = dragonbackup('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert f'region/{damaged} could not be read as a region file' in proc.stderr
        return {p.name: p.read_bytes() for p in region.iterdir()}

    # 0: zero bytes, garbage, an all-zero file cut off inside its timestamp table, a short
    # file with one timestamp, a header-only file and a real region file
    (region / 'r.0.0.mca').write_bytes(b'')
    (region / 'r.0.1.mca').write_bytes(bytes(range(100)))
    (region / 'r.0.2.mca').write_bytes(bytes(7300))
    (region / 'r.0.3.mca').write_bytes(bytes(4096) + b'\x65\x00\x00\x01' + bytes(3196))
    (region / 'r.0.4.mca').write_bytes(bytes(8192))
    real_region(region / 'r.0.5.mca')
    damaged_region(region / 'r.0.6.mca')
    real_region(region / 'r.0.7.mca')
    expected = [backup('r.0.6.mca')]
    # 1: a short file becomes a real region file and the real one is truncated
    real_region(region / 'r.0.2.mca')
    (region / 'r.0.5.mca').write_bytes((region / 'r.0.5.mca').read_bytes()[:5000])
    # and a damaged file is repaired while a readable one is damaged
    real_region(region / 'r.0.6.mca')
    damaged_region(region / 'r.0.7.mca')
    expected.append(backup('r.0.7.mca'))

    assert dragonbackup('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, files in enumerate(expected):
        out = tmp_path / f'restored-{index}'
        proc = dragonbackup('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        restored = {p.name: p.read_bytes() for p in (out / 'region').iterdir()}
        assert sorted(restored) == sorted(files)
        for name, data in files.items():
            if len(data) < 8192 or name in (('r.0.6.mca',), ('r.0.7.mca',))[index]:
                assert restored[name] == data, f'snapshot {index}: {name}'
        if index == 1:
            problems, summary = compare(world, out, exact=True)
            assert not problems, f'{summary}: {problems[:5]}'
        proc = dragonbackup('--store', str(store), 'validate', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr


@pytest.mark.parametrize('engine', _engine_params())
def test_unchanged_snapshot_shares_the_previous_payload(tmp_path, engine):
    """A snapshot identical to the previous one points at its payload file instead of
    writing the same references again; later snapshots and restores are unaffected."""
    import json
    dragonbackup = globals()['dragonbackup'] if engine == 'python' else _java_cli
    world, store = tmp_path / 'world', tmp_path / 'store'
    write_world(world, corpus_versions()[0], 'a')
    for step in range(3):
        if step == 2:
            write_world(world, corpus_versions()[0], 'b')
        proc = dragonbackup('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    manifests = [json.loads(p.read_text()) for p in sorted((store / 'snapshots').glob('*.json'),
                                                             key=lambda p: int(p.stem.rsplit('_', 1)[1]))]
    assert manifests[1]['payload_file'] == manifests[0]['payload_file']
    assert manifests[1]['stats']['manifest_payload_size'] == 0
    assert manifests[2]['payload_file'] != manifests[0]['payload_file']
    assert len(list((store / 'snapshots' / 'payloads').glob('*.payload.json.gz'))) == 2
    assert dragonbackup('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, side in ((1, 'a'), (2, 'b')):
        expected, out = tmp_path / f'expected-{index}', tmp_path / f'restored-{index}'
        write_world(expected, corpus_versions()[0], side)
        assert dragonbackup('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(expected, out, exact=True)
        assert not problems, f'{summary}: {problems[:5]}'
