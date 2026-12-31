"""Game folder backups and restores in singleplayer, on real Fabric, NeoForge and Forge clients.

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_environment_singleplayer.py -v -s

A game folder restore replaces files the running game has loaded (mods, configs), so the
game closes completely and a helper swaps the files in after the process exits.
"""
import hashlib
import json
import subprocess
import sys
import time
import zipfile

import pytest

from harness.client import TestClient, built_autopilot_jar, install_world
from harness.server import REPO, TestServer, built_fabric_mod_jar
from harness.world import block_at
from harness.server import fabric_api_jar_for
from test_fabric_singleplayer import fresh_world
from test_forge_family_singleplayer import client_mods

sys.path.insert(0, str(REPO / 'tests' / 'server'))
from test_fabric_server import kept_by_restore, wait_for_restore_state  # noqa: E402
from java_cli import cli

WORLD = 'SpTest'
X, Y, Z = 3, 100, 3
TARGETS = [('fabric', '1.21.11'), ('fabric', '26.4.1'), ('neoforge', '1.21.1'), ('neoforge', '26.4.1'),
           ('forge', '1.20.1')]


def dragonbackup_cli(*args):
    return cli(*args)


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
    (root / 'launcher-set.txt').write_text('set up for this start\n')

    client.start()
    try:
        client.open_world(WORLD)
        client.command('forceload add 0 0')
        client.command(f'setblock {X} {Y} {Z} minecraft:gold_block')
        mark = client.command('dragonbackup start gamefolder')
        result = client.wait_log(r'Game folder backup #\d+ complete|failed', timeout=900, start=mark)
        assert 'fail' not in result.lower(), result

        env_store = next((root / 'dragon_backups' / '_gamefolders').iterdir())
        contents = tmp_path / 'env-snapshot-0'
        proc = dragonbackup_cli('--store', str(env_store), 'restore', '0', str(contents), '--confirm')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (contents / 'config' / 'marker_a.txt').exists()
        assert not (contents / 'saves').exists(), 'the saves folder leaked into the game folder snapshot'
        assert not (contents / 'dragon_backups').exists(), 'the backups leaked into the game folder snapshot'

        # Change the game folder; the restore must undo exactly these changes.
        (root / 'config' / 'marker_a.txt').write_text('v2\n')
        (root / 'config' / 'marker_b.txt').write_text('new after snapshot\n')
        (root / 'mods' / 'extra-notes.txt').unlink()

        client.command('dragonbackup restore gamefolder 0')
        client.command('dragonbackup restore confirm')
        client.wait_exit(timeout=900)  # the mod closes the whole game
        (root / 'launcher-set.txt').unlink()  # as a launcher removes what it set up for the start
        state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        client.quit()

    assert (root / 'config' / 'marker_a.txt').read_text() == 'v1\n'
    assert any(k.startswith('mods/') and k.endswith('.jar') for k in kept_by_restore(state)), 'the mods were written again'
    assert not (root / 'config' / 'marker_b.txt').exists()
    assert not (root / 'launcher-set.txt').exists() and state['removed_on_close'] == ['launcher-set.txt']
    assert (root / 'mods' / 'extra-notes.txt').read_text() == 'kept in snapshot 0\n'
    # Worlds and backups are not part of the game folder and must survive the swap.
    assert block_at(client.saves / WORLD, X, Y, Z) == 'minecraft:gold_block'
    world_store = root / 'dragon_backups' / WORLD
    for store in (world_store, env_store):
        proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
        assert proc.returncode == 0, (store, proc.stdout + proc.stderr)
    # backupAllWorldsBeforeGameFolderRestore: the world was backed up before the swap.
    listing = dragonbackup_cli('--store', str(world_store), 'list').stdout
    assert 'Pre-restore' in listing, listing

    # The game starts again on the restored game folder and opens the world.
    client.start()
    try:
        client.open_world(WORLD)
        told = client.wait_log(r'The restore did not put these back.*launcher-set\.txt\. The backup.s copies are in', timeout=60)
        assert 'mods' not in told.split('copies are in')[0], told
        time.sleep(1)
        client.leave_world()
    finally:
        client.quit()


RECOMPRESS_TARGETS = [('fabric', '26.4.1'), ('forge', '1.20.1')]


def filler_jar(path, entries=400):
    """A library jar of distinct, compressible entries (1 MiB each): enough for recompression
    to take a while at low priority, so quitting the game cuts it off."""
    base = (b'public static final ResourceLocation getBlockState minecraft:stone {"parent": ' * 16000)[:1 << 20]
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as z:
        for i in range(entries):
            k = (i * 7919) % len(base)
            z.writestr(f'lib/data/{i}.bin', b'%d\n' % i + base[k:] + base[:k])


def recompressing(store) -> bool:
    """Whether a recompress-jars process is running on this store."""
    # ww: into a pipe, Linux's ps cuts each line to 80 columns.
    out = subprocess.run(['ps', '-axww', '-o', 'command'], capture_output=True, text=True).stdout
    return any('recompress-jars' in line and str(store) in line for line in out.splitlines())


@pytest.mark.skipif(sys.platform == 'win32', reason='looks for the process with ps')
@pytest.mark.parametrize('loader,mc_version', RECOMPRESS_TARGETS, ids=[f'{l}-{v}' for l, v in RECOMPRESS_TARGETS])
def test_jar_recompression_stops_with_the_game_and_goes_on_next_time(tmp_path, loader, mc_version):
    """After a first game-folder backup the mod recompresses its jars in the background; the
    game quitting stops that at once (nothing left running, the store intact), and the next
    session's backup finishes it."""
    client = make_client(tmp_path, loader, mc_version)
    client.prepare()
    install_world(fresh_world(tmp_path, mc_version), client.saves, WORLD, cheats=True)
    root = client.root
    filler_jar(root / 'config' / 'filler-library.jar')
    want = hashlib.sha256((root / 'config' / 'filler-library.jar').read_bytes()).hexdigest()

    client.start()
    try:
        client.open_world(WORLD)
        mark = client.command('dragonbackup start gamefolder')
        result = client.wait_log(r'Game folder backup #\d+ complete|failed', timeout=900, start=mark)
        assert 'fail' not in result.lower(), result
        env_store = next((root / 'dragon_backups' / '_gamefolders').iterdir())
        deadline = time.time() + 60
        while not recompressing(env_store) and time.time() < deadline:
            time.sleep(0.2)
        assert recompressing(env_store), 'no recompression started after the backup'
    finally:
        client.quit()
    deadline = time.time() + 30
    while recompressing(env_store) and time.time() < deadline:
        time.sleep(0.5)
    assert not recompressing(env_store), 'recompression went on after the game closed'

    left = json.loads(dragonbackup_cli('--store', str(env_store), 'recompress-jars', '--json', '--seconds', '0').stdout.strip())
    assert left['groups_left'] > 0, ('the game closed after recompression had finished', left)
    proc = dragonbackup_cli('--store', str(env_store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr

    client.start()
    try:
        client.open_world(WORLD)
        mark = client.command('dragonbackup start gamefolder')
        result = client.wait_log(r'Game folder backup #\d+ complete|failed', timeout=900, start=mark)
        assert 'fail' not in result.lower(), result
        client.wait_log(r'Jars recompressed in .*"groups_left":0', timeout=600, start=mark)
        client.leave_world()
    finally:
        client.quit()

    done = json.loads(dragonbackup_cli('--store', str(env_store), 'recompress-jars', '--json').stdout.strip())
    assert done['groups'] == 0 and done['groups_left'] == 0, done
    proc = dragonbackup_cli('--store', str(env_store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    out = tmp_path / 'restored-env'
    proc = dragonbackup_cli('--store', str(env_store), 'restore', '0', str(out), '--confirm')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert hashlib.sha256((out / 'config' / 'filler-library.jar').read_bytes()).hexdigest() == want
