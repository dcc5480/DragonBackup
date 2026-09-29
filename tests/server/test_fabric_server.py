"""End-to-end mod tests on real headless Fabric servers.

Each test downloads (and caches) the server, loader, Fabric API and a JDK, builds the
mod for that version, and drives the server over RCON. Run with:

    MCBACKUP_SERVER_TESTS=1 python -m pytest tests/server -v
"""
import os
import subprocess
import sys

import pytest

from harness import fetch
from harness.server import REPO, TestServer, built_fabric_mod_jar
from harness.world import block_at, entities_in_chunk, level_data

# Minecraft version -> Fabric API build used at runtime (Modrinth version number).
FABRIC_TARGETS = {
    '1.14.1': '0.3.0-pre+build.157a',  # the build used in the 1.14.1 test pack
    '1.21.11': '0.141.3+1.21.11',
}

MARKER = (3, 100, 3)  # x, y, z inside chunk (0, 0)


def mcbackup_cli(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    return subprocess.run([sys.executable, '-m', 'mcbackup', *args], env=env, capture_output=True, text=True)


def start_backup(server: TestServer) -> str:
    mark = server.line_count()
    response = server.command('mcbackup start')
    assert 'nknown' not in response and 'ncorrect' not in response, f'/mcbackup not available: {response!r}'
    return server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)


@pytest.mark.parametrize('mc_version', sorted(FABRIC_TARGETS))
def test_backup_captures_unsaved_changes_and_restores_exactly(tmp_path, mc_version):
    # MCBACKUP_TEST_MOD_JAR tests a prebuilt jar instead (e.g. an older release; use -k to pick the version).
    mod = os.environ.get('MCBACKUP_TEST_MOD_JAR') or built_fabric_mod_jar(mc_version)
    api = fetch.fabric_api_jar(FABRIC_TARGETS[mc_version])
    server = TestServer(tmp_path / 'server', mc_version, mods=[mod, api],
                        mcbackup_config=TestServer.engine_config())
    x, y, z = MARKER
    with server:
        server.command('forceload add 0 0')
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        server.command(f'summon minecraft:armor_stand {x + 0.5} {y + 1} {z + 0.5} '
                       '{NoGravity:1b,Tags:["mcbackup_test"],Rotation:[33.0f,0.0f]}')
        server.command('time set 1234')
        # No save-all: the mod itself must flush this state before copying the world.
        result = start_backup(server)
        assert 'succeeded' in result, result
        # Changes after the backup must not appear in the restored snapshot.
        server.command(f'setblock {x} {y} {z} minecraft:diamond_block')

    store = server.root / 'mc_backups' / 'world'
    restored = tmp_path / 'restored'
    proc = mcbackup_cli('--store', str(store), 'restore', '0', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr

    assert block_at(restored, x, y, z) == 'minecraft:gold_block'
    stands = [e for e in entities_in_chunk(restored, 0, 0) if 'mcbackup_test' in e.get('Tags', [])]
    assert len(stands) == 1
    assert float(stands[0]['Rotation'][0]) == 33.0
    assert type(stands[0]['Rotation'][0]).__name__ == 'Float'
    day_time = int(level_data(restored)['DayTime'])
    assert 1234 <= day_time < 1234 + 20 * 120, day_time

    proc = mcbackup_cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr
