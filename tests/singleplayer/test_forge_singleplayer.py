"""Singleplayer end-to-end test on a real Forge 1.7.10 client (test autopilot).

    MCBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_forge_singleplayer.py -v -s
"""
import re
import time

from harness.client import TestClient, built_forge_1710_autopilot_jar, install_world
from harness.server import TestServer, built_forge_1710_mod_jar
from harness.world import block_at, level_data

FORGE = '1.7.10-10.13.4.1614'
GOLD_BLOCK, DIAMOND_BLOCK = '#41', '#57'
WORLD = 'SpForge'


def test_forge_1710_singleplayer_backup_and_restore(tmp_path):
    gen = TestServer(tmp_path / 'gen', '1.7.10', loader='vanilla')
    with gen:
        gen.command('save-all')
        time.sleep(3)
    client = TestClient(tmp_path / 'client', '1.7.10',
                        [built_forge_1710_mod_jar(), built_forge_1710_autopilot_jar()],
                        mcbackup_config=TestServer.engine_config(), loader='forge', loader_version=FORGE)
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
        mark = client.command('mcbackup start')
        result = client.wait_log(r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED', timeout=900, start=mark)
        assert 'complete' in result, result
        time.sleep(2)
        with client._lock:
            assert any('[CHAT]' in l and 'ackup' in l for l in client.lines[mark:]), 'no backup chat message'

        # The world closes to the title screen, the restored world is swapped in and opened
        # again; the game itself stays open.
        client.command(f'setblock {x} {y} {z} minecraft:diamond_block')
        client.command('mcbackup restore 0')
        mark = client.command('mcbackup restore confirm')
        client.wait_log(r'\[Autopilot\] event left', timeout=900, start=mark)
        client.wait_log(r'Deferred restore swap completed', timeout=300, start=mark)
        client.wait_log(r'\[Autopilot\] event joined', timeout=300, start=mark)
        assert client.process.poll() is None, 'the game closed during the restore'
        assert block_at(world, x, y, z) == GOLD_BLOCK, 'restore did not swap in snapshot 0'
        assert 1234 <= int(level_data(world)['DayTime']) < 1234 + 20 * 120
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
