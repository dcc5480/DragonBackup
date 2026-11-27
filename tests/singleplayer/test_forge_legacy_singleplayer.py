"""Singleplayer end-to-end test on real Forge 1.6.4 and 1.5.2 clients (test autopilot).

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_forge_legacy_singleplayer.py -v -s

These versions have no /setblock; the change the restore must undo is the world time.
"""
import time

import pytest

from harness.client import TestClient, built_forge_legacy_autopilot_jar, install_world
from harness.server import TestServer, built_forge_legacy_mod_jar
from harness.world import day_time

FORGE = {'1.6.4': '1.6.4-9.11.1.1345', '1.5.2': '1.5.2-7.8.1.738'}
WORLD = 'SpLegacy'


@pytest.mark.parametrize('mc_version', sorted(FORGE))
def test_legacy_forge_singleplayer_backup_and_restore(tmp_path, mc_version):
    gen = TestServer(tmp_path / 'gen', mc_version, loader='vanilla')
    with gen:
        gen.command('save-all')
        time.sleep(3)
    client = TestClient(tmp_path / 'client', mc_version,
                        [built_forge_legacy_mod_jar(mc_version), built_forge_legacy_autopilot_jar(mc_version)],
                        dragonbackup_config=TestServer.engine_config(), loader='forge', loader_version=FORGE[mc_version])
    client.prepare()
    world = install_world(gen.world, client.saves, WORLD, cheats=True)

    client.start()
    try:
        client.open_world(WORLD)
        time.sleep(3)
        client.command('time set 1234')
        time.sleep(1)
        mark = client.command('dragonbackup start')
        result = client.wait_log(r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED', timeout=900, start=mark)
        assert 'complete' in result, result

        # The world closes to a screen saying it is being restored, the restored world is swapped in and opened
        # again; the game itself stays open.
        client.command('time set 20000')
        client.command('dragonbackup restore 0')
        mark = client.command('dragonbackup restore confirm')
        client.wait_log(r'\[Autopilot\] event left', timeout=900, start=mark)
        client.wait_log(r'Deferred restore swap completed', timeout=300, start=mark)
        # The swap ran on its own thread once the world had saved and closed, the restore screen drawn meanwhile.
        client.wait_log(r'The world saved and closed \d+ ms after the restore asked to leave it', timeout=60, start=mark)
        client.wait_log(r'The restore swap after the world closed took \d+ ms', timeout=60, start=mark)
        client.wait_log(r'\[Autopilot\] event joined', timeout=300, start=mark)
        assert client.process.poll() is None, 'the game closed during the restore'
        # A screen saying the world is being restored, never the title screen, until the world
        # reopens (older versions flash it while opening a world, as they always do).
        assert not client.lines_since(mark, r'\[Autopilot\] event title_screen', until=r'Opening the restored world'), \
            'the title screen showed during the restore'
        assert 1234 <= day_time(world) < 1234 + 20 * 120
        client.leave_world()
    finally:
        client.quit()
