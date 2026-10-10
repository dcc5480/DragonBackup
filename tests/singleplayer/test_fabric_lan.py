"""Who may use /dragonbackup on a singleplayer world opened to LAN: its host, without
cheats, but not a player who joined over LAN, unless the host opened it with commands
allowed (on LAN that is the only way to make players operators: /op is a dedicated server
command), which gives guests Dragon Backup level 0 (status and notifications), or gave
them a level with /dragonbackup op. Two real Fabric clients on this computer: the guest connects over TCP, the host in memory.

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_fabric_lan.py -v -s
"""
import socket
import time

import pytest

from harness.client import TestClient, built_autopilot_jar, install_world
from harness.server import TestServer, built_fabric_mod_jar, fabric_api_jar_for
from test_fabric_singleplayer import WORLD, fresh_world

# The host's connection reads as "local" up to 1.18 and "<unknown>" since; the autopilot
# opens worlds to LAN on 1.21.2+ only, so older versions check the host alone.
VERSIONS = ['1.14.1', '1.18.2', '1.21.11']


def chat_lines(client, mark):
    with client._lock:
        return [line for line in client.lines[mark:] if '[CHAT]' in line]


def free_port():
    with socket.socket() as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


def status(client):
    """Runs /dragonbackup status; returns the chat lines that followed."""
    mark = client.command('dragonbackup status')
    time.sleep(3)
    return chat_lines(client, mark)


@pytest.mark.parametrize('mc_version', VERSIONS)
def test_lan_guests_need_commands_allowed(tmp_path, mc_version):
    mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version), built_autopilot_jar(mc_version)]
    host = TestClient(tmp_path / 'host', mc_version, mods, dragonbackup_config=TestServer.engine_config())
    host.prepare()
    install_world(fresh_world(tmp_path, mc_version), host.saves, WORLD, cheats=False)
    guest = TestClient(tmp_path / 'guest', mc_version, mods, username='Guest')
    host.start()
    try:
        host.open_world(WORLD)
        lines = status(host)
        assert any('backup' in l.lower() for l in lines) and not any('Unknown' in l for l in lines), \
            f'the host, without cheats, must be able to use /dragonbackup: {lines}'
        lan = [int(p) for p in mc_version.split('.')[1:3]] >= [21, 2]
        if lan:
            guest.prepare()
        for commands in ((False, True) if lan else ()):
            if commands:  # a world is opened to LAN once: open it again
                host.leave_world()
                host.open_world(WORLD)
            port = free_port()
            host.request('lan', f'{port} commands' if commands else str(port))
            guest.start(server=('127.0.0.1', port))
            try:
                time.sleep(3)
                lines = status(guest)
                if commands:
                    # Operators (op level 4) on LAN, but Dragon Backup gives LAN guests level 0.
                    assert any('permission level: 0' in l for l in lines), lines
                else:
                    assert any('Unknown' in l or 'permission' in l.lower() for l in lines), lines
                    assert not any('[DragonBackup]' in l for l in lines), lines
                    # The host gives the guest level 2 (backups): status works, restores do not.
                    mark = host.command('dragonbackup op Guest')
                    time.sleep(3)
                    assert any('now has Dragon Backup permission level 2' in l for l in chat_lines(host, mark))
                    lines = status(guest)
                    assert any('permission level: 2' in l for l in lines), lines
                    mark = guest.command('dragonbackup restore 0')
                    time.sleep(3)
                    assert any('needs Dragon Backup permission level 4' in l for l in chat_lines(guest, mark))
                    host.command('dragonbackup deop Guest')
                    time.sleep(3)
                    lines = status(guest)
                    assert any('Unknown' in l or 'permission' in l.lower() for l in lines), lines
                    # Level -1 stays until removed, even with cheats allowed: back to the default.
                    mark = host.command('dragonbackup deop Guest default')
                    time.sleep(3)
                    assert any('back to the level their op level gives' in l for l in chat_lines(host, mark))
            finally:
                guest.quit()
    finally:
        host.quit()
