"""Singleplayer end-to-end tests on real Forge 1.7.10, 1.8.9, 1.10.2 and 1.12.2 clients (test autopilot).

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_forge_singleplayer.py -v -s
"""
import re
import time

import pytest

from harness.client import (TestClient, built_forge_1102_autopilot_jar, built_forge_1122_autopilot_jar,
                            built_forge_1710_autopilot_jar, install_world)
from harness.server import TestServer, built_forge_1102_mod_jar, built_forge_1122_mod_jar, built_forge_1710_mod_jar
from harness.world import block_at, day_time, level_data

TARGETS = {
    '1.7.10': ('1.7.10-10.13.4.1614', built_forge_1710_mod_jar, built_forge_1710_autopilot_jar),
    '1.8.9': ('1.8.9-11.15.1.2318-1.8.9', lambda: built_forge_1102_mod_jar('1.8.9'),
              lambda: built_forge_1102_autopilot_jar('1.8.9')),
    '1.10.2': ('1.10.2-12.18.3.2511', built_forge_1102_mod_jar, built_forge_1102_autopilot_jar),
    '1.12.2': ('1.12.2-14.23.5.2860', built_forge_1122_mod_jar, built_forge_1122_autopilot_jar),
}
GOLD_BLOCK, DIAMOND_BLOCK = '#41', '#57'
WORLD = 'SpForge'


@pytest.mark.parametrize('mc_version', sorted(TARGETS))
def test_forge_singleplayer_backup_and_restore(tmp_path, mc_version):
    forge, mod, autopilot = TARGETS[mc_version]
    gen = TestServer(tmp_path / 'gen', mc_version, loader='vanilla')
    with gen:
        gen.command('save-all')
        time.sleep(3)
    client = TestClient(tmp_path / 'client', mc_version, [mod(), autopilot()],
                        dragonbackup_config=TestServer.engine_config(), loader='forge', loader_version=forge)
    client.prepare()
    world = install_world(gen.world, client.saves, WORLD, cheats=True)
    spawn = level_data(world)
    x, y, z = int(spawn['SpawnX']) + 3, int(spawn['SpawnY']) + 20, int(spawn['SpawnZ']) + 3

    client.start()
    try:
        client.open_world(WORLD)
        time.sleep(3)
        client.command(f'setblock {x} {y} {z} minecraft:gold_block')
        client.command('time set 1234')
        time.sleep(1)
        mark = client.command('dragonbackup start')
        result = client.wait_log(r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED', timeout=900, start=mark)
        assert 'complete' in result, result
        time.sleep(2)
        with client._lock:
            assert any('[CHAT]' in l and 'ackup' in l for l in client.lines[mark:]), 'no backup chat message'

        # The world closes to a screen saying it is being restored, the restored world is swapped in and opened
        # again; the game itself stays open.
        client.command(f'setblock {x} {y} {z} minecraft:diamond_block')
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
        assert block_at(world, x, y, z) == GOLD_BLOCK, 'restore did not swap in snapshot 0'
        assert 1234 <= day_time(world) < 1234 + 20 * 120
        # Packets the old connection had passed on ran while the world was still there.
        stale = client.lines_since(mark, r'Error executing task')
        assert mc_version == '1.7.10' or not stale, f'{len(stale)} packets ran after the world was left'
        client.leave_world()
    finally:
        client.quit()

    client.start()
    try:
        mark = client.line_count()
        client.open_world(WORLD)
        client.leave_world()
        with client._lock:
            errors = [l for l in client.lines[mark:] if re.search(r"Couldn't load chunk|Failed to load|corrupt", l)]
        assert not errors, errors[:5]
    finally:
        client.quit()


@pytest.mark.parametrize('mc_version', ['1.8.9', '1.10.2', '1.12.2'])
def test_a_reopened_world_disconnected_at_once_is_opened_again(tmp_path, mc_version):
    """Some mods handle their first packet before the game has made the player, and on a slow
    join the connection fails: a world a restore reopened that is disconnected within a
    minute is opened once more, not left on the game's "disconnected" screen."""
    forge, mod, autopilot = TARGETS[mc_version]
    gen = TestServer(tmp_path / 'gen', mc_version, loader='vanilla')
    with gen:
        gen.command('save-all')
        time.sleep(3)
    client = TestClient(tmp_path / 'client', mc_version, [mod(), autopilot()],
                        dragonbackup_config=TestServer.engine_config(), loader='forge', loader_version=forge)
    client.prepare()
    world = install_world(gen.world, client.saves, WORLD, cheats=True)
    client.start()
    try:
        client.open_world(WORLD)
        time.sleep(3)
        client.command('time set 1234')
        time.sleep(1)
        mark = client.command('dragonbackup start')
        assert 'complete' in client.wait_log(r'Backup #\d+ complete|Backup failed', timeout=900, start=mark)
        client.command('time set 20000')
        client.request('drop_next_join')
        client.command('dragonbackup restore 0')
        mark = client.command('dragonbackup restore confirm')
        client.wait_log(r'\[Autopilot\] event dropping the connection', timeout=600, start=mark)
        dropped = client.wait_log(r'opening it once more', timeout=300, start=mark)
        # The drop's own "left" (and on older versions a title screen flash) follow; then it joins again.
        deadline = time.time() + 300
        while time.time() < deadline and len(client.lines_since(mark, r'\[Autopilot\] event joined')) < 2:
            assert client.process.poll() is None, 'the game closed'
            time.sleep(1)
        assert dropped and len(client.lines_since(mark, r'\[Autopilot\] event joined')) >= 2, 'not opened again'
        stay = client.line_count()
        time.sleep(5)
        assert client.process.poll() is None, 'the game closed'
        assert len(client.lines_since(mark, r'Opening the restored world')) == 2
        assert not client.lines_since(stay, r'\[Autopilot\] event (left|title_screen)'), 'the world did not stay open'
        assert 1234 <= day_time(world) < 1234 + 20 * 120
        client.leave_world()
    finally:
        client.quit()
