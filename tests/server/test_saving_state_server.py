"""What a backup does with the game's saving, on real servers of every loader.

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_saving_state_server.py -v

A server stopped while a backup copies its world must save everything before it closes, and
the backup must not keep that copy (part from before the last save, part from after it). An
administrator's /save-off must neither make a backup miss what changed since, nor be undone by it.
"""
import os
import time

import pytest

from harness.server import (TestServer, built_bukkit_plugin_jar, built_fabric_mod_jar, built_forge_1102_mod_jar, built_forge_1122_mod_jar,
                            built_forge_1710_mod_jar, built_forge_legacy_mod_jar, built_forge_modern_mod_jar, built_neoforge_mod_jar,
                            fabric_api_jar_for)
from harness.world import block_at, day_time, level_data
from java_cli import cli
from test_forge_legacy_server import FORGE_VERSIONS
from test_forge_server import TARGETS as FORGE_TARGETS

TARGETS = [('fabric', '1.14.4'), ('fabric', '1.21.11'), ('forge', '1.5.2'), ('forge', '1.6.4'), ('forge', '1.7.10'), ('forge', '1.8.9'),
           ('forge', '1.12.2'), ('forge', '1.16.5'), ('forge', '1.20.1'), ('neoforge', '1.21.1'), ('paper', '1.12.2'), ('paper', '1.21.1'),
           ('paper', '26.4.1'), ('spigot', '1.21.1')]
NUMBERS = {'gold': '#41', 'diamond': '#57', 'emerald': '#133'}  # before 1.13
TIMES = {'gold': 1000, 'diamond': 7000, 'emerald': 13000}


def new_server(root, loader, mc_version):
    options = {}
    if loader == 'fabric':
        mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)]
    elif loader == 'neoforge':
        mods = [built_neoforge_mod_jar(mc_version)]
    elif loader in ('paper', 'spigot'):
        mods = [built_bukkit_plugin_jar()]
    elif mc_version in FORGE_VERSIONS:
        mods, options = [built_forge_legacy_mod_jar(mc_version)], {'forge_version': FORGE_VERSIONS[mc_version]}
    elif mc_version in FORGE_TARGETS:
        mods = [FORGE_TARGETS[mc_version]['mod']()]
        options = {'forge_version': FORGE_TARGETS[mc_version]['forge_version']}
    else:
        mods = [built_forge_modern_mod_jar(mc_version)]
    return TestServer(root, mc_version, loader=loader, mods=mods, dragonbackup_config=TestServer.engine_config(), **options)


class Marker:
    """A change to the world that is not saved yet: a block, and the time of day (the only one
    1.5.2 and 1.6.4 have a command for)."""

    def __init__(self, server, mc_version):
        self.server = server
        parts = [int(p) for p in mc_version.split('.')]
        self.old, self.blocks = parts[0] == 1 and parts[1] < 13, parts[0] > 1 or parts[1] >= 7
        if self.old:
            server.command('save-all')  # 1.7.10 writes level.dat on first save
            time.sleep(3)
            spawn = level_data(server.world)
            self.at = int(spawn['SpawnX']) + 3, int(spawn['SpawnY']) + 20, int(spawn['SpawnZ']) + 3
        else:
            server.command('forceload add 0 0')
            self.at = 3, 100, 3

    def set(self, what):
        if self.blocks:
            self.server.command('setblock {} {} {} minecraft:{}_block'.format(*self.at, what))
        self.server.command(f'time set {TIMES[what]}')

    def check(self, world, what):
        if self.blocks:
            assert block_at(world, *self.at) == (NUMBERS[what] if self.old else f'minecraft:{what}_block')
        assert TIMES[what] <= day_time(world) < TIMES[what] + 20 * 120


@pytest.mark.skipif(os.name == 'nt', reason='slows the copy with a cp of its own')
@pytest.mark.parametrize('loader,mc_version', TARGETS, ids=[f'{l}-{v}' for l, v in TARGETS])
def test_stopping_during_the_copy_and_save_off(tmp_path, loader, mc_version):
    slow = tmp_path / 'bin'
    slow.mkdir()
    (slow / 'cp').write_text('#!/bin/sh\n/bin/sleep 20\nexec /bin/cp "$@"\n')
    (slow / 'cp').chmod(0o755)
    server = new_server(tmp_path / 'server', loader, mc_version)
    server.prepare()
    usual = server.launch_env
    server.launch_env = {**(usual or os.environ), 'PATH': f'{slow}{os.pathsep}{(usual or os.environ)["PATH"]}'}
    server.start()
    try:
        marker = Marker(server, mc_version)
        marker.set('gold')
        mark = server.line_count()
        server.command('dragonbackup start')
        server.wait_for_log(r'World saving paused', timeout=300, start=mark)
        time.sleep(1)
        marker.set('diamond')
    finally:
        server.stop()
    marker.check(server.world, 'diamond')
    assert server.lines_since(mark, r'World saving resumed') and server.lines_since(mark, r'Backup cancelled by the server stopping')
    backups = server.root / 'dragon_backups'
    assert not list(backups.glob('*/snapshots/*.json')), 'a copy made across the last save was kept'
    assert not list(backups.glob('.temp-copies/dragonbackup_*')), 'the copy was left behind'

    server.launch_env = usual
    server.start()
    try:
        server.command('save-off')
        marker.set('emerald')
        mark = server.line_count()
        server.command('dragonbackup start')
        result = server.wait_for_log(r'Backup #\d+ complete|Backup complete \(|Backup (succeeded|failed)|Validation FAILED', timeout=900, start=mark)
        assert 'complete' in result or 'succeeded' in result, result
        if marker.blocks:  # earlier versions say the same either way
            assert 'already' in server.command('save-off'), 'the backup turned saving on again'
        server.command('save-on')
    finally:
        server.stop()
    store = next(backups.glob('*/store.db')).parent
    restored = tmp_path / 'restored'
    proc = cli('--store', str(store), 'restore', '0', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    marker.check(restored / 'world' if (restored / 'world').is_dir() else restored, 'emerald')
