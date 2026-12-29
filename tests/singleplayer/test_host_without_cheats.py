"""The player of a singleplayer world can use /dragonbackup without cheats on every loader
family (the host is told apart from players who joined over LAN by version-specific calls:
its in-memory connection on Fabric, Forge 1.15+ and NeoForge; the server's recorded owner
on older Forge). test_fabric_lan.py covers Fabric, and LAN guests.

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_host_without_cheats.py -v -s
"""
import time

import pytest

from harness.client import TestClient, built_forge_legacy_autopilot_jar, install_world
from harness.server import TestServer, built_forge_legacy_mod_jar
from test_forge_family_singleplayer import client_mods, fresh_world
from test_forge_legacy_singleplayer import FORGE as LEGACY_FORGE
from test_forge_singleplayer import TARGETS as FORGE_TARGETS

CASES = [('forge-mcp', '1.7.10'), ('forge-mcp', '1.8.9'), ('forge-mcp', '1.12.2'), ('forge-legacy', '1.6.4'),
         ('forge', '1.20.1'), ('neoforge', '1.21.11'), ('neoforge', '26.3'), ('neoforge', '26.4.1')]
RESULT = (r'Backup (succeeded|failed)|Backup #\d+ complete|Backup complete \(|Backup failed|'
          r'do not have permission|Unknown command|Unknown or incomplete')


def client_for(tmp_path, family, mc_version):
    config = TestServer.engine_config()
    if family == 'forge-mcp':
        forge, mod, autopilot = FORGE_TARGETS[mc_version]
        return TestClient(tmp_path / 'client', mc_version, [mod(), autopilot()], dragonbackup_config=config,
                          loader='forge', loader_version=forge)
    if family == 'forge-legacy':
        return TestClient(tmp_path / 'client', mc_version,
                          [built_forge_legacy_mod_jar(mc_version), built_forge_legacy_autopilot_jar(mc_version)],
                          dragonbackup_config=config, loader='forge', loader_version=LEGACY_FORGE[mc_version])
    return TestClient(tmp_path / 'client', mc_version, client_mods(family, mc_version), dragonbackup_config=config,
                      loader=family)


@pytest.mark.parametrize('family,mc_version', CASES, ids=[f'{f}-{v}' for f, v in CASES])
def test_host_without_cheats_can_back_up(tmp_path, family, mc_version):
    client = client_for(tmp_path, family, mc_version)
    client.prepare()
    install_world(fresh_world(tmp_path, mc_version), client.saves, 'SpHost', cheats=False)
    client.start()
    try:
        client.open_world('SpHost')
        time.sleep(3)
        mark = client.command('dragonbackup start')
        result = client.wait_log(RESULT, timeout=900, start=mark)
        assert 'succeeded' in result or 'complete' in result, result
        client.leave_world()
    finally:
        client.quit()
