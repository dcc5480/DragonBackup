"""End-to-end tests of the Bukkit plugin on real Paper, Purpur and Spigot servers.

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_bukkit_server.py -v

Before Minecraft 26.1, Bukkit keeps each dimension in its own folder (<level-name>,
<level-name>_nether, <level-name>_the_end); from 26.1 Paper has all of them inside
<level-name>, while Spigot keeps the three folders, each laid out as Minecraft's own.
The plugin takes every folder from the server, backs them up as one snapshot and restores
them together; a custom level-name makes sure no folder name is assumed.
"""

import os
import re
import time
from pathlib import Path

import pytest

from harness.fetch import release
from harness.server import (TestServer, built_bukkit_plugin_jar, restore_state_file, stop_before_the_swap, kept_by_restore, refuses_restore_while_open,
                            wait_for_restore_state,
                            wait_until_gone)
from harness.world import block_at, day_time, dimension
from files_doc import assert_documented
from java_cli import cli

LEVEL = 'survival'
ENDED = {'swapped', 'swapped_preserve_failed', 'swap_failed'}
X, Y, Z = 3, 100, 5  # inside chunk 0,0 in every dimension


def dragonbackup_cli(*args):
    return cli(*args)


def set_blocks(server, block):
    """Unsaved changes in the overworld and in the nether (separate folders on Bukkit)."""
    for dimension in ('minecraft:overworld', 'minecraft:the_nether'):
        server.command(f'execute in {dimension} run forceload add 0 0')
        server.command(f'execute in {dimension} run setblock {X} {Y} {Z} {block}')


def nether(world_folder):
    own = world_folder.parent / f'{world_folder.name}_nether'
    return dimension(own if own.is_dir() else world_folder, 'the_nether')


def save_folders(mc_version, loader='paper'):
    if release(mc_version) >= (2601, 0) and loader != 'spigot':
        return [LEVEL]
    return [LEVEL, f'{LEVEL}_nether', f'{LEVEL}_the_end']


def restored_world(restored, mc_version, loader='paper'):
    """A snapshot of one save folder restores to the output folder itself; several are
    restored into subfolders by name."""
    return restored if len(save_folders(mc_version, loader)) == 1 else restored / LEVEL


def unforced_save(loader, mc_version):
    """Whether the save before a backup says it left out the disk flush: Paper's chunk system
    (1.19.4 on, Purpur too) and Minecraft's own storage found by type on Spigot 1.18+, waited
    for off the server thread; Spigot 1.16-1.17 keep their own full save, with region files
    whose force is left out. Older Paper forces none by default, so has nothing to leave out."""
    v = [int(p) for p in mc_version.split('.')] + [0]
    return v[:3] >= ([1, 19, 4] if loader in ('paper', 'purpur') else [1, 16, 0])


@pytest.mark.parametrize('loader,mc_version', [
    ('paper', '1.16.5'), ('paper', '1.17.1'), ('paper', '1.18.2'), ('paper', '1.19.4'), ('paper', '1.20.6'), ('paper', '1.21.1'),
    ('paper', '26.3'), ('paper', '26.4.1'), ('purpur', '26.4.1'), ('spigot', '1.16.5'), ('spigot', '1.17.1'), ('spigot', '1.18.2'), ('spigot', '1.20.4'),
    ('spigot', '1.21.1'), ('spigot', '26.4.1')])
def test_paper_backs_up_and_restores_every_world_folder(tmp_path, loader, mc_version):
    server = TestServer(tmp_path / 'server', mc_version, loader=loader, mods=[built_bukkit_plugin_jar()],
                        properties={'level-name': LEVEL}, dragonbackup_config=TestServer.engine_config())
    server.prepare()
    root = server.root
    # A world folder the server does not load (as a Multiverse world might be): it must
    # stay out of the game folder snapshot too.
    (root / 'lobby' / 'region').mkdir(parents=True)
    (root / 'lobby' / 'level.dat').write_bytes(b'\x1f\x8b')
    server.start()
    try:
        # A save without flush just before (as an autosave) skips, from 1.18 on, chunks it saved
        # in the last 10 s; the backup's save must still take the change made since.
        set_blocks(server, 'minecraft:iron_block')
        server.command('save-all')
        set_blocks(server, 'minecraft:gold_block')
        server.command('time set 1234')
        # A chunk far away, just generated and changed, that the server unloads as the backup starts.
        for command in ('forceload add 4000 4000', 'setblock 4000 100 4000 minecraft:gold_block', 'forceload remove 4000 4000'):
            server.command(f'execute in minecraft:overworld run {command}')
        # No save-all since: the plugin must save every world before copying it.
        mark = server.line_count()
        server.command('dragonbackup start')
        result = server.wait_for_log(r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED',
                                     timeout=900, start=mark)
        assert 'complete' in result, result
        unforced = server.lines_since(mark, r'without the disk flush')
        assert bool(unforced) == unforced_save(loader, mc_version), unforced
        if loader == 'spigot' and mc_version.startswith(('1.16.', '1.17.')):
            # Their region files are opened with DSYNC (sync-chunk-writes): the save's writes go
            # through a channel without it, or a hard disk can keep the server past its watchdog.
            unsynced = re.search(r'(\d+) write\(s\) not waiting for the disk', unforced[-1])
            assert unsynced and int(unsynced.group(1)) > 0, unforced

        store = root / 'dragon_backups' / LEVEL
        restored = tmp_path / 'restored'
        proc = dragonbackup_cli('--store', str(store), 'restore', '0', str(restored))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        world = restored_world(restored, mc_version, loader)
        if world != restored:
            assert sorted(p.name for p in restored.iterdir()) == save_folders(mc_version, loader)
        assert block_at(world, X, Y, Z) == 'minecraft:gold_block'
        assert block_at(nether(world), X, Y, Z) == 'minecraft:gold_block'
        assert block_at(world, 4000, 100, 4000) == 'minecraft:gold_block'
        assert 1234 <= day_time(world) < 1234 + 20 * 120

        env_store = next((root / 'dragon_backups' / '_gamefolders').iterdir())
        env = tmp_path / 'environment'
        proc = dragonbackup_cli('--store', str(env_store), 'restore', '0', str(env), '--confirm')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (env / 'plugins' / 'DragonBackup' / 'dragonbackup.json').exists()
        for folder in (*save_folders(mc_version, loader), 'lobby', 'dragon_backups', 'bluemap'):
            assert not (env / folder).exists(), f'{folder} leaked into the game folder snapshot'

        # Change both dimensions, then restore snapshot 0 in game: the server stops and a
        # helper swaps every folder back once the server process has exited.
        set_blocks(server, 'minecraft:diamond_block')
        server.command('dragonbackup restore 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()

    assert block_at(server.world, X, Y, Z) == 'minecraft:gold_block'
    assert block_at(nether(server.world), X, Y, Z) == 'minecraft:gold_block'
    assert dragonbackup_cli('--store', str(root / 'dragon_backups' / LEVEL), 'verify', 'all', '--deep').returncode == 0
    assert_documented(root, 'bukkit', worlds=[p for p in root.iterdir() if (p / 'level.dat').is_file()])

    # The server starts again on the restored worlds.
    restarted = TestServer(root, mc_version, loader=loader, properties=dict(server.properties))
    restarted.start()
    try:
        assert 'nknown' not in restarted.command('dragonbackup list')
        assert 'nknown' not in restarted.command('dbackup list'), 'the /dbackup alias is missing'
    finally:
        restarted.stop()
    assert block_at(server.world, X, Y, Z) == 'minecraft:gold_block'


@pytest.mark.parametrize('mc_version', ['1.8.8', '1.12.2'])
def test_older_paper_backs_up_every_world_folder(tmp_path, mc_version):
    """Before 1.13 there is no /execute in; the unsaved change is the world time."""
    server = TestServer(tmp_path / 'server', mc_version, loader='paper', mods=[built_bukkit_plugin_jar()],
                        properties={'level-name': LEVEL}, dragonbackup_config=TestServer.engine_config())
    with server:
        server.command('time set 1234')
        mark = server.line_count()
        server.command('dragonbackup start')
        result = server.wait_for_log(r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED',
                                     timeout=900, start=mark)
        assert 'complete' in result, result
        store = server.root / 'dragon_backups' / LEVEL
        refuses_restore_while_open(server, store)
    restored = tmp_path / 'restored'
    proc = dragonbackup_cli('--store', str(store), 'restore', '0', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert sorted(p.name for p in restored.iterdir()) == save_folders(mc_version)
    assert (restored / f'{LEVEL}_nether' / 'DIM-1').is_dir()
    assert 1234 <= day_time(restored / LEVEL) < 1234 + 20 * 120
    assert dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0


@pytest.mark.parametrize('loader,mc_version', [('paper', '1.21.1'), ('paper', '26.4.1'), ('purpur', '1.21.11'), ('spigot', '1.21.1'), ('spigot', '26.4.1')])
def test_world_and_environment_restore(tmp_path, loader, mc_version):
    """Restoring the world with its game folder: every folder of the world (split ones
    before 26.1) is the restored one, the game folder comes back, the plugin's settings and
    a world the server does not load stay as they are."""
    server = TestServer(tmp_path / 'server', mc_version, loader=loader, mods=[built_bukkit_plugin_jar()],
                        properties={'level-name': LEVEL}, dragonbackup_config=TestServer.engine_config())
    server.prepare()
    root = server.root
    (root / 'config').mkdir(exist_ok=True)
    (root / 'config' / 'marker_a.txt').write_text('v1\n')
    (root / 'lobby' / 'region').mkdir(parents=True)
    (root / 'lobby' / 'level.dat').write_bytes(b'\x1f\x8b')
    server.start()
    try:
        set_blocks(server, 'minecraft:gold_block')
        mark = server.line_count()
        server.command('dragonbackup start')
        assert 'succeeded' in server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)
        (root / 'config' / 'marker_a.txt').write_text('v2\n')
        (root / 'lobby' / 'level.dat').write_bytes(b'\x1f\x8b current')
        (root / 'plugins' / 'DragonBackup' / 'note.txt').write_text('current\n')
        set_blocks(server, 'minecraft:diamond_block')
        server.command('save-all flush')
        server.command('dragonbackup restore 0 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()

    assert f'plugins/{built_bukkit_plugin_jar().name}' in kept_by_restore(state), 'the plugin was written again, not left as it was'
    # Its few files all changed since, but most chunks in them did not.
    log = next((Path(state['store_path']) / 'private' / 'logs').glob('dragonbackup-*.log')).read_text(encoding='utf-8')
    assert re.search(r'chunks taken from the files there: [1-9]', log), 'the world was restored whole'
    assert (root / 'config' / 'marker_a.txt').read_text() == 'v1\n'
    assert block_at(server.world, X, Y, Z) == 'minecraft:gold_block'
    assert block_at(nether(server.world), X, Y, Z) == 'minecraft:gold_block'
    assert sorted(p.name for p in root.iterdir() if p.name.startswith(LEVEL)) == save_folders(mc_version, loader)
    assert (root / 'lobby' / 'level.dat').read_bytes() == b'\x1f\x8b current'
    assert (root / 'plugins' / 'DragonBackup' / 'note.txt').read_text() == 'current\n'


@pytest.mark.skipif(os.name == 'nt', reason='kills the helper with POSIX tools')
@pytest.mark.parametrize('loader,mc_version', [('paper', '1.21.1'), ('paper', '26.4.1'), ('paper', '1.12.2')])
def test_a_restore_stopped_before_its_swap_is_cancelled_at_the_next_start(tmp_path, loader, mc_version):
    """The server and the helper that would swap a restore in stop before anything was moved (a
    kill, a power cut): the next start cancels the restore, changes nothing and says so, no
    later stop swaps it in, and the same restore run again works."""
    server = TestServer(tmp_path / 'server', mc_version, loader=loader, mods=[built_bukkit_plugin_jar()],
                        properties={'level-name': LEVEL}, dragonbackup_config=TestServer.engine_config())
    server.prepare()
    root = server.root
    note, world_note = root / 'plugins' / 'extra-notes.txt', root / LEVEL / 'made-after-the-backup.txt'
    note.write_text('v1\n')

    def start_and_stop_again():
        mark = server.line_count()
        server.start()
        assert server.lines_since(mark, r'stopped before it was put in place: it is cancelled')
        wait_until_gone(restore_state_file(root))
        assert world_note.exists() and note.read_text() == 'v2\n', 'a cancelled restore changed something'
        server.stop()
        assert world_note.exists() and note.read_text() == 'v2\n', 'a cancelled restore was swapped in at a later stop'
        server.start()

    server.start()
    try:
        for command in ('start', 'start gf'):
            mark = server.line_count()
            server.command(f'dragonbackup {command}')
            result = server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed|Game folder backup #\d+ complete', timeout=900, start=mark)
            assert 'fail' not in result, result
        world_note.write_text('gone after the restore\n')
        note.write_text('v2\n')
        for restore, status in (('gf 0', 'prepared_external_swap'), ('0', 'prepared')):
            server.command(f'dragonbackup restore {restore}')
            server.command('dragonbackup restore confirm')
            stop_before_the_swap(server, status)
            start_and_stop_again()
        server.command('dragonbackup restore 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        # The server's process stayed until the restore was in place.
        assert wait_for_restore_state(root, ENDED, timeout=5)['status'] == 'swapped'
        assert not world_note.exists() and note.read_text() == 'v2\n'
        server.start()
        assert 'nknown' not in server.command('dragonbackup list')
    finally:
        server.stop()


@pytest.mark.parametrize('loader,mc_version', [('paper', '1.21.1'), ('paper', '26.4.1'), ('purpur', '26.4.1'), ('spigot', '1.21.1')])
def test_environment_restore(tmp_path, loader, mc_version):
    """Restoring a game folder snapshot in game puts plugins and configs back after the
    server exits, and leaves every world folder (split ones before 26.1) alone, and what the
    plugin's game folder rules leave out as it is."""
    server = TestServer(tmp_path / 'server', mc_version, loader=loader, mods=[built_bukkit_plugin_jar()],
                        properties={'level-name': LEVEL}, dragonbackup_config=TestServer.engine_config())
    server.prepare()
    root = server.root
    (root / 'config').mkdir(exist_ok=True)
    (root / 'config' / 'marker_a.txt').write_text('v1\n')
    (root / 'plugins' / 'extra-notes.txt').write_text('kept in snapshot 0\n')
    (root / 'lobby' / 'region').mkdir(parents=True)  # a world the server does not load
    (root / 'lobby' / 'level.dat').write_bytes(b'\x1f\x8b')
    (root / 'bluemap').mkdir()
    (root / 'bluemap' / 'tile.txt').write_text('v1\n')
    server.start()
    try:
        rules = root / 'plugins' / 'DragonBackup' / 'rules' / 'gamefolder-backup.txt'
        for name in ('world-backup.txt', 'world-restore.txt', 'gamefolder-restore.txt'):
            assert (rules.parent / name).exists(), name
        own = [root / LEVEL / 'dragonbackup' / 'rules' / name for name in ('backup.txt', 'restore.txt')]
        deadline = time.monotonic() + 60  # written just after the server says it is up
        while not all(p.exists() for p in own) and time.monotonic() < deadline:
            time.sleep(0.2)
        assert all(p.exists() for p in own), f"the world's own rules: {[p.name for p in own if p.exists()]}"
        with rules.open('a') as f:
            f.write('\nbluemap/\n')
        set_blocks(server, 'minecraft:gold_block')
        mark = server.line_count()
        server.command('dragonbackup start gamefolder')
        result = server.wait_for_log(r'Game folder backup #\d+ complete|failed', timeout=900, start=mark)
        assert 'fail' not in result.lower(), result
        env_store = next((root / 'dragon_backups' / '_gamefolders').iterdir())
        contents = tmp_path / 'env-snapshot-0'
        proc = dragonbackup_cli('--store', str(env_store), 'restore', '0', str(contents), '--confirm')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (contents / 'config' / 'marker_a.txt').exists()
        assert (contents / 'plugins' / built_bukkit_plugin_jar().name).exists()
        for folder in (*save_folders(mc_version, loader), 'lobby', 'dragon_backups', 'bluemap'):
            assert not (contents / folder).exists(), f'{folder} leaked into the game folder snapshot'

        (root / 'config' / 'marker_a.txt').write_text('v2\n')
        (root / 'config' / 'marker_b.txt').write_text('new after snapshot\n')
        (root / 'plugins' / 'extra-notes.txt').unlink()
        (root / 'bluemap' / 'tile.txt').write_text('v2\n')
        # A world change after the snapshot must survive the game folder restore.
        server.command('save-all flush')
        set_blocks(server, 'minecraft:diamond_block')
        server.command('dragonbackup restore gamefolder 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()

    assert f'plugins/{built_bukkit_plugin_jar().name}' in kept_by_restore(state), 'the plugin was written again, not left as it was'
    assert (root / 'config' / 'marker_a.txt').read_text() == 'v1\n'
    assert not (root / 'config' / 'marker_b.txt').exists()
    assert (root / 'plugins' / 'extra-notes.txt').read_text() == 'kept in snapshot 0\n'
    assert (root / 'bluemap' / 'tile.txt').read_text() == 'v2\n', 'what the rules leave out was not kept'
    assert block_at(server.world, X, Y, Z) == 'minecraft:diamond_block'
    assert block_at(nether(server.world), X, Y, Z) == 'minecraft:diamond_block'
    assert sorted(p.name for p in root.iterdir() if p.name.startswith(LEVEL)) == save_folders(mc_version, loader)
    assert (root / 'lobby' / 'level.dat').exists(), 'a world the server did not load was lost'
    for store in (root / 'dragon_backups' / LEVEL, env_store):
        proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
        assert proc.returncode == 0, (store, proc.stdout + proc.stderr)
    listing = dragonbackup_cli('--store', str(root / 'dragon_backups' / LEVEL), 'list').stdout
    assert 'Pre-restore' in listing, listing

    restarted = TestServer(root, mc_version, loader=loader, properties=dict(server.properties))
    restarted.start()
    try:
        assert 'nknown' not in restarted.command('dragonbackup list gamefolder')
    finally:
        restarted.stop()
