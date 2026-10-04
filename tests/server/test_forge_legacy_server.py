"""End-to-end test of the Forge 1.5.2 and 1.6.4 mods on real headless Forge servers.

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_forge_legacy_server.py -v

These versions have no /setblock or /summon, so the unsaved change is the world time:
it reaches level.dat only if the mod flushes the world before copying it. A custom
level-name checks that the mod asks the server for its world folder.
"""
import os
import subprocess
import sys
import time

import pytest

from harness.server import REPO, TestServer, built_forge_legacy_mod_jar
from harness.world import day_time

FORGE_VERSIONS = {'1.6.4': '1.6.4-9.11.1.1345', '1.5.2': '1.5.2-7.8.1.738'}


def dragonbackup_cli(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    return subprocess.run([sys.executable, '-m', 'dragonbackup', *args], env=env, capture_output=True, text=True)


@pytest.mark.parametrize('mc_version', sorted(FORGE_VERSIONS))
def test_legacy_forge_backup_captures_unsaved_changes(tmp_path, mc_version):
    server = TestServer(tmp_path / 'server', mc_version, loader='forge', forge_version=FORGE_VERSIONS[mc_version],
                        mods=[built_forge_legacy_mod_jar(mc_version)], dragonbackup_config=TestServer.engine_config(),
                        properties={'level-name': 'survival'})
    with server:
        server.command('save-all')
        time.sleep(3)
        server.command('time set 1234')
        # No save-all: the mod itself must flush this state before copying the world.
        mark = server.line_count()
        server.command('dragonbackup start')
        result = server.wait_for_log(r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED|crashed',
                                     timeout=900, start=mark)
        assert 'complete' in result, result
        server.command('time set 20000')

    store = server.root / 'dragon_backups' / 'survival'
    assert (store / 'store.db').exists(), sorted(p.name for p in (server.root / 'dragon_backups').iterdir())
    restored = tmp_path / 'restored'
    proc = dragonbackup_cli('--store', str(store), 'restore', '0', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 1234 <= day_time(restored) < 1234 + 20 * 120
    assert (restored / 'region').is_dir()
    assert dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
