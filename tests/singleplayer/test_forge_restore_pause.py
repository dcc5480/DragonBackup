"""The restore screen pauses the world on real Forge 1.5.2-1.12.2 clients (test autopilot).

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_forge_restore_pause.py -v -s

Before 1.14 a paused integrated server runs none of the mod's tasks, so while a restore is
prepared the server thread runs only the restore's (ServerHold) and the screen pauses the game.
"""
import time

import pytest

from harness.client import TestClient, built_forge_legacy_autopilot_jar, install_world
from harness.server import TestServer, built_forge_legacy_mod_jar, held_lock
from harness.world import day_time
from test_forge_legacy_singleplayer import FORGE as LEGACY
from test_forge_singleplayer import TARGETS

VERSIONS = {**{v: (f, m, a) for v, (f, m, a) in TARGETS.items()},
            **{v: (f, lambda v=v: built_forge_legacy_mod_jar(v), lambda v=v: built_forge_legacy_autopilot_jar(v))
               for v, f in LEGACY.items()}}
WORLD = 'SpPause'
HELD_S = 15


@pytest.mark.parametrize('mc_version', sorted(VERSIONS, key=lambda v: [int(p) for p in v.split('.')]))
def test_the_world_stands_still_under_the_restore_screen(tmp_path, mc_version):
    """While the pre-restore backup waits (the store held, as by another program) the world
    does not tick; Cancel goes back to it, and the restore asked for again runs through."""
    forge, mod, autopilot = VERSIONS[mc_version]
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
        mark = client.command('dragonbackup start')
        result = client.wait_log(r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED', timeout=900, start=mark)
        assert 'complete' in result, result

        store_lock = next(client.root.glob('dragon_backups/**/write.lock'))
        with held_lock(store_lock):
            client.command('time set 5000')
            set_at = time.time()
            client.command('dragonbackup restore 0')
            mark = client.command('dragonbackup restore confirm')
            client.wait_log(r'The world stands still while the restore is prepared', timeout=120, start=mark)
            held_at = time.time()
            time.sleep(HELD_S)
            assert 'screen RestoreScreen' in client.request('screen'), 'no restore screen over the world'
            client.request('press', 'Cancel')
            client.wait_log(r'Restore cancelled by', timeout=120, start=mark)
            client.wait_log(r'The world goes on after \d+ ms', timeout=60, start=mark)
            resumed_at = time.time()
            deadline = time.time() + 30
            while 'screen none' not in client.request('screen') and time.time() < deadline:
                time.sleep(0.5)
            assert 'screen none' in client.request('screen'), 'the restore screen stayed after the cancel'
            assert not client.lines_since(mark, r'\[Autopilot\] event left'), 'the world closed although cancelled'
        mark = client.command('save-all')
        time.sleep(3)
        saved_at = time.time()
        # The ticks the world ran: none while held. (Up to 2 s more just after on 1.7.10 and
        # older, which run the ticks the held server missed then; and a few seconds of slack.)
        ran = day_time(world) - 5000
        running_s = (held_at - set_at) + (saved_at - resumed_at)
        assert 0 <= ran <= 20 * (running_s + 2 + 3), (ran, running_s)

        mark = client.command('dragonbackup restore 0')
        mark = client.command('dragonbackup restore confirm')
        client.wait_log(r'\[Autopilot\] event left', timeout=900, start=mark)
        client.wait_log(r'\[Autopilot\] event joined', timeout=300, start=mark)
        assert 1234 <= day_time(world) < 1234 + 20 * 120, 'the restore asked for again did not run through'
        client.leave_world()
    finally:
        client.quit()
