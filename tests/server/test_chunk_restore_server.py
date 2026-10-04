"""In-game chunk restores on real servers: /dragonbackup restore chunks puts a rectangle of
chunks back from a snapshot and keeps the rest of the world as it is now.

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_chunk_restore_server.py -v

Covers both world layouts (dimensions in DIM-1/DIM1 or in separate Bukkit folders before
Minecraft 26.1, dimensions/minecraft/<name> from 26.1) and both dimension lookups.
"""
import os
import subprocess
import sys
import time

import pytest

from harness import fetch
from harness.server import (REPO, TestServer, built_bukkit_plugin_jar, built_fabric_mod_jar, built_forge_modern_mod_jar,
                            fabric_api_jar_for,
                            built_neoforge_mod_jar)
from harness.world import block_at, dimension
from test_fabric_server import wait_for_restore_state

LEVEL = 'survival'
RESTORED = (3, 100, 3)   # chunk 0,0: inside the restored range
KEPT = (35, 100, 3)      # chunk 2,0: outside it


def dragonbackup_cli(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    return subprocess.run([sys.executable, '-m', 'dragonbackup', *args], env=env, capture_output=True, text=True)


def dimension_folder(server, loader, name):
    world = server.world
    if name == 'overworld' or (world / 'dimensions').is_dir():
        return dimension(world, name)
    if loader == 'paper':  # Bukkit before 26.1: <level>_nether/DIM-1
        return world.parent / f'{world.name}_nether' / 'DIM-1'
    return dimension(world, name)


def set_blocks(server, dim, block):
    for x, y, z in (RESTORED, KEPT):
        server.command(f'execute in minecraft:{dim} run forceload add {x} {z}')
        server.command(f'execute in minecraft:{dim} run setblock {x} {y} {z} {block}')


def confirm_when_checked(server, timeout=300):
    """The request is checked by the engine in the background; confirm once it is pending."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        response = server.command('dragonbackup restore confirm')
        if 'Starting restore' in response:
            return
        time.sleep(2)
    raise TimeoutError('the chunk restore never became confirmable')


@pytest.mark.parametrize('loader, mc_version, dim', [
    ('fabric', '1.21.11', 'overworld'),
    ('fabric', '26.3', 'the_nether'),
    ('paper', '1.21.1', 'the_nether'),
    ('paper', '26.3', 'overworld'),
    ('neoforge', '1.21.1', 'the_nether'),
    ('forge', '1.20.1', 'overworld'),
])
def test_chunk_restore_in_game(tmp_path, loader, mc_version, dim):
    if loader == 'fabric':
        mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)]
    elif loader == 'neoforge':
        mods = [built_neoforge_mod_jar(mc_version)]
    elif loader == 'forge':
        mods = [built_forge_modern_mod_jar(mc_version)]
    else:
        mods = [built_bukkit_plugin_jar()]
    server = TestServer(tmp_path / 'server', mc_version, loader=loader, mods=mods,
                        properties={'level-name': LEVEL}, dragonbackup_config=TestServer.engine_config())
    server.prepare()
    server.start()
    try:
        set_blocks(server, dim, 'minecraft:gold_block')
        mark = server.line_count()
        server.command('dragonbackup start')
        result = server.wait_for_log(r'Backup succeeded|Backup failed|Backup #\d+ complete|Backup complete \(',
                                     timeout=900, start=mark)
        assert 'fail' not in result.lower(), result

        set_blocks(server, dim, 'minecraft:diamond_block')
        x, z = RESTORED[0], RESTORED[2]
        response = server.command(f'dragonbackup restore chunks 0 {x} {z} {x} {z} {dim}')
        assert 'nknown' not in response and 'Usage' not in response, response
        confirm_when_checked(server)
        server.process.wait(timeout=900)  # the server stops; the chunks go back during shutdown
        state = wait_for_restore_state(server.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()

    folder = dimension_folder(server, loader, dim)
    assert block_at(folder, *RESTORED) == 'minecraft:gold_block'
    assert block_at(folder, *KEPT) == 'minecraft:diamond_block', 'a chunk outside the range changed'
    store = server.root / 'dragon_backups' / LEVEL
    proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    listing = dragonbackup_cli('--store', str(store), 'list', '--json').stdout
    assert 'Pre-restore chunks 0' in listing, listing
