"""Environment backups and restores in singleplayer, on real Fabric, NeoForge and Forge clients.

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_environment_singleplayer.py -v -s

An environment restore replaces files the running game has loaded (mods, configs), so the
game closes completely and a helper swaps the files in after the process exits.
"""
import os
import subprocess
import sys
import time

import pytest

from harness import fetch
from harness.client import TestClient, built_autopilot_jar, install_world
from harness.server import REPO, TestServer, built_fabric_mod_jar
from harness.world import block_at
from harness.server import fabric_api_jar_for
from test_fabric_singleplayer import fresh_world
from test_forge_family_singleplayer import client_mods

sys.path.insert(0, str(REPO / 'tests' / 'server'))
from test_fabric_server import wait_for_restore_state  # noqa: E402

WORLD = 'SpTest'
X, Y, Z = 3, 100, 3
TARGETS = [('fabric', '1.21.11'), ('fabric', '26.3'), ('neoforge', '1.21.1'), ('neoforge', '26.3'),
           ('forge', '1.20.1')]


def dragonbackup_cli(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    return subprocess.run([sys.executable, '-m', 'dragonbackup', *args], env=env, capture_output=True, text=True)


def make_client(tmp_path, loader, mc_version):
    if loader == 'fabric':
        mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version),
                built_autopilot_jar(mc_version)]
    else:
        mods = client_mods(loader, mc_version)
    return TestClient(tmp_path / 'client', mc_version, mods, dragonbackup_config=TestServer.engine_config(),
                      loader=loader)


@pytest.mark.parametrize('loader,mc_version', TARGETS, ids=[f'{l}-{v}' for l, v in TARGETS])
def test_singleplayer_environment_backup_and_restore(tmp_path, loader, mc_version):
    client = make_client(tmp_path, loader, mc_version)
    client.prepare()
    install_world(fresh_world(tmp_path, mc_version), client.saves, WORLD, cheats=True)
    root = client.root
    (root / 'config' / 'marker_a.txt').write_text('v1\n')
    (root / 'mods' / 'extra-notes.txt').write_text('kept in snapshot 0\n')

    client.start()
    try:
        client.open_world(WORLD)
        client.command('forceload add 0 0')
        client.command(f'setblock {X} {Y} {Z} minecraft:gold_block')
        mark = client.command('dragonbackup start env')
        result = client.wait_log(r'Environment backup #\d+ complete|failed', timeout=900, start=mark)
        assert 'fail' not in result.lower(), result

        env_store = next((root / 'dragon_backups' / '_environments').iterdir())
        contents = tmp_path / 'env-snapshot-0'
        proc = dragonbackup_cli('--store', str(env_store), 'restore', '0', str(contents))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (contents / 'config' / 'marker_a.txt').exists()
        assert not (contents / 'saves').exists(), 'the saves folder leaked into the environment snapshot'
        assert not (contents / 'dragon_backups').exists(), 'the backups leaked into the environment snapshot'

        # Change the environment; the restore must undo exactly these changes.
        (root / 'config' / 'marker_a.txt').write_text('v2\n')
        (root / 'config' / 'marker_b.txt').write_text('new after snapshot\n')
        (root / 'mods' / 'extra-notes.txt').unlink()

        client.command('dragonbackup restore env 0')
        client.command('dragonbackup restore confirm')
        client.wait_exit(timeout=900)  # the mod closes the whole game
        state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        client.quit()

    assert (root / 'config' / 'marker_a.txt').read_text() == 'v1\n'
    assert not (root / 'config' / 'marker_b.txt').exists()
    assert (root / 'mods' / 'extra-notes.txt').read_text() == 'kept in snapshot 0\n'
    # Worlds and backups are not part of the environment and must survive the swap.
    assert block_at(client.saves / WORLD, X, Y, Z) == 'minecraft:gold_block'
    world_store = root / 'dragon_backups' / WORLD
    for store in (world_store, env_store):
        proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
        assert proc.returncode == 0, (store, proc.stdout + proc.stderr)
    # backupAllWorldsBeforeEnvironmentRestore: the world was backed up before the swap.
    listing = dragonbackup_cli('--store', str(world_store), 'list').stdout
    assert 'Pre-restore' in listing, listing

    # The game starts again on the restored environment and opens the world.
    client.start()
    try:
        client.open_world(WORLD)
        time.sleep(1)
        client.leave_world()
    finally:
        client.quit()
