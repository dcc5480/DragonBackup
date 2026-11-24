"""Progress and quiet scheduled backups in singleplayer, on real Fabric clients.

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_progress_singleplayer.py -v -s

/dragonbackup status shows a running backup's progress; /dragonbackup progress on shows a
bar above the hotbar during backups too (restores show one by default), and
/dragonbackup quiet on silences scheduled backups. The bar is not in the client log, so the
test has the game save screenshots during the backup and the restore
(tmp/screenshots/progress-<version>/) for a person to look at.
"""
import re
import time

import pytest

from harness.client import TestClient, built_autopilot_jar, install_world
from harness.server import REPO, TestServer, built_fabric_mod_jar, fabric_api_jar_for, fabric_runtime_versions

FABRIC = sorted(fabric_runtime_versions(), key=lambda v: [int(p) for p in v.split('.')])
# The oldest and newest Fabric targets, and one between (the chat calls differ by version).
TARGETS = sorted({FABRIC[0], '1.20.1' if '1.20.1' in FABRIC else FABRIC[len(FABRIC) // 2], FABRIC[-1]},
                 key=lambda v: [int(p) for p in v.split('.')])
WORLD = 'ProgressTest'


def fresh_world(tmp_path, mc_version):
    server = TestServer(tmp_path / 'gen', mc_version, loader='vanilla')
    with server:
        pass
    return server.world


def chat_after(client, mark, pattern):
    with client._lock:
        lines = client.lines[mark:]
    return [l for l in lines if '[CHAT]' in l and re.search(pattern, l, re.I)]


def screenshots_until(client, folder, name, done, timeout):
    """Game-window screenshots every half second until the log matches done; how many were saved."""
    start, saved, mark = time.time(), 0, client.line_count()
    while time.time() - start < timeout:
        if client.screenshot(folder / f'{name}-{saved:02d}.png'):
            saved += 1
        with client._lock:
            if any(re.search(done, l) for l in client.lines[mark:]):
                break
        time.sleep(0.5)
    return saved


@pytest.mark.parametrize('mc_version', TARGETS)
def test_progress_and_quiet_scheduled_backups(tmp_path, mc_version):
    mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version), built_autopilot_jar(mc_version)]
    client = TestClient(tmp_path / 'client', mc_version, mods, dragonbackup_config=TestServer.engine_config())
    client.prepare()
    install_world(fresh_world(tmp_path, mc_version), client.saves, WORLD, cheats=True)
    shots = REPO / 'tmp' / 'screenshots' / f'progress-{mc_version}'

    client.start()
    try:
        client.open_world(WORLD)
        mark = client.command('dragonbackup progress on')
        client.wait_log(r'now see a progress bar', timeout=30, start=mark)

        # The status of a running backup gives its progress.
        mark = client.command('dragonbackup start')
        client.wait_log(r'Starting (the first )?backup', timeout=60, start=mark)  # the progress starts with the backup's thread
        client.command('dragonbackup status')
        screenshots_until(client, shots, 'backup', r'Backup (succeeded|failed)', timeout=900)
        result = client.wait_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)
        assert 'succeeded' in result, result
        time.sleep(1)
        assert chat_after(client, mark, r'Backup in progress \(.*\): \d+%'), 'status gave no progress'

        # A restore shows the bar (and the world closes and opens again).
        client.command('dragonbackup restore 0')
        mark = client.command('dragonbackup restore confirm')
        screenshots_until(client, shots, 'restore', r'\[Autopilot\] event left', timeout=900)
        client.wait_log(r'Deferred restore swap completed', timeout=300, start=mark)
        client.wait_log(r'\[Autopilot\] event joined', timeout=300, start=mark)

        # A quiet scheduled backup says nothing in chat.
        mark = client.command('dragonbackup quiet on')
        client.wait_log(r'now quiet', timeout=30, start=mark)
        mark = client.command('dragonbackup schedule 0 1')
        result = client.wait_log(r'Backup (succeeded|failed)|Backup task failed', timeout=300, start=mark)
        assert 'succeeded' in result, result
        time.sleep(2)
        assert not chat_after(client, mark, r'Starting (the first )?backup|✓|complete \('), 'a quiet scheduled backup spoke'
        client.command('dragonbackup schedule off')
        client.command('dragonbackup quiet off')
        client.leave_world()
    finally:
        client.quit()
