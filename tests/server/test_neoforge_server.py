"""End-to-end tests of the NeoForge mod on real headless NeoForge servers.

    MCBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_neoforge_server.py -v

Versions (and NeoForge builds) come from the CI matrix in .github/workflows/build.yml.
"""
import os
import subprocess
import sys

import pytest

from harness.server import REPO, TestServer, built_neoforge_mod_jar, neoforge_targets
from harness.world import block_at, day_time, entities_in_chunk
from test_fabric_server import wait_for_restore_state

LEVEL = 'survival'
MARKER = (3, 100, 3)


def mcbackup_cli(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    return subprocess.run([sys.executable, '-m', 'mcbackup', *args], env=env, capture_output=True, text=True)


def start_backup(server):
    mark = server.line_count()
    response = server.command('mcbackup start')
    assert 'nknown' not in response and 'ncorrect' not in response, f'/mcbackup not available: {response!r}'
    return server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)


@pytest.mark.parametrize('mc_version', sorted(neoforge_targets()))
def test_neoforge_backup_and_in_game_restore(tmp_path, mc_version):
    server = TestServer(tmp_path / 'server', mc_version, loader='neoforge', mods=[built_neoforge_mod_jar(mc_version)],
                        properties={'level-name': LEVEL}, mcbackup_config=TestServer.engine_config())
    x, y, z = MARKER
    server.prepare()
    server.start()
    try:
        server.command('forceload add 0 0')
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        server.command(f'summon minecraft:armor_stand {x + 0.5} {y + 1} {z + 0.5} '
                       '{NoGravity:1b,Tags:["mcbackup_test"],Rotation:[33.0f,0.0f]}')
        server.command('time set 1234')
        # No save-all: the mod itself must flush this state before copying the world.
        result = start_backup(server)
        assert 'succeeded' in result, result

        store = server.root / 'mc_backups' / LEVEL
        restored = tmp_path / 'restored'
        proc = mcbackup_cli('--store', str(store), 'restore', '0', str(restored))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert block_at(restored, x, y, z) == 'minecraft:gold_block'
        stands = [e for e in entities_in_chunk(restored, 0, 0) if 'mcbackup_test' in e.get('Tags', [])]
        assert len(stands) == 1 and float(stands[0]['Rotation'][0]) == 33.0
        assert 1234 <= day_time(restored) < 1234 + 20 * 120

        # Restore snapshot 0 in game: the server stops, and the world is swapped once
        # NeoForge reports the server stopped (worlds saved and closed).
        server.command(f'setblock {x} {y} {z} minecraft:diamond_block')
        server.command('mcbackup restore 0')
        server.command('mcbackup restore confirm')
        server.process.wait(timeout=900)
        state = wait_for_restore_state(server.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()

    assert block_at(server.world, x, y, z) == 'minecraft:gold_block'
    proc = mcbackup_cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr

    # The server starts again on the restored world.
    restarted = TestServer(server.root, mc_version, loader='neoforge', properties=dict(server.properties))
    restarted.start()
    try:
        assert 'nknown' not in restarted.command('mcbackup list')
    finally:
        restarted.stop()
    assert block_at(server.world, x, y, z) == 'minecraft:gold_block'
