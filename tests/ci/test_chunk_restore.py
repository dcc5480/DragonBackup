"""restore-chunks: restore a chunk rectangle from a snapshot into an existing world."""
import shutil

import pytest
from conftest import corpus_versions

from compare_worlds import _chunks
from dragonbackup.nbt import Int, compress_nbt_container, decompress_nbt_container, parse_nbt, serialize_nbt
from test_end_to_end import dragonbackup as python_cli, write_world

VERSION = '1.14.1'


def java_cli(*args):
    import subprocess
    from java_parity import java_command, java_env
    return subprocess.run([*java_command(), '-q', *args], env=java_env(), capture_output=True, text=True)


def _engines():
    from java_parity import CLI_JAR
    java = pytest.param('java', marks=pytest.mark.skipif(not CLI_JAR.exists(), reason='Java CLI not built'))
    return ['python', java]


@pytest.fixture(params=_engines())
def dragonbackup(request):
    """The CLI of each engine; both must behave the same."""
    return python_cli if request.param == 'python' else java_cli


def backed_up_worlds(tmp_path, dragonbackup):
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    assert dragonbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    shutil.rmtree(world)
    write_world(world, VERSION, 'b')
    assert dragonbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    old = tmp_path / 'old'
    write_world(old, VERSION, 'a')
    return store, world, old


def set_level(world, **fields):
    path = world / 'level.dat'
    raw, container = decompress_nbt_container(path.read_bytes())
    name, root = parse_nbt(raw, compressed=False)
    root['Data'].update(fields)
    path.write_bytes(compress_nbt_container(serialize_nbt(name, root, compress=False), container))


def test_chunk_range_restores_only_the_range(tmp_path, dragonbackup):
    store, world, old = backed_up_worlds(tmp_path, dragonbackup)
    before = _chunks(world / 'region' / 'r.0.0.mca')
    proc = dragonbackup('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '3,0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = _chunks(world / 'region' / 'r.0.0.mca')
    expected_old = _chunks(old / 'region' / 'r.0.0.mca')
    for coord in set(after) | set(before):
        if coord[1] == 0 and coord[0] <= 3:
            assert after.get(coord) == expected_old.get(coord), coord
        else:
            assert after.get(coord) == before.get(coord), coord
    assert list(tmp_path.glob('world.chunk-restore-backup-*'))


def test_refuses_chunks_from_newer_minecraft(tmp_path, dragonbackup):
    store, world, _ = backed_up_worlds(tmp_path, dragonbackup)
    set_level(world, DataVersion=Int(100))  # pretend the world is older than the snapshot
    proc = dragonbackup('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '1,0')
    assert proc.returncode == 3 and 'newer Minecraft version' in proc.stderr  # 3: refused, --force overrides
    assert dragonbackup('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '1,0',
                    '--force').returncode == 0


def test_refuses_conflicting_forge_id_maps(tmp_path, dragonbackup):
    store, world, _ = backed_up_worlds(tmp_path, dragonbackup)
    set_level(world, DataVersion=Int(99999))
    # Give the snapshot's level.dat and the target different block ids for the same number.
    raw, container = decompress_nbt_container((world / 'level.dat').read_bytes())
    name, root = parse_nbt(raw, compressed=False)
    root['FML'] = {'ItemData': [{'K': '\x01somemod:ore', 'V': Int(900)}]}
    (world / 'level.dat').write_bytes(compress_nbt_container(serialize_nbt(name, root, compress=False), container))
    assert dragonbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0  # snapshot 2
    root['FML'] = {'ItemData': [{'K': '\x01othermod:pipe', 'V': Int(900)}]}
    (world / 'level.dat').write_bytes(compress_nbt_container(serialize_nbt(name, root, compress=False), container))
    proc = dragonbackup('--store', str(store), 'restore-chunks', '2', str(world), '--from', '0,0', '--to', '0,0')
    assert proc.returncode == 3 and 'id maps differ' in proc.stderr


def _move_to_26_layout(world):
    """Minecraft 26.1 keeps the overworld in dimensions/minecraft/overworld/."""
    target = world / 'dimensions' / 'minecraft' / 'overworld'
    target.mkdir(parents=True)
    for folder in ('region', 'entities', 'poi'):
        if (world / folder).exists():
            shutil.move(str(world / folder), str(target / folder))


def test_dimension_names_find_the_26_layout(tmp_path, dragonbackup):
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    _move_to_26_layout(world)
    assert dragonbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    shutil.rmtree(world)
    write_world(world, VERSION, 'b')
    _move_to_26_layout(world)
    old = tmp_path / 'old'
    write_world(old, VERSION, 'a')
    region = world / 'dimensions' / 'minecraft' / 'overworld' / 'region' / 'r.0.0.mca'
    before = _chunks(region)
    proc = dragonbackup('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '0,0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = _chunks(region)
    assert after.get((0, 0)) == _chunks(old / 'region' / 'r.0.0.mca').get((0, 0))
    assert all(after.get(c) == before.get(c) for c in set(after) | set(before) if c != (0, 0))
    proc = dragonbackup('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '0,0',
                    '--dimension', 'the_nether')
    assert proc.returncode == 1 and 'no chunks of dimension the_nether' in proc.stderr


def test_version_check_uses_the_level_dat_of_each_save_folder(tmp_path, dragonbackup):
    """In a multi-folder snapshot (Bukkit) there is no level.dat at the top: the check must
    read the one in the save folder that holds the dimension."""
    store, bundle = tmp_path / 'store', tmp_path / 'bundle'
    write_world(bundle / 'survival', VERSION, 'a')
    assert dragonbackup('--store', str(store), 'backup', str(bundle), '--no-environment').returncode == 0
    set_level(bundle / 'survival', DataVersion=Int(100))
    proc = dragonbackup('--store', str(store), 'restore-chunks', '0', str(bundle), '--from', '0,0', '--to', '0,0')
    assert proc.returncode != 0 and 'newer Minecraft version' in proc.stderr, proc.stdout + proc.stderr


@pytest.mark.parametrize('dimension, keys, expected', [
    ('overworld', ['region/r.0.0.mca', 'DIM-1/region/r.0.0.mca'], 'region'),
    ('the_nether', ['region/r.0.0.mca', 'DIM-1/region/r.0.0.mca'], 'DIM-1/region'),
    ('minecraft:the_end', ['dimensions/minecraft/the_end/region/r.0.0.mca'], 'dimensions/minecraft/the_end/region'),
    ('mymod:mining', ['dimensions/mymod/mining/region/r.1.0.mca'], 'dimensions/mymod/mining/region'),
    # Bukkit before 26.1: one save folder per dimension
    ('the_nether', ['survival/region/r.0.0.mca', 'survival_nether/DIM-1/region/r.0.0.mca'], 'survival_nether/DIM-1/region'),
    ('overworld', ['survival/region/r.0.0.mca', 'survival_nether/DIM-1/region/r.0.0.mca'], 'survival/region'),
    ('DIM7/region', [], 'DIM7/region'),
])
def test_dimension_resolution(tmp_path, dimension, keys, expected):
    from dragonbackup.chunk_restore import resolve_region_dir
    assert resolve_region_dir({k: {} for k in keys}, tmp_path, dimension) == expected


def test_ambiguous_dimension_is_refused(tmp_path):
    from dragonbackup.chunk_restore import ChunkRestoreError, resolve_region_dir
    with pytest.raises(ChunkRestoreError, match='several world folders'):
        resolve_region_dir({'survival/region/r.0.0.mca': {}, 'lobby/region/r.0.0.mca': {}}, tmp_path, 'overworld')


def _make_external(region_path, x, z):
    """Move chunk (x, z) of a region into c.<x>.<z>.mcc, as Minecraft does with chunks too
    large for the region file; returns the .mcc path and its content."""
    from dragonbackup.region import RegionFile
    from dragonbackup.restore_v2 import RegionFileWriter
    region = RegionFile(region_path)
    blobs = {}
    for cx in range(32):
        for cz in range(32):
            raw = region.get_chunk_raw(cx, cz)
            if raw:
                blobs[(cx, cz)] = (raw[0], region.timestamps[cx + cz * 32])
    blob, stamp = blobs[(x, z)]
    mcc = region_path.parent / f'c.{x}.{z}.mcc'  # region r.0.0: absolute = local coordinates
    mcc.write_bytes(blob[5:])
    blobs[(x, z)] = (b'\x00\x00\x00\x01' + bytes([blob[4] | 0x80]), stamp)
    writer = RegionFileWriter(region_path)
    for (cx, cz), (b, ts) in blobs.items():
        writer.add_chunk(cx, cz, b, timestamp=ts)
    writer.finalize()
    return mcc, blob[5:]


def test_oversized_chunks_bring_back_their_mcc_file(tmp_path, dragonbackup):
    """Chunks too large for the region file live in c.<x>.<z>.mcc; restoring one puts its
    file back, and restoring a normal chunk over one removes the stale file."""
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    region = world / 'region' / 'r.0.0.mca'
    mcc, content = _make_external(region, 2, 0)
    assert dragonbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    snapshot_entry = _chunks(region)[(2, 0)]

    # The live world wrote the chunk back into the region file and dropped the .mcc.
    shutil.rmtree(world)
    write_world(world, VERSION, 'a')
    proc = dragonbackup('--store', str(store), 'restore-chunks', '0', str(world), '--from', '2,0', '--to', '2,0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert _chunks(region)[(2, 0)] == snapshot_entry
    assert mcc.read_bytes() == content

    # Now the other way: a snapshot with the chunk in the region file, a world with an .mcc.
    store2 = tmp_path / 'store2'
    shutil.rmtree(world)
    write_world(world, VERSION, 'a')
    assert dragonbackup('--store', str(store2), 'backup', str(world), '--no-environment').returncode == 0
    normal = _chunks(region)[(2, 0)]
    _make_external(region, 2, 0)
    proc = dragonbackup('--store', str(store2), 'restore-chunks', '0', str(world), '--from', '2,0', '--to', '2,0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert _chunks(region)[(2, 0)] == normal
    assert not mcc.exists()
    assert list(tmp_path.glob('world.chunk-restore-backup-*/region/c.2.0.mcc')), 'the stale file is backed up'

    # A full restore and deep verification handle the external chunk too.
    assert dragonbackup('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    out = tmp_path / 'restored'
    assert dragonbackup('--store', str(store), 'restore', '0', str(out)).returncode == 0
    assert (out / 'region' / 'c.2.0.mcc').read_bytes() == content


def test_chunks_moving_in_and_out_of_mcc_files_back_up_exactly(tmp_path, dragonbackup):
    from compare_worlds import compare
    store, world = tmp_path / 'store', tmp_path / 'world'
    expected = []
    for index, external in enumerate((False, True, True, False)):
        if world.exists():
            shutil.rmtree(world)
        write_world(world, VERSION, 'ab'[index % 2])
        if external:
            _make_external(world / 'region' / 'r.0.0.mca', 2, 0)
        snap = tmp_path / f'expected-{index}'
        shutil.copytree(world, snap)
        expected.append(snap)
        proc = dragonbackup('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    assert dragonbackup('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, snap in enumerate(expected):
        out = tmp_path / f'restored-{index}'
        assert dragonbackup('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(snap, out)
        assert not problems, f'snapshot {index}: {summary}: {problems[:5]}'


def test_oversized_chunks_are_stored_as_chunks(tmp_path, dragonbackup):
    """Store format 5: an oversized chunk's .mcc contents are stored as the chunk itself
    (diffed like any chunk when it changes), not as a copy of the file."""
    import json
    import sqlite3
    from compare_worlds import compare
    from dragonbackup.snapshot_v2 import load_payload_file
    store, world = tmp_path / 'store', tmp_path / 'world'
    expected = []
    for index, side in enumerate('ab'):
        if world.exists():
            shutil.rmtree(world)
        write_world(world, VERSION, side)
        _make_external(world / 'region' / 'r.0.0.mca', 2, 0)
        expected.append(tmp_path / f'expected-{index}')
        shutil.copytree(world, expected[-1])
        proc = dragonbackup('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        proc = dragonbackup('--store', str(store), 'validate', str(index), str(world))
        assert proc.returncode == 0, proc.stdout + proc.stderr

    conn = sqlite3.connect(store / 'store.db')
    assert not conn.execute("SELECT 1 FROM files WHERE path LIKE '%.mcc'").fetchall()
    full_rows = conn.execute('SELECT version FROM chunks c JOIN regions r ON r.region_id = c.region_id '
                             "WHERE r.path = 'region/r.0.0.mca' AND cx = 2 AND cz = 0 AND is_diff = 0").fetchall()
    conn.close()
    assert full_rows == [(0,)], 'the changed oversized chunk is a diff (or a re-save), not a new full copy'
    for index in range(2):
        manifest = json.loads(next((store / 'snapshots').glob(f'*_{index}.json')).read_text())
        payload = load_payload_file(store / 'snapshots', manifest['payload_file'])
        assert payload['regions']['region/r.0.0.mca']['_ext'] == ['2,0']
        assert 'region/c.2.0.mcc' not in payload['other_files']

    assert dragonbackup('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, snap in enumerate(expected):
        out = tmp_path / f'restored-{index}'
        assert dragonbackup('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(snap, out)
        assert not problems, f'snapshot {index}: {summary}: {problems[:5]}'
