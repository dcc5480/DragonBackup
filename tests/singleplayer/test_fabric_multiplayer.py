"""Multiplayer tests: a real client joins a dedicated server as a normal player, with Dragon
Backup and without it.

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_fabric_multiplayer.py -v -s
"""
import json
import time
import uuid

import pytest

from harness import fetch
from harness.client import TestClient, built_autopilot_jar, kill_process_group
from harness.server import (TestServer, built_fabric_mod_jar, built_forge_1122_mod_jar, built_forge_1710_mod_jar,
                            built_forge_modern_mod_jar, built_neoforge_mod_jar, fabric_api_jar_for, held_lock)

VERSIONS = ['1.14.1', '1.21.5', '1.21.10', '1.21.11', '26.3', '26.4.1']  # 1.21.2-1.21.10: the operator check's calls differ
# The server's loader: from 26.4 each has its own kind of requirement (a Fabric client joins them all).
# Not NeoForge 26.4 itself: its builds sometimes drop a client without NeoForge as it joins ("Duplicate handler name").
SERVERS = [('fabric', v) for v in VERSIONS] + [('forge', '26.4.1'), ('neoforge', '26.4.1')]


def chat_lines(client, mark):
    with client._lock:
        return [line for line in client.lines[mark:] if '[CHAT]' in line]


@pytest.mark.parametrize('loader,mc_version', SERVERS)
def test_non_operators_cannot_use_dragonbackup(tmp_path, loader, mc_version):
    mod, api = built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)
    mods = {'fabric': lambda: [mod, api], 'forge': lambda: [built_forge_modern_mod_jar(mc_version)],
            'neoforge': lambda: [built_neoforge_mod_jar(mc_version)]}[loader]()
    server = TestServer(tmp_path / 'server', mc_version, loader=loader, mods=mods, dragonbackup_config=TestServer.engine_config())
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
            assert any('Unknown' in l for l in denied), denied
            assert not any('[DragonBackup]' in l for l in denied), denied

            server.command(f'op {client.username}')
            time.sleep(3)  # the server resends the command tree to the new operator
            mark = client.command('dragonbackup status')
            time.sleep(3)
            allowed = chat_lines(client, mark)
            assert any('backup' in l.lower() for l in allowed), allowed

            # Someone else given a level: the client is still not offered the command.
            someone = {'uuid': str(uuid.uuid4()), 'name': 'SomeoneElse', 'level': 0}
            (server.root / 'config' / 'dragonbackup' / 'dragonbackup-ops.json').write_text(json.dumps([someone]))
            server.command(f'deop {client.username}')
            time.sleep(3)
            if fetch.release(mc_version) >= (2600, 0):  # the autopilot can tell since 26.x
                assert client.request('offered', 'dragonbackup').endswith('false')

            # A level of their own, without being an operator.
            server.command(f'dragonbackup op {client.username} 0')
            time.sleep(3)
            mark = client.command('dragonbackup status')
            time.sleep(3)
            allowed = chat_lines(client, mark)
            assert any('permission level: 0' in l for l in allowed), allowed
            if fetch.release(mc_version) >= (2600, 0):
                assert client.request('offered', 'dragonbackup').endswith('true')
        finally:
            client.quit()


OLD_FORGE = {'1.7.10': ('1.7.10-10.13.4.1614-1.7.10', built_forge_1710_mod_jar), '1.12.2': ('1.12.2-14.23.5.2860', built_forge_1122_mod_jar)}


# Forge and NeoForge compare the server's mods with the client's as it joins, each generation its own way.
@pytest.mark.parametrize('loader,mc_version', [('fabric', '1.20.1'), ('fabric', '26.4.1'), ('forge', '1.7.10'), ('forge', '1.12.2'),
                                               ('forge', '1.20.1'), ('forge', '26.4.1'), ('neoforge', '1.21.1'), ('neoforge', '26.4.1')])
def test_players_do_not_need_the_mod(tmp_path, loader, mc_version):
    """A client with its loader and no mods at all joins a server that has Dragon Backup. It
    stays once it is an operator, which has the server send it the commands, and sees in chat
    what a backup says."""
    forge_version = None
    if loader == 'fabric':
        mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)]
    elif loader == 'neoforge':
        mods = [built_neoforge_mod_jar(mc_version)]
    elif mc_version in OLD_FORGE:
        forge_version, build = OLD_FORGE[mc_version]
        mods = [build()]
    else:
        mods = [built_forge_modern_mod_jar(mc_version)]
    server = TestServer(tmp_path / 'server', mc_version, loader=loader, forge_version=forge_version, mods=mods,
                        dragonbackup_config=TestServer.engine_config())
    client = TestClient(tmp_path / 'client', mc_version, [], loader=loader, loader_version=forge_version)
    client.prepare()
    with server:
        try:
            client.start(server=('127.0.0.1', int(server.properties['server-port'])), until=r'Connecting to', timeout=600)
            server.wait_for_log(rf'{client.username} joined the game', timeout=120)
            time.sleep(5)
            server.command(f'op {client.username}')
            time.sleep(3)
            mark = client.line_count()
            server.command('dragonbackup start')
            client.wait_log(r'\[CHAT\].*Backup #0 complete', timeout=600, start=mark)
            time.sleep(3)
            assert client.process.poll() is None
            assert not server.lines_since(0, rf'{client.username}.* lost connection|{client.username} left the game')
        finally:
            if client.process is not None:  # without the autopilot it cannot be asked to quit
                kill_process_group(client.process)


# 1.20.2: the 1.20.1 jar disconnects through the method 1.20.2 moved; 26.x: Mojang's names.
@pytest.mark.parametrize('mc_version', ['1.20.2', '1.21.11', '26.4.1'])
def test_a_restore_disconnects_players_without_a_level(tmp_path, mc_version):
    """A world restore on a server disconnects players without a Dragon Backup level, and
    anyone without one who joins until it is done, as nothing they did would be kept; a player
    with a level stays. The store is held (as by another program) so the restore stays in its
    pre-restore backup, and each restore is cancelled from the console."""
    mod, api = built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)
    server = TestServer(tmp_path / 'server', mc_version, mods=[mod, api], dragonbackup_config=TestServer.engine_config())
    client = TestClient(tmp_path / 'client', mc_version, [mod, api, built_autopilot_jar(mc_version)])
    client.prepare()
    with server:
        address = f"127.0.0.1 {server.properties['server-port']}"
        client.start(server=tuple(address.split(' ')))
        try:
            time.sleep(3)
            mark = server.line_count()
            server.command('dragonbackup start')
            assert 'succeeded' in server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)
            store_lock = next(p for p in server.root.glob('dragon_backups/*/write.lock') if p.parent.name != '_gamefolders')

            def restore_held(check):
                with held_lock(store_lock):
                    mark = server.line_count()
                    server.command('dragonbackup restore 0')
                    server.command('dragonbackup restore confirm')
                    server.wait_for_log(r'Spawning backup process', timeout=300, start=mark)
                    check(mark)
                    server.command('dragonbackup cancel')
                    server.wait_for_log(r'Restore cancelled by', timeout=120, start=mark)

            # With a level (0: info and notifications), the player stays.
            server.command(f'dragonbackup op {client.username} 0')
            restore_held(lambda mark: (time.sleep(3), None)[1])
            assert not server.lines_since(mark, r'Disconnecting .* for the restore'), 'a player with a level was disconnected'

            # Without one, they are disconnected (the game shows why), and again when they come
            # back meanwhile (a new client: the test autopilot joins servers only at its start).
            server.command(f'dragonbackup deop {client.username}')

            def kicked_twice(mark):
                server.wait_for_log(rf'Disconnecting {client.username} for the restore', timeout=60, start=mark)
                # The server sent the reason (its log says so); the game now and then shows only
                # "Disconnected", when it notices the closed connection before it has read it.
                client.wait_log(r'disconnected with reason: (This server is restoring a backup|Disconnected)', timeout=60)
                client.quit()
                again = server.line_count()
                # Kicked as it joins, 1.21.11 sometimes shows only "Disconnected".
                client.start(server=tuple(address.split(' ')), until=r'disconnected with reason', timeout=300)
                server.wait_for_log(rf'Disconnecting {client.username} for the restore', timeout=30, start=again)
            restore_held(kicked_twice)

            # Once it is over they may join again.
            client.quit()
            mark = server.line_count()
            client.start(server=tuple(address.split(' ')))
            server.wait_for_log(rf'{client.username} joined the game', timeout=300, start=mark)
            time.sleep(3)
            assert not server.lines_since(mark, r'Disconnecting .* for the restore'), 'the player was kept out after the restore ended'
        finally:
            client.quit()
