"""End-to-end tests of the Forge 1.7.10, 1.8.9, 1.10.2 and 1.12.2 mods on real headless Forge servers.

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_forge_server.py -v
"""
import glob
import json
import os
import subprocess
import sys
import time

import pytest

from harness.server import REPO, TestServer, built_forge_1102_mod_jar, built_forge_1122_mod_jar, built_forge_1710_mod_jar
from harness.world import block_at, day_time, level_data, read_chunk

TARGETS = {
    '1.7.10': {'forge_version': '1.7.10-10.13.4.1614-1.7.10', 'mod': built_forge_1710_mod_jar, 'pig': 'Pig'},
    '1.8.9': {'forge_version': '1.8.9-11.15.1.2318-1.8.9', 'mod': lambda: built_forge_1102_mod_jar('1.8.9'), 'pig': 'Pig'},
    '1.10.2': {'forge_version': '1.10.2-12.18.3.2511', 'mod': built_forge_1102_mod_jar, 'pig': 'Pig'},
    '1.12.2': {'forge_version': '1.12.2-14.23.5.2860', 'mod': built_forge_1122_mod_jar, 'pig': 'minecraft:pig'},
}
GOLD_BLOCK, DIAMOND_BLOCK = '#41', '#57'
BACKUP_DONE = r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED|crashed'


def dragonbackup_cli(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    return subprocess.run([sys.executable, '-m', 'dragonbackup', *args], env=env, capture_output=True, text=True)


def make_server(root, mc_version, **kwargs):
    target = TARGETS[mc_version]
    return TestServer(root, mc_version, loader='forge', forge_version=target['forge_version'],
                      mods=[target['mod']()], dragonbackup_config=TestServer.engine_config(), **kwargs)


def spawn_marker(server):
    """A spot in the always-loaded spawn chunks (these versions have no /forceload)."""
    server.command('save-all')  # 1.7.10 writes level.dat on first save
    time.sleep(3)
    spawn = level_data(server.world)
    return int(spawn['SpawnX']) + 3, int(spawn['SpawnY']) + 20, int(spawn['SpawnZ']) + 3


def wait_for_restore_state(root, statuses, timeout=600):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for path in glob.glob(str(root.parent / 'dragonbackup_restore_state_*.json')):
            try:
                state = json.loads(open(path).read())
            except (OSError, ValueError):
                continue
            if state.get('status') in statuses:
                return state
        time.sleep(1)
    raise TimeoutError(f'restore state never reached {statuses}')


@pytest.mark.parametrize('mc_version', sorted(TARGETS))
def test_backup_captures_unsaved_changes_and_restores_in_game(tmp_path, mc_version):
    server = make_server(tmp_path / 'server', mc_version)
    server.prepare()
    server.start()
    try:
        x, y, z = spawn_marker(server)
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        server.command(f"summon {TARGETS[mc_version]['pig']} {x + 0.5} {y + 1} {z + 0.5} "
                       '{CustomName:"dragonbackup_test",NoAI:1b,PersistenceRequired:1b,Rotation:[33.0f,0.0f]}')
        server.command('time set 1234')
        # No save-all: the mod itself must flush this state before copying the world.
        mark = server.line_count()
        server.command('dragonbackup start')
        result = server.wait_for_log(BACKUP_DONE, timeout=900, start=mark)
        assert 'complete' in result, result

        store = next((server.root / 'dragon_backups').glob('*/store.db')).parent
        restored = tmp_path / 'restored'
        proc = dragonbackup_cli('--store', str(store), 'restore', '0', str(restored))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert block_at(restored, x, y, z) == GOLD_BLOCK
        chunk = read_chunk(restored, x >> 4, z >> 4)
        pigs = [e for e in chunk['Level'].get('Entities', []) if e.get('CustomName') == 'dragonbackup_test']
        assert len(pigs) == 1 and type(pigs[0]['Rotation'][0]).__name__ == 'Float'
        assert 1234 <= day_time(restored) < 1234 + 20 * 120

        # Restore snapshot 0 in game: the server stops and a helper swaps the world back.
        server.command(f'setblock {x} {y} {z} minecraft:diamond_block')
        server.command('dragonbackup restore 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        state = wait_for_restore_state(server.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()

    assert block_at(server.world, x, y, z) == GOLD_BLOCK
    assert dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    restarted = TestServer(server.root, mc_version, loader='forge', forge_version=server.forge_version,
                           properties=dict(server.properties))
    restarted.start()
    try:
        assert 'nknown' not in restarted.command('dragonbackup list')
        assert 'nknown' not in restarted.command('dbackup list'), 'the /dbackup alias is missing'
    finally:
        restarted.stop()


@pytest.mark.parametrize('mc_version', sorted(TARGETS))
def test_environment_restore(tmp_path, mc_version):
    server = make_server(tmp_path / 'server', mc_version, properties={'level-name': 'survival'})
    server.prepare()
    root = server.root
    (root / 'config').mkdir(exist_ok=True)
    (root / 'config' / 'marker_a.txt').write_text('v1\n')
    (root / 'mods' / 'extra-notes.txt').write_text('kept in snapshot 0\n')
    server.start()
    try:
        x, y, z = spawn_marker(server)
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        mark = server.line_count()
        server.command('dragonbackup start env')
        result = server.wait_for_log(r'Environment backup #\d+ complete|failed', timeout=900, start=mark)
        assert 'fail' not in result.lower(), result
        env_store = next((root / 'dragon_backups' / '_environments').iterdir())
        contents = tmp_path / 'env-snapshot-0'
        proc = dragonbackup_cli('--store', str(env_store), 'restore', '0', str(contents))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (contents / 'config' / 'marker_a.txt').exists()
        assert not (contents / 'survival').exists(), 'the world folder leaked into the environment snapshot'

        (root / 'config' / 'marker_a.txt').write_text('v2\n')
        (root / 'config' / 'marker_b.txt').write_text('new after snapshot\n')
        (root / 'mods' / 'extra-notes.txt').unlink()
        server.command('dragonbackup restore env 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()

    assert (root / 'config' / 'marker_a.txt').read_text() == 'v1\n'
    assert not (root / 'config' / 'marker_b.txt').exists()
    assert (root / 'mods' / 'extra-notes.txt').read_text() == 'kept in snapshot 0\n'
    assert block_at(server.world, x, y, z) == GOLD_BLOCK
    for store in (root / 'dragon_backups' / 'survival', env_store):
        proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
        assert proc.returncode == 0, (store, proc.stdout + proc.stderr)
    restarted = TestServer(root, mc_version, loader='forge', forge_version=server.forge_version,
                           properties=dict(server.properties))
    restarted.start()
    try:
        assert 'nknown' not in restarted.command('dragonbackup list environment')
    finally:
        restarted.stop()
