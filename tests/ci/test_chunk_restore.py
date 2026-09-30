"""restore-chunks: restore a chunk rectangle from a snapshot into an existing world."""
import shutil

import pytest
from conftest import corpus_versions

from compare_worlds import _chunks
from mcbackup.nbt import Int, compress_nbt_container, decompress_nbt_container, parse_nbt, serialize_nbt
from test_end_to_end import mcbackup as python_cli, write_world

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
def mcbackup(request):
    """The CLI of each engine; both must behave the same."""
    return python_cli if request.param == 'python' else java_cli


def backed_up_worlds(tmp_path, mcbackup):
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    assert mcbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    shutil.rmtree(world)
    write_world(world, VERSION, 'b')
    assert mcbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    old = tmp_path / 'old'
    write_world(old, VERSION, 'a')
    return store, world, old


def set_level(world, **fields):
    path = world / 'level.dat'
    raw, container = decompress_nbt_container(path.read_bytes())
    name, root = parse_nbt(raw, compressed=False)
    root['Data'].update(fields)
    path.write_bytes(compress_nbt_container(serialize_nbt(name, root, compress=False), container))


def test_chunk_range_restores_only_the_range(tmp_path, mcbackup):
    store, world, old = backed_up_worlds(tmp_path, mcbackup)
    before = _chunks(world / 'region' / 'r.0.0.mca')
    proc = mcbackup('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '3,0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = _chunks(world / 'region' / 'r.0.0.mca')
    expected_old = _chunks(old / 'region' / 'r.0.0.mca')
    for coord in set(after) | set(before):
        if coord[1] == 0 and coord[0] <= 3:
            assert after.get(coord) == expected_old.get(coord), coord
        else:
            assert after.get(coord) == before.get(coord), coord
    assert list(tmp_path.glob('world.chunk-restore-backup-*'))


def test_refuses_chunks_from_newer_minecraft(tmp_path, mcbackup):
    store, world, _ = backed_up_worlds(tmp_path, mcbackup)
    set_level(world, DataVersion=Int(100))  # pretend the world is older than the snapshot
    proc = mcbackup('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '1,0')
    assert proc.returncode != 0 and 'newer Minecraft version' in proc.stderr
    assert mcbackup('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '1,0',
                    '--force').returncode == 0


def test_refuses_conflicting_forge_id_maps(tmp_path, mcbackup):
    store, world, _ = backed_up_worlds(tmp_path, mcbackup)
    set_level(world, DataVersion=Int(99999))
    # Give the snapshot's level.dat and the target different block ids for the same number.
    raw, container = decompress_nbt_container((world / 'level.dat').read_bytes())
    name, root = parse_nbt(raw, compressed=False)
    root['FML'] = {'ItemData': [{'K': '\x01somemod:ore', 'V': Int(900)}]}
    (world / 'level.dat').write_bytes(compress_nbt_container(serialize_nbt(name, root, compress=False), container))
    assert mcbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0  # snapshot 2
    root['FML'] = {'ItemData': [{'K': '\x01othermod:pipe', 'V': Int(900)}]}
    (world / 'level.dat').write_bytes(compress_nbt_container(serialize_nbt(name, root, compress=False), container))
    proc = mcbackup('--store', str(store), 'restore-chunks', '2', str(world), '--from', '0,0', '--to', '0,0')
    assert proc.returncode != 0 and 'id maps differ' in proc.stderr
