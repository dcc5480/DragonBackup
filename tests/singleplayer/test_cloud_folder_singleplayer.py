"""The game folder in a folder a sync tool keeps in the cloud (iCloud Drive, OneDrive, Google
Drive, Dropbox), with the backups in it too (backupStore's default): an in-game backup and
restore there; and the same with the world made online-only first (where the sync tool can),
so the world copy before the backup reads files the sync tool downloads.

    DRAGONBACKUP_CLIENT_TESTS=1 DRAGONBACKUP_CLOUD_FOLDERS=FOLDER[:FOLDER...] \\
        python -m pytest tests/singleplayer/test_cloud_folder_singleplayer.py -v -s

Each FOLDER (os.pathsep between them) is an empty folder inside a synced one; what the test
writes there is removed after. Skipped without DRAGONBACKUP_CLOUD_FOLDERS.
"""
import os
import shutil
import time
from pathlib import Path

import pytest

from cloud_evict import Evictor, online_only
from harness.client import TestClient, built_autopilot_jar, install_world
from harness.server import TestServer, built_fabric_mod_jar, fabric_api_jar_for
from harness.world import block_at
from java_cli import cli
from test_fabric_singleplayer import chat_after, fresh_world

FOLDERS = [Path(f) for f in os.environ.get('DRAGONBACKUP_CLOUD_FOLDERS', '').split(os.pathsep) if f]
MC_VERSION = '1.21.11'
WORLD = 'CloudTest'
X, Y, Z = 3, 100, 3


@pytest.mark.skipif(not FOLDERS, reason='set DRAGONBACKUP_CLOUD_FOLDERS to folders in synced ones')
@pytest.mark.parametrize('online_only_world', [False, True], ids=['local', 'online-only'])
@pytest.mark.parametrize('folder', FOLDERS, ids=[f.parent.name.split('-')[0] for f in FOLDERS])
def test_backup_and_restore_with_the_game_folder_in_the_cloud(tmp_path, folder, online_only_world):
    root = folder.resolve() / 'game'
    assert not root.exists(), f'{root} is left from another run'
    mods = [built_fabric_mod_jar(MC_VERSION), fabric_api_jar_for(MC_VERSION), built_autopilot_jar(MC_VERSION)]
    client = TestClient(root, MC_VERSION, mods, dragonbackup_config=TestServer.engine_config())
    try:
        client.prepare()
        install_world(fresh_world(tmp_path, MC_VERSION), client.saves, WORLD, cheats=True)
        world = client.saves / WORLD
        note = ''
        if online_only_world:
            evicted, total, why = Evictor(tmp_path).evict(world, 1800)
            if not evicted:
                pytest.skip(f'{folder.name}: {why or "no file of the world could be made online-only"}')
            note = f'{evicted}/{total} files online-only'

        client.start()
        try:
            client.open_world(WORLD)
            if online_only_world:
                files = [p for p in world.rglob('*') if p.is_file() and p.stat().st_size > 0]
                note += f', {sum(online_only(p) for p in files)} still when the world opened'
            client.command('forceload add 0 0')
            client.command(f'setblock {X} {Y} {Z} minecraft:gold_block')
            time.sleep(1)
            mark = client.command('dragonbackup start')
            result = client.wait_log(r'Backup (succeeded|failed)|Backup task failed', timeout=1800, start=mark)
            assert 'succeeded' in result, f'{result} ({note})'
            assert chat_after(client, mark, r'backup'), 'no backup message reached the player chat'

            client.command(f'setblock {X} {Y} {Z} minecraft:diamond_block')
            client.command('dragonbackup restore 0')
            mark = client.command('dragonbackup restore confirm')
            client.wait_log(r'\[Autopilot\] event left', timeout=1800, start=mark)
            client.wait_log(r'Deferred restore swap completed', timeout=600, start=mark)
            client.wait_log(r'\[Autopilot\] event joined', timeout=600, start=mark)
            assert client.process.poll() is None, 'the game closed during the restore'
            assert block_at(world, X, Y, Z) == 'minecraft:gold_block', 'restore did not swap in snapshot 0'
            client.leave_world()
        finally:
            client.quit()
        stores = [p.parent for p in (root / 'dragon_backups').rglob('store.db')]
        assert stores, 'no store in the game folder'
        for store in stores:
            proc = cli('--store', str(store), 'verify', 'all', '--deep')
            assert proc.returncode == 0, proc.stdout + proc.stderr
        print(f'{folder.name}: {note or "world local"}; {len(stores)} store(s) verified')
    finally:
        shutil.rmtree(root, ignore_errors=True)
