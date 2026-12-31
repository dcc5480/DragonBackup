"""In-game chunk restores on real servers: /dragonbackup restore chunks puts a rectangle of
chunks back from a snapshot and keeps the rest of the world as it is now. Its pre-restore
backup holds only those chunks; /dragonbackup start chunks makes such a backup by itself,
with a note, and a chunk restore without coordinates puts a range backup's chunks back.

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_chunk_restore_server.py -v

Covers both world layouts (dimensions in DIM-1/DIM1 or in separate Bukkit folders before
Minecraft 26.1, dimensions/minecraft/<name> from 26.1) and both dimension lookups.
"""
import json
import time

import pytest

from harness.server import (TestServer, built_bukkit_plugin_jar, built_fabric_mod_jar, built_forge_modern_mod_jar,
                            fabric_api_jar_for,
                            built_neoforge_mod_jar, refuses_restore_while_open)
from harness.world import block_at, dimension
from test_fabric_server import wait_for_restore_state
from java_cli import cli

LEVEL = 'survival'
RESTORED = (3, 100, 3)   # chunk 0,0: inside the restored range
KEPT = (35, 100, 3)      # chunk 2,0: outside it


def dragonbackup_cli(*args):
    return cli(*args)


def dimension_folder(server, loader, name):
    world = server.world
    if loader == 'spigot' or loader == 'paper' and not (world / 'dimensions').is_dir():  # Paper from 26.1: one folder
        suffix = {'overworld': '', 'the_nether': '_nether', 'the_end': '_the_end'}[name]
        return dimension(world.parent / f'{world.name}{suffix}', name)
    return dimension(world, name)


def set_blocks(server, dim, block):
    for x, y, z in (RESTORED, KEPT):
        server.command(f'execute in minecraft:{dim} run forceload add {x} {z}')
        server.command(f'execute in minecraft:{dim} run setblock {x} {y} {z} {block}')


def snapshots(server):
    listing = dragonbackup_cli('--store', str(server.root / 'dragon_backups' / LEVEL), 'list', '--json')
    assert listing.returncode == 0, listing.stderr
    return {s['version']: s for s in json.loads(listing.stdout)}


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
    ('fabric', '26.4.1', 'the_nether'),
    ('paper', '1.21.1', 'the_nether'),
    ('paper', '26.4.1', 'overworld'),
    ('spigot', '26.4.1', 'the_nether'),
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
        refuses_restore_while_open(server, server.root / 'dragon_backups' / LEVEL)

        # A backup of only the chunk, with a note; the rest of it lists snapshot 0.
        x, z = RESTORED[0], RESTORED[2]
        mark = server.line_count()
        server.command(f'dragonbackup start chunks {x} {z} {x} {z} {dim} gold before the change')
        result = server.wait_for_log(r'Chunk backup #\d+ of .* complete|Backup failed|Backup error', timeout=900, start=mark)
        assert 'Chunk backup #1' in result, result
        entry = snapshots(server)[1]
        assert entry['chunk_range']['from'] == [0, 0] and entry['chunk_range']['base_snapshot'] == 0, entry
        assert entry['note'] == 'gold before the change' and entry['initiated_by']['kind'] == 'console', entry
        server.command('dragonbackup note 1 the gold block')
        deadline = time.monotonic() + 120
        while snapshots(server)[1]['note'] != 'the gold block':
            assert time.monotonic() < deadline, 'the note was not changed'
            time.sleep(2)

        set_blocks(server, dim, 'minecraft:diamond_block')
        response = server.command(f'dragonbackup restore chunks 0 {x} {z} {x} {z} {dim}')
        assert 'nknown' not in response and 'Usage' not in response, response
        confirm_when_checked(server)
        server.wait_for_exit(900)  # the server stops; the chunks go back during shutdown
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
    pre_restore = [s for s in snapshots(server).values() if s['name'] == 'Pre-restore chunks 0']
    assert pre_restore and pre_restore[0]['chunk_range'] is not None, 'the pre-restore backup holds only the chunks'
    if (loader, mc_version) != ('fabric', '1.21.11'):
        return

    # Undo: the pre-restore backup's own range, without coordinates.
    server.start()
    try:
        response = server.command(f'dragonbackup restore chunks {pre_restore[0]["version"]}')
        assert 'nknown' not in response and 'Usage' not in response, response
        confirm_when_checked(server)
        server.wait_for_exit(900)
        state = wait_for_restore_state(server.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()
    assert block_at(folder, *RESTORED) == 'minecraft:diamond_block', 'the undo put the diamond block back'
    assert block_at(folder, *KEPT) == 'minecraft:diamond_block'
