"""Multiplayer permission test: a real client joins a dedicated server as a normal player.

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_fabric_multiplayer.py -v -s
"""
import time

import pytest

from harness import fetch
from harness.client import TestClient, built_autopilot_jar
from harness.server import TestServer, built_fabric_mod_jar, fabric_api_jar_for

VERSIONS = ['1.14.1', '1.21.5', '1.21.10', '1.21.11', '26.3']  # 1.21.2-1.21.10: the operator check's calls differ


def chat_lines(client, mark):
    with client._lock:
        return [line for line in client.lines[mark:] if '[CHAT]' in line]


@pytest.mark.parametrize('mc_version', VERSIONS)
def test_non_operators_cannot_use_dragonbackup(tmp_path, mc_version):
    mod, api = built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)
    server = TestServer(tmp_path / 'server', mc_version, mods=[mod, api], dragonbackup_config=TestServer.engine_config())
    client = TestClient(tmp_path / 'client', mc_version, [mod, api, built_autopilot_jar(mc_version)])
    client.prepare()
    with server:
        client.start(server=('127.0.0.1', int(server.properties['server-port'])))
        try:
            time.sleep(3)
            mark = client.command('dragonbackup status')
            time.sleep(3)
            denied = chat_lines(client, mark)
            # A non-operator must not get /dragonbackup at all (brigadier hides it: "Unknown command").
            assert any('Unknown' in l or 'permission' in l.lower() for l in denied), denied
            assert not any('[DragonBackup]' in l for l in denied), denied

            server.command(f'op {client.username}')
            time.sleep(3)  # the server resends the command tree to the new operator
            mark = client.command('dragonbackup status')
            time.sleep(3)
            allowed = chat_lines(client, mark)
            assert any('backup' in l.lower() for l in allowed), allowed
        finally:
            client.quit()
