"""Back up two versions of a world, restore, and require a byte-exact match.

Worlds are assembled from the corpus: version A holds the '.a' side of every chunk
pair, version B the '.b' side, plus unchanged chunks, an empty region file, NBT files
and a binary file. Everything runs through the real CLI.
"""
import contextlib
import os
import shutil
import sqlite3
import struct
from collections import defaultdict
from pathlib import Path

import pytest
from conftest import CORPUS, cli, corpus_versions, payload as load_payload

from compare_worlds import compare
from mcdata.region import RegionFileWriter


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


@pytest.mark.parametrize('version', corpus_versions())
def test_backup_restore_is_byte_exact(tmp_path, version):
    store, world = tmp_path / 'store', tmp_path / 'world'
    for side in 'ab':
        if world.exists():
            import shutil
            shutil.rmtree(world)
        write_world(world, version, side)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr

    proc = cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr

    for snapshot, side in ((0, 'a'), (1, 'b')):
        expected = tmp_path / f'expected-{side}'
        write_world(expected, version, side)
        out = tmp_path / f'restored-{snapshot}'
        proc = cli('--store', str(store), 'restore', str(snapshot), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(expected, out, exact=True)
        assert not problems, f'{summary}: {problems[:5]}'

        # Validation must pass against the restored world (slow path: region bytes differ).
        proc = cli('--store', str(store), 'validate', str(snapshot), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr


def test_validation_detects_corrupted_store(tmp_path):
    import sqlite3
    version = corpus_versions()[0]
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, version, 'a')
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    out = tmp_path / 'restored'
    assert cli('--store', str(store), 'restore', '0', str(out)).returncode == 0

    conn = sqlite3.connect(store / 'store.db')
    rowid, data = conn.execute('SELECT rowid, data FROM chunks LIMIT 1').fetchone()
    raw = bytearray(__import__('zlib').decompress(data[5:]))
    raw[-2] ^= 0x01  # flip one bit inside the NBT payload
    comp = __import__('zlib').compress(bytes(raw), 6)
    conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?',
                 (struct.pack('>I', len(comp) + 1) + data[4:5] + comp, rowid))
    conn.commit()
    conn.close()
    assert cli('--store', str(store), 'verify', '0').returncode == 0  # rows still exist
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode != 0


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
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr

    # At least one diff must be based on another diff (a multi-layer chain): the manifests
    # name each diff's base ("D:version:base").
    conn = sqlite3.connect(store / 'store.db')
    diffs = {(path, x, z, v) for path, x, z, v in conn.execute(
        'SELECT r.path, c.cx, c.cz, c.version FROM chunks c JOIN regions r ON r.region_id = c.region_id '
        'WHERE c.is_diff = 1')}
    layered = 0
    for index in range(count):
        for region, chunks in load_payload(store, index)['regions'].items():
            for key, ref in chunks.items():
                if isinstance(ref, str) and ref.startswith('D:'):
                    x, z = map(int, key.split(','))
                    layered += (region, x, z, int(ref.split(':')[2])) in diffs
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

    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index in range(count):
        expected, out = tmp_path / f'expected-{index}', tmp_path / f'restored-{index}'
        write_series_world(expected, version, index)
        assert cli('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(expected, out)
        assert not problems, f'snapshot {index}: {summary}: {problems[:5]}'

    # A manifest naming a diff by its version alone ("D:7", no base) still restores: the
    # base is read from the diff itself.
    import gzip
    import re
    for payload in (store / 'snapshots').rglob('*.gz'):
        text = gzip.decompress(payload.read_bytes()).decode()
        payload.write_bytes(gzip.compress(re.sub(r'"D:(\d+):\d+"', r'"D:\1"', text).encode()))
    out = tmp_path / 'legacy'
    assert cli('--store', str(store), 'restore', str(count - 1), str(out)).returncode == 0
    problems, summary = compare(expected, out)
    assert not problems, f'legacy refs: {summary}: {problems[:5]}'


def test_environment_backup_and_restore_via_cli(tmp_path):
    """Environment snapshots: game files are backed up (worlds and backup stores are not)
    and restore byte-exactly."""
    env = tmp_path / 'game'
    (env / 'mods').mkdir(parents=True)
    (env / 'mods' / 'somemod-1.0.jar').write_bytes(bytes(range(256)) * 40)
    (env / 'config').mkdir()
    (env / 'config' / 'somemod.cfg').write_text('enabled=true\n')
    (env / 'options.txt').write_text('fov:70\n')
    world = env / 'saves' / 'World'
    write_world(world, corpus_versions()[0], 'a')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--environment', str(env),
                    '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    (env / 'config' / 'somemod.cfg').write_text('enabled=false\n')
    (env / 'mods' / 'somemod-1.0.jar').unlink()
    (env / 'mods' / 'othermod.jar').write_bytes(b'new')
    proc = cli('--store', str(store), 'backup', str(world), '--environment', str(env),
                    '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr

    env_store = store.parent / '_environments' / 'game'  # sibling of the world store by default
    assert cli('--store', str(env_store), 'verify', 'all', '--deep').returncode == 0
    out = tmp_path / 'restored-env'
    # Mods and scripts run code: without --confirm the restore stops with a warning, writing nothing.
    for refused in (cli('--store', str(env_store), 'restore', '0', str(out)),
                    cli('--store', str(store), 'restore', '1', str(tmp_path / 'restored-world'), '--restore-environment')):
        assert refused.returncode == 1, refused.stdout + refused.stderr
        assert 'Run the same command again with --confirm' in refused.stderr, refused.stderr
    assert not out.exists() and not (tmp_path / 'restored-world').exists()
    assert cli('--store', str(env_store), 'restore', '0', str(out), '--confirm').returncode == 0
    assert (out / 'config' / 'somemod.cfg').read_text() == 'enabled=true\n'
    assert (out / 'mods' / 'somemod-1.0.jar').read_bytes() == bytes(range(256)) * 40
    assert not (out / 'mods' / 'othermod.jar').exists()
    assert not (out / 'saves').exists(), 'worlds must not be part of environment snapshots'


def _cli_small_heap(*args):
    """The CLI with a heap far smaller than the large file: it must never hold it whole."""
    return cli(*args, jvm_args=('-Xmx96m',))


def _part_count(store: Path) -> int:
    import sqlite3
    with sqlite3.connect(store / 'store.db') as conn:
        return conn.execute('SELECT COUNT(*) FROM file_parts').fetchone()[0]


PART_SIZE, THRESHOLD = 8 << 20, 64 << 20  # LargeFiles.java


def test_large_files_are_stored_in_parts(tmp_path):
    """Files of 64 MiB or more are stored in 8 MiB parts and never held whole (the engine
    runs with a 96 MB heap): a changed byte stores one new part, an unchanged file nothing;
    restores are byte-exact, verify --deep finds a damaged part, and a large file or a world
    inside an environment gets a warning. That world keeps chunk-level storage, and
    restore-files rebuilds its region files."""
    own = _cli_small_heap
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
    assert any(k.startswith('world backup 1/region/') for k in load_payload(env_store, 0)['regions'])
    big[4 * PART_SIZE + 5] ^= 0xFF
    (env / 'world-old.zip').write_bytes(big)
    out = backup()
    assert _part_count(env_store) == 11, 'only the changed part is stored again'
    assert 'world backup 1/ holds a world' not in out, 'warned once'
    backup()
    assert _part_count(env_store) == 11, 'an unchanged large file stores nothing'

    assert own('--store', str(env_store), 'verify', 'all', '--deep').returncode == 0
    for snapshot, expected in ((0, original), (2, bytes(big))):
        restored = tmp_path / f'restored-{snapshot}'
        proc = own('--store', str(env_store), 'restore', str(snapshot), str(restored), '--confirm')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (restored / 'world-old.zip').read_bytes() == expected
        assert (restored / 'config' / 'a.cfg').read_text() == 'a=1\n'
        problems, summary = compare(env / 'world backup 1', restored / 'world backup 1', exact=True)
        assert not problems, f'{summary}: {problems[:5]}'
    picked = tmp_path / 'picked'
    proc = own('--store', str(env_store), 'restore-files', '2', str(picked), '--path', 'world backup 1/region')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    problems, summary = compare(env / 'world backup 1' / 'region', picked / 'world backup 1' / 'region', exact=True)
    assert not problems, f'{summary}: {problems[:5]}'
    assert not (picked / 'config').exists()

    import sqlite3
    with sqlite3.connect(env_store / 'store.db') as conn:
        conn.execute("UPDATE file_parts SET data = zeroblob(length(data)) WHERE rowid = (SELECT MIN(rowid) FROM file_parts)")
    proc = own('--store', str(env_store), 'verify', 'all', '--deep')
    assert proc.returncode != 0, 'a damaged part must fail verify --deep'


def test_short_region_files_restore_byte_exact(tmp_path):
    """Region files too short to hold a chunk (crash leftovers, truncated copies) or with a
    chunk cut off are backed up as ordinary files and come back with their exact bytes, also
    when they turn into readable region files or back."""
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
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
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

    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, files in enumerate(expected):
        out = tmp_path / f'restored-{index}'
        proc = cli('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        restored = {p.name: p.read_bytes() for p in (out / 'region').iterdir()}
        assert sorted(restored) == sorted(files)
        for name, data in files.items():
            if len(data) < 8192 or name in (('r.0.6.mca',), ('r.0.7.mca',))[index]:
                assert restored[name] == data, f'snapshot {index}: {name}'
        if index == 1:
            problems, summary = compare(world, out, exact=True)
            assert not problems, f'{summary}: {problems[:5]}'
        proc = cli('--store', str(store), 'validate', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr


def test_operators_are_told_once_of_a_damaged_region_file(tmp_path):
    """The mods show the "Warning: world:" lines in chat: a region file with a chunk cut off is
    named in the backup that finds it, not in each one after; short leftovers of a crash never."""
    chunk = sorted((CORPUS / corpus_versions()[0] / 'chunks').glob('*.bin'))[0].read_bytes()
    world, store = tmp_path / 'world', tmp_path / 'store'
    (world / 'region').mkdir(parents=True)
    (world / 'level.dat').write_bytes(b'level')

    def write(name, damaged=False):
        path = world / 'region' / name
        writer = RegionFileWriter(path)
        writer.add_chunk(0, 0, chunk, timestamp=1700000000)
        writer.add_chunk(1, 0, chunk, timestamp=1700000001)
        writer.finalize()
        if damaged:
            data = path.read_bytes()
            path.write_bytes(data[:len(data) - 4096 + len(chunk) // 2])

    def told():
        copy = tmp_path / 'copy'  # deleted by the backup, as the mods' temp copies are
        shutil.copytree(world, copy)
        proc = cli('mod-backup', '--world-path', str(world), '--store-path', str(store), '--restore-path', str(copy), '--validate')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return [line for line in proc.stderr.splitlines() if line.startswith('Warning: world: ')]

    write('r.0.0.mca')
    write('r.0.1.mca')
    (world / 'region' / 'r.0.2.mca').write_bytes(b'')
    assert told() == []
    write('r.0.0.mca', damaged=True)
    line, = told()
    assert '1 damaged region file(s) backed up as they are: region/r.0.0.mca.' in line and 'restore chunks' in line
    assert told() == [], 'told already'
    write('r.0.1.mca', damaged=True)
    line, = told()
    assert 'r.0.1.mca' in line and 'r.0.0.mca' not in line
    write('r.0.0.mca')
    assert told() == []
    write('r.0.0.mca', damaged=True)
    line, = told()
    assert 'r.0.0.mca' in line and 'r.0.1.mca' not in line


@pytest.mark.parametrize('table', ['chunks', 'files'])
def test_a_restore_names_what_is_damaged_in_the_store(tmp_path, table):
    """A byte changed in the store (a failing disk) in something stored whole: SQLite does not
    see it, so only the recorded hash does. Restores of the world and of the chunk say so."""
    chunk = sorted((CORPUS / corpus_versions()[0] / 'chunks').glob('*.bin'))[0].read_bytes()
    world, store = tmp_path / 'world', tmp_path / 'store'
    (world / 'region').mkdir(parents=True)
    (world / 'level.dat').write_bytes(b'level')
    (world / 'data.bin').write_bytes(bytes(range(256)) * 8)
    writer = RegionFileWriter(world / 'region' / 'r.0.0.mca')
    writer.add_chunk(0, 0, chunk, timestamp=1700000000)
    writer.add_chunk(1, 0, chunk, timestamp=1700000001)
    writer.finalize()
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    assert cli('--store', str(store), 'restore', '0', str(tmp_path / 'sound')).returncode == 0
    with contextlib.closing(sqlite3.connect(store / 'store.db')) as conn, conn:
        where = 'cx = 0' if table == 'chunks' else "path = 'data.bin'"
        rowid, data = conn.execute(f'SELECT rowid, data FROM {table} WHERE {where}').fetchone()
        middle = len(data) // 2
        conn.execute(f'UPDATE {table} SET data = ? WHERE rowid = ?', (data[:middle] + bytes([data[middle] ^ 1]) + data[middle + 1:], rowid))
    proc = cli('--store', str(store), 'restore', '0', str(tmp_path / 'damaged'))
    assert proc.returncode != 0, 'damage was restored as if it were sound'
    named = 'chunk region/r.0.0.mca:0,0 v0' if table == 'chunks' else 'file data.bin v0'
    assert named in proc.stdout + proc.stderr and 'damaged' in proc.stdout + proc.stderr
    if table == 'chunks':
        assert cli('--store', str(store), 'restore-chunks', '0', str(world), '--from', '1,0', '--to', '1,0').returncode == 0
        before = (world / 'region' / 'r.0.0.mca').read_bytes()
        proc = cli('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '0,0')
        assert proc.returncode != 0 and 'damaged' in proc.stdout + proc.stderr
        assert (world / 'region' / 'r.0.0.mca').read_bytes() == before


def test_unchanged_snapshot_shares_the_previous_payload(tmp_path):
    """A snapshot identical to the previous one points at its payload file instead of
    writing the same references again; later snapshots and restores are unaffected."""
    import json
    world, store = tmp_path / 'world', tmp_path / 'store'
    write_world(world, corpus_versions()[0], 'a')
    for step in range(3):
        if step == 2:
            write_world(world, corpus_versions()[0], 'b')
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    manifests = [json.loads(p.read_text()) for p in sorted((store / 'snapshots').glob('*.json'),
                                                             key=lambda p: int(p.stem.rsplit('_', 1)[1]))]
    assert manifests[1]['payload_file'] == manifests[0]['payload_file']
    assert manifests[1]['stats']['manifest_payload_size'] == 0
    assert manifests[2]['payload_file'] != manifests[0]['payload_file']
    assert len(list((store / 'snapshots' / 'payloads').glob('*.payload.json.gz'))) == 2
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, side in ((1, 'a'), (2, 'b')):
        expected, out = tmp_path / f'expected-{index}', tmp_path / f'restored-{index}'
        write_world(expected, corpus_versions()[0], side)
        assert cli('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(expected, out, exact=True)
        assert not problems, f'{summary}: {problems[:5]}'


def test_snapshots_record_what_their_diffs_would_take_whole(tmp_path):
    """Each snapshot records its diffed chunks' and files' size stored whole: what a backup
    with diffs off adds instead (exactly, for chunks)."""
    import shutil
    from storeinfo import added_without_diffs, manifest
    version = '1.14.1'
    added = {}
    for name, extra in (('diffs', []), ('whole', ['--disable-diffs'])):
        store, world = tmp_path / name, tmp_path / 'world'
        for side in 'ab':
            shutil.rmtree(world, ignore_errors=True)
            write_world(world, version, side)
            proc = cli('--store', str(store), 'backup', str(world), '--no-environment', *extra)
            assert proc.returncode == 0, proc.stdout + proc.stderr
        added[name] = manifest(store, 1)['stats']
    diffs, whole = added['diffs'], added['whole']
    assert diffs['diff_chunks'] > 0 and diffs['diff_chunks_size'] < diffs['diff_chunks_whole_size']
    assert diffs['diff_chunks_whole_size'] + diffs['updated_chunks_size'] == whole['updated_chunks_size']
    assert whole['diff_chunks_whole_size'] == whole['diff_files_whole_size'] == 0
    assert added_without_diffs(diffs) == added_without_diffs(whole), (diffs, whole)
    proc = cli('--store', str(tmp_path / 'diffs'), 'stats')
    assert proc.returncode == 0 and 'Without diffs:  about' in proc.stdout, proc.stdout + proc.stderr
