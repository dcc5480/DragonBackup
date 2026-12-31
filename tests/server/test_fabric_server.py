"""End-to-end mod tests on real headless Fabric servers.

Each test downloads (and caches) the server, loader, Fabric API and a JDK, builds the
mod for that version, and drives the server over RCON. Run with:

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server -v
"""
import contextlib
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import pytest

from harness.server import (TestServer, built_fabric_mod_jar, fabric_api_jar_for, fabric_runtime_versions,
                            held_lock, kept_by_restore, restore_state_file, wait_for_restore_state, wait_until_gone)
from harness.world import block_at, day_time, entities_in_chunk
from files_doc import assert_documented
from java_cli import cli

# Every Fabric target in the CI matrix, plus the versions at the ends of each jar's declared
# range (tested_versions); each runs the jar that claims it.
FABRIC_TARGETS = sorted(fabric_runtime_versions(), key=lambda v: [int(p) for p in v.split('.')])

MARKER = (3, 100, 3)  # x, y, z inside chunk (0, 0)


def dragonbackup_cli(*args):
    return cli(*args)


def link_folder(link: Path, target: Path) -> None:
    """A symbolic link, or on Windows where this user may not make one, a junction (which
    mklink /J makes without special rights; ">" rules go through both alike)."""
    try:
        os.symlink(target, link, target_is_directory=True)
    except OSError:
        if os.name != 'nt':
            raise
        subprocess.run(['cmd', '/c', 'mklink', '/J', str(link), str(target)], check=True, capture_output=True)


def start_backup(server: TestServer) -> str:
    mark = server.line_count()
    response = server.command('dragonbackup start')
    assert 'nknown' not in response and 'ncorrect' not in response, f'/dragonbackup not available: {response!r}'
    return server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)


def unforced_save(mc_version: str) -> bool:
    """Whether the save before a backup leaves out the disk flush (UnforcedSave): the mixins
    apply from 1.16 on, except 1.17, which keeps its own flush; the 1.14.4 jar (also run on
    1.15.2) has none."""
    parts = [int(p) for p in mc_version.split('.')] + [0]
    return parts[0] > 1 or (parts[1] >= 16 and parts[:3] != [1, 17, 0])


@pytest.mark.parametrize('mc_version', FABRIC_TARGETS)
def test_backup_captures_unsaved_changes_and_restores_exactly(tmp_path, mc_version):
    # DRAGONBACKUP_TEST_MOD_JAR tests a prebuilt jar instead (e.g. an older release; use -k to pick the version).
    mod = os.environ.get('DRAGONBACKUP_TEST_MOD_JAR') or built_fabric_mod_jar(mc_version)
    api = fabric_api_jar_for(mc_version)
    # A diffThreshold other than the default, which the engine must be given.
    server = TestServer(tmp_path / 'server', mc_version, mods=[mod, api],
                        dragonbackup_config=TestServer.engine_config(diffThreshold=0.4))
    x, y, z = MARKER
    with server:
        server.command('forceload add 0 0')
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        server.command(f'summon minecraft:armor_stand {x + 0.5} {y + 1} {z + 0.5} '
                       '{NoGravity:1b,Tags:["dragonbackup_test"],Rotation:[33.0f,0.0f]}')
        server.command('time set 1234')
        # A file the second backup leaves out of its copy: older than the first, and last by name,
        # so that the first does not mark it for the rolling read.
        old = server.root / 'world' / 'zz' / 'old.dat'
        old.parent.mkdir()
        old.write_bytes(b'not changed since')
        os.utime(old, (time.time() - 3600,) * 2)
        # No save-all: the mod itself must flush this state before copying the world.
        mark = server.line_count()
        result = start_backup(server)
        assert 'succeeded' in result, result
        unforced = server.lines_since(mark, r'storage waits, without the disk flush')
        assert bool(unforced) == unforced_save(mc_version), unforced
        server.wait_for_log(r'Starting the first backup\.\.\. it stores everything', timeout=1, start=mark)
        # The jars the first backup kept as they are, recompressed in the background after it.
        server.wait_for_log(r'Jars recompressed in .*"groups":[1-9]', timeout=300, start=mark)
        server.wait_for_log(r'Spawning backup process: .* --diff-threshold 0\.4 ', timeout=1)
        # Over RCON a command answered later replies at once (some servers send no reply otherwise).
        assert 'Reading the backups' in server.command('dragonbackup list')
        # Changes after the backup must not appear in the restored snapshot.
        server.command(f'setblock {x} {y} {z} minecraft:diamond_block')
        # The next backup's copy leaves out what did not change (the engine's CopyIndex, called
        # from the mod; were that call to fail, the copy would only warn and take every file).
        mark = server.line_count()
        result = start_backup(server)
        assert 'succeeded' in result, result
        server.wait_for_log(r'Left [1-9]\d* file\(s\) .* unchanged since the last backup out of the world copy', timeout=1, start=mark)
        assert not server.lines_since(mark, r'The world copy takes every file')

    store = server.root / 'dragon_backups' / 'world'
    restored = tmp_path / 'restored'
    proc = dragonbackup_cli('--store', str(store), 'restore', '0', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr

    assert block_at(restored, x, y, z) == 'minecraft:gold_block'
    stands = [e for e in entities_in_chunk(restored, 0, 0) if 'dragonbackup_test' in e.get('Tags', [])]
    assert len(stands) == 1
    assert float(stands[0]['Rotation'][0]) == 33.0
    assert type(stands[0]['Rotation'][0]).__name__ == 'Float'
    ticks = day_time(restored)
    assert 1234 <= ticks < 1234 + 20 * 120, ticks

    second = tmp_path / 'second'
    proc = dragonbackup_cli('--store', str(store), 'restore', '1', str(second))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert block_at(second, x, y, z) == 'minecraft:diamond_block'
    assert (second / 'zz' / 'old.dat').read_bytes() == b'not changed since'

    proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr


@pytest.mark.parametrize('mc_version', FABRIC_TARGETS[-1:])  # the same code on every version
def test_start_all_backs_up_the_environment_and_every_world(tmp_path, mc_version):
    mod = os.environ.get('DRAGONBACKUP_TEST_MOD_JAR') or built_fabric_mod_jar(mc_version)
    server = TestServer(tmp_path / 'server', mc_version, mods=[mod, fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config())
    with server:
        server.command('save-all flush')
        # Another world in saves/, as a singleplayer game folder has.
        shutil.copytree(server.root / 'world', server.root / 'saves' / 'Other',
                        ignore=shutil.ignore_patterns('session.lock'))
        mark = server.line_count()
        server.command('dragonbackup start all')  # asks for confirmation
        server.command('dragonbackup start all')
        result = server.wait_for_log(r'All-world backup (complete|finished|aborted|failed)', timeout=900, start=mark)
        assert 'All-world backup complete. Backed up 2 worlds.' in result, result
    dragon = server.root / 'dragon_backups'
    # One game folder snapshot (linked to no world) and one snapshot per world, all named for start all.
    for store in (dragon / 'world', dragon / 'Other', *(dragon / '_gamefolders').iterdir()):
        proc = dragonbackup_cli('--store', str(store), 'info', '0')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert json.loads(proc.stdout)['name'] == 'All-world backup', (store, proc.stdout[:500])


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_world_and_environment_restore_on_dedicated_server(tmp_path, mc_version):
    """Restoring a world together with its game folder: the world is the restored one alone
    (a region file written since does not leak into it), the game folder comes back, and
    Dragon Backup's own settings stay as they are. Backups run the engine with backupThreads,
    the restore with restoreThreads. The engine an earlier version of the mod unpacked is
    deleted, and the one in use is left out of backups."""
    server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        properties={'level-name': 'survival'},
                        dragonbackup_config=TestServer.engine_config(backupThreads=1, restoreThreads=3))
    server.prepare()
    root = server.root
    (root / 'config' / 'marker_a.txt').write_text('v1\n')
    older_engine = root / 'config' / 'dragonbackup' / 'cli' / 'dragonbackup-cli-00c0ffee-1234.jar'
    older_engine.parent.mkdir(parents=True, exist_ok=True)
    older_engine.write_bytes(b'an engine an earlier version unpacked')
    x, y, z = MARKER
    explored = server.world / 'region' / 'r.2.2.mca'
    server.start()
    try:
        server.command('forceload add 0 0')
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        assert 'succeeded' in start_backup(server)
        assert not older_engine.exists(), "an earlier version's engine is deleted"
        assert any(older_engine.parent.glob('dragonbackup-cli-*.jar')), 'the engine in use stays'
        server.command(f'setblock {x} {y} {z} minecraft:diamond_block')
        server.command('forceload add 1100 1100')
        server.command('setblock 1100 100 1100 minecraft:emerald_block')
        server.command('save-all flush')
        time.sleep(2)
        assert explored.exists(), 'the far chunk was not saved'
        (root / 'config' / 'marker_a.txt').write_text('v2\n')
        (root / 'config' / 'dragonbackup' / 'note.txt').write_text('current\n')
        server.command('dragonbackup restore 0 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
    finally:
        server.stop()

    state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'}, timeout=10)
    assert state['status'] == 'swapped', state
    assert f'mods/{built_fabric_mod_jar(mc_version).name}' in kept_by_restore(state), 'the mod was written again, not left as it was'
    # Its few files all changed since, but most chunks in them did not.
    log = next((Path(state['store_path']) / 'private' / 'logs').glob('dragonbackup-*.log')).read_text(encoding='utf-8')
    assert re.search(r'chunks taken from the files there: [1-9]', log), 'the world was restored whole'
    backups = server.lines_since(0, r'Spawning (game folder )?backup process: ')
    restores = server.lines_since(0, r'Spawning (game folder )?restore process: ')
    assert backups and all(' --threads 1 ' in line for line in backups), backups
    assert restores and all(' --threads 3 ' in line for line in restores), restores
    assert block_at(server.world, x, y, z) == 'minecraft:gold_block'
    assert not explored.exists(), 'a region file written after the snapshot leaked into the restored world'
    assert (root / 'config' / 'marker_a.txt').read_text() == 'v1\n'
    assert (root / 'config' / 'dragonbackup' / 'note.txt').read_text() == 'current\n', "Dragon Backup's settings are kept"
    # Every file Dragon Backup left, in and beside the server folder, is named in files.md.
    assert_documented(root, 'server', worlds=[server.world], allow=['config/dragonbackup/note.txt'])


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_a_store_outside_the_game_folder(tmp_path, mc_version):
    """backupStore set to an absolute path outside the game folder (on another drive when
    DRAGONBACKUP_OTHER_DRIVE names a folder there, where a restore's folders can only be
    moved by copying them): the backups (the game folder's too) go there, in a folder named
    after the game folder, a world restore
    works (staged in the store's temporary folder, so on that drive), and the game folder
    gets no dragon_backups. engineMemoryMB reaches the engine, and the world's copy leaves out
    what its backup does, and goes through the link a ">" rule names (restored as a folder)."""
    other = os.environ.get('DRAGONBACKUP_OTHER_DRIVE')
    outside = Path(tempfile.mkdtemp(dir=other)) if other else tmp_path / 'elsewhere'
    store_root = outside / 'Dragon Backup store'
    store_root.mkdir(parents=True)  # backupStore outside the game folder must exist
    server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        properties={'level-name': 'survival'},
                        dragonbackup_config=TestServer.engine_config(backupStore=str(store_root), engineMemoryMB=768))
    server.prepare()
    root = server.root
    (root / 'config' / 'marker_a.txt').write_text('v1\n')
    x, y, z = MARKER
    try:
        server.start()
        try:
            server.command('forceload add 0 0')
            server.command(f'setblock {x} {y} {z} minecraft:gold_block')
            # What the backup leaves out is not copied either.
            (server.world / 'backups').mkdir()
            (server.world / 'backups' / 'big.zip').write_bytes(b'0' * 4096)
            (server.world / 'keys_DO_NOT_SEND').mkdir()
            (server.world / 'keys_DO_NOT_SEND' / 'k').write_text('secret')
            shared = tmp_path / 'shared-data'
            shared.mkdir()
            (shared / 'notes.txt').write_text('through the link\n')
            link_folder(server.world / 'linked', shared)
            rules = root / 'config' / 'dragonbackup' / 'rules' / 'world-backup.txt'
            rules.write_text(rules.read_text() + '\n>linked\n')
            assert 'succeeded' in start_backup(server)
            # Below the game's priority: nice where there is one, the engine's --priority for Windows.
            nice = '' if os.name == 'nt' else '/usr/bin/nice -n 5 '
            server.wait_for_log(rf'Spawning backup process: {nice}\S+ (--enable-native-access=ALL-UNNAMED )?-Xmx768m -jar '
                                r'\S+ --threads \d+ --priority below-normal mod-backup ', timeout=1)
            server.wait_for_log(r'The world copy leaves out 2 path\(s\) its backup leaves out: backups/, keys_DO_NOT_SEND/', timeout=1)
            server.command(f'setblock {x} {y} {z} minecraft:diamond_block')
            (root / 'config' / 'marker_a.txt').write_text('v2\n')
            server.command('dragonbackup restore 0')
            server.command('dragonbackup restore confirm')
            server.wait_for_exit(900)
            wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        finally:
            server.stop()

        state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'}, timeout=10)
        assert state['status'] == 'swapped', state
        assert block_at(server.world, x, y, z) == 'minecraft:gold_block'
        linked = server.world / 'linked'
        assert not linked.is_symlink() and not getattr(os.path, 'isjunction', lambda p: False)(linked), \
            'backed up through, restored as a folder'
        assert (server.world / 'linked' / 'notes.txt').read_text() == 'through the link\n'
        assert (tmp_path / 'shared-data' / 'notes.txt').is_file()
        assert (root / 'config' / 'marker_a.txt').read_text() == 'v2\n', 'a world restore leaves the game folder'
        assert not (root / 'dragon_backups').exists()
        pack = store_root / 'server'  # a folder per game folder, named after it
        assert (pack / 'survival' / 'store.db').is_file()
        assert state['rollback_world_path'].startswith(str(store_root)), state
        assert any((pack / '_gamefolders').iterdir())
        proc = dragonbackup_cli('--store', str(pack / 'survival'), 'verify', 'all', '--deep')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert [p.name for p in store_root.iterdir()] == ['server']
        assert_documented(root, 'server', worlds=[server.world], backup_root=pack)
    finally:
        if other:
            shutil.rmtree(outside, ignore_errors=True)


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_problems_are_listed_and_an_empty_server_is_not_backed_up_again(tmp_path, mc_version):
    """backupGameFolder false: a backup of the world alone, unless asked for the game folder. A
    failed backup and a mirror that cannot be updated are in /dragonbackup problems (nobody was
    online to see them) until a backup goes well. The first scheduled backup is made, the next is
    not, as nobody has played (skipIfNobodyPlayed)."""
    (tmp_path / 'file').write_text('no folder can be made in a file')
    server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        properties={'pause-when-empty-seconds': '0'},
                        dragonbackup_config=TestServer.engine_config(backupGameFolder=False, mirrorFolders=[str(tmp_path / 'file' / 'mirror')]))
    stores = server.root / 'dragon_backups'
    with server:
        assert 'No errors or warnings' in server.command('dragonbackup problems')
        mark = server.line_count()
        assert 'succeeded' in start_backup(server)
        assert not (stores / '_gamefolders').exists(), 'the game folder was backed up unasked'
        server.wait_for_log(r'\[chat\] .*irror', timeout=120, start=mark)
        listed = server.command('dragonbackup problems')
        assert 'backup warning: ' in listed and 'irror' in listed, listed
        assert 'The latest backup had 1 warning: see /dragonbackup problems' in server.command('dragonbackup status')
        mark = server.line_count()
        server.command('dragonbackup start gamefolder')
        server.wait_for_log(r'\[chat\] .*Game folder backup #0 complete', timeout=600, start=mark)
        assert len(list(stores.glob('_gamefolders/*/snapshots/*.json'))) == 1

        mark = server.line_count()
        server.command('dragonbackup schedule 0 1')
        result = server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=240, start=mark)
        assert 'succeeded' in result, result
        assert 'if anyone comes online by then' in server.command('dragonbackup schedule')
        server.wait_for_log(r'Scheduled backup skipped: nobody has been online since the last one', timeout=240, start=mark)
        assert len(list(stores.glob('world/snapshots/*.json'))) == 2, 'one asked for and the first scheduled'
        server.command('dragonbackup schedule off')


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_damage_in_the_store_is_an_error_and_a_backup_repairs_it(tmp_path, mc_version):
    """The check after a backup finds damaged data in the world's store and the game folder's:
    an error in chat, a new backup by itself that repairs it, and nothing more after that."""
    server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config(storeCheckEvery=1))
    stores = server.root / 'dragon_backups'

    def damage(store):
        with contextlib.closing(sqlite3.connect(store / 'store.db')) as conn, conn:
            rowid, data = conn.execute('SELECT rowid, data FROM files WHERE length(data) > 100 ORDER BY rowid LIMIT 1').fetchone()
            middle = len(data) // 2
            conn.execute('UPDATE files SET data = ? WHERE rowid = ?', (data[:middle] + bytes([data[middle] ^ 1]) + data[middle + 1:], rowid))

    with server:
        mark = server.line_count()
        assert 'succeeded' in start_backup(server)
        assert 'damaged' not in server.wait_for_log(r'Stores checked: ', timeout=300, start=mark)
        world = stores / server.world.name
        (environment,) = (stores / '_gamefolders').iterdir()
        damage(world)
        damage(environment)

        mark = server.line_count()
        assert 'succeeded' in start_backup(server)
        said = server.wait_for_log(r'\[chat\] .*Damage found in the stored backups', timeout=300, start=mark)
        assert 'of this world and the game folder: ' in said and 'A new backup starts now and repairs what it can' in said, said
        repair = server.line_count()
        assert 'succeeded' in server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=600, start=repair)
        server.wait_for_log(r'\[chat\] .*Damage in the store: 1 of 1 damaged version', timeout=60, start=repair)
        assert 'damaged' not in server.wait_for_log(r'Stores checked: ', timeout=300, start=repair)
        (snapshot,) = (world / 'private' / 'snapshots').glob('*_2.json')
        assert json.loads(snapshot.read_text())['initiated_by']['kind'] == 'check'
        listed = server.command('dragonbackup problems')
        assert 'backup error: Damage found' in listed, listed
        assert len(list((world / 'snapshots').glob('*.json'))) == 3, 'one backup more, by itself, and no other'

    # With a mirror, set while the server is stopped, it repairs them and no backup starts.
    server.dragonbackup_config['mirrorFolders'] = [str(tmp_path / 'mirrors')]
    with server:
        mark = server.line_count()
        assert 'succeeded' in start_backup(server)
        assert 'damaged' not in server.wait_for_log(r'Stores checked: ', timeout=300, start=mark)
        damage(world)
        damage(environment)
        mark = server.line_count()
        assert 'succeeded' in start_backup(server)
        said = server.wait_for_log(r'\[chat\] .*Damage found in the stored backups', timeout=300, start=mark)
        assert 'All were repaired from a mirror. The disk may be failing' in said, said
        time.sleep(5)
        assert len(list((world / 'snapshots').glob('*.json'))) == 5, 'no backup by itself'
    for store in (world, environment):
        proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
        assert proc.returncode == 0, proc.stdout + proc.stderr


@pytest.mark.skipif(sys.platform != 'darwin', reason='makes a small disk with hdiutil (macOS)')
@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_backups_keep_space_free(tmp_path, mc_version):
    """With the store and temp copies on a disk with less than 1 GB free: a backup is not
    started (saying how to back up anyway), "start force" backs up, so does a chunk backup with
    force, and a scheduled backup is skipped. A restore written there is not started either
    (saying how to restore anyway), and "restore N force" restores."""
    image, volume = tmp_path / 'disk.dmg', tmp_path / 'volume'
    subprocess.run(['hdiutil', 'create', '-size', '900m', '-fs', 'APFS', '-volname', 'DBSPACE', '-type', 'UDIF', str(image)],
                   check=True, capture_output=True)
    volume.mkdir()
    subprocess.run(['hdiutil', 'attach', '-nobrowse', '-mountpoint', str(volume), str(image)], check=True, capture_output=True)
    try:
        store = volume / 'store'
        store.mkdir()  # backupStore outside the game folder must exist
        # pause-when-empty-seconds: an empty server would stop ticking, and its schedule with it.
        server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                            properties={'pause-when-empty-seconds': '0'},
                            dragonbackup_config=TestServer.engine_config(backupStore=str(store), tempCopyBase=str(volume / 'temp')))
        with server:
            mark = server.line_count()
            server.command('dragonbackup start')
            server.wait_for_log(r'Backup not started: Only .* backups keep at least .* /dragonbackup start force backs up anyway',
                                timeout=300, start=mark)
            assert not list(store.glob('**/snapshots/*.json'))
            mark = server.line_count()
            server.command('dragonbackup start force')
            result = server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)
            assert 'succeeded' in result, result
            server.wait_for_log(r'Spawning backup process: .* --keep-free=0', timeout=1, start=mark)
            mark = server.line_count()
            server.command('dragonbackup start chunks 0 0 15 15')
            server.wait_for_log(r'Backup not started: Only .* Adding force to /dragonbackup start chunks', timeout=300, start=mark)
            mark = server.line_count()
            server.command('dragonbackup start chunks 0 0 15 15 overworld force')
            result = server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)
            assert 'succeeded' in result, result
            mark = server.line_count()
            server.command('dragonbackup schedule 0 1')
            server.wait_for_log(r'Scheduled backup skipped: Only .* backups keep at least', timeout=240, start=mark)
            assert len(list(store.glob('*/world/snapshots/*.json'))) == 2, 'only the forced backups'
            server.command('dragonbackup schedule off')
            mark = server.line_count()
            server.command('dragonbackup restore 0')
            server.command('dragonbackup restore confirm')
            server.wait_for_log(r'Restore not started: only .* restores keep at least .* Adding force to /dragonbackup restore '
                                r'restores anyway', timeout=300, start=mark)
            mark = server.line_count()
            server.command('dragonbackup restore 0 force')
            server.command('dragonbackup restore confirm')
            server.wait_for_log(r'Spawning restore process: .* --keep-free=0', timeout=900, start=mark)
            server.wait_for_exit(900)
        state = wait_for_restore_state(tmp_path / 'server', {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        subprocess.run(['hdiutil', 'detach', '-force', str(volume)], capture_output=True)


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_backups_move_when_backup_store_changes(tmp_path, mc_version):
    """Changing backupStore to an absolute path outside the server folder moves the backups
    when the server next starts, into a folder named after the server folder: renamed on the
    same drive, or, with DRAGONBACKUP_OTHER_DRIVE, copied there and the old folder deleted at
    the second backup start after. The backups made before are there, and the next one
    continues them."""
    import json
    other = os.environ.get('DRAGONBACKUP_OTHER_DRIVE')
    outside = Path(tempfile.mkdtemp(dir=other)) if other else tmp_path / 'elsewhere'
    server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config())
    try:
        with server:
            assert 'succeeded' in start_backup(server)
        old = server.root / 'dragon_backups'
        assert (old / 'world' / 'store.db').is_file()
        config_file = server.root / 'config' / 'dragonbackup' / 'dragonbackup.json'
        config = json.loads(config_file.read_text())
        config['backupStore'] = str(outside / 'Backups')
        config_file.write_text(json.dumps(config, indent=2))
        (outside / 'Backups').mkdir(parents=True)  # backupStore outside the game folder must exist
        new = outside / 'Backups' / 'server'

        mark = server.line_count()
        server.start()
        try:
            server.wait_for_log(r'Moved the backups from .* to ', timeout=300, start=mark)
            assert (new / 'world' / 'store.db').is_file()
            assert (new / 'dragonbackup-game-folder.txt').read_text().strip() == str(server.root.resolve())
            assert 'succeeded' in start_backup(server)
            if other:
                server.wait_for_log(r"The backups' old folder, .*, left after moving them, is deleted at the next backup start",
                                    timeout=5, start=mark)
                assert old.exists(), 'deleted before the second backup start'
                assert 'succeeded' in start_backup(server)
                server.wait_for_log(r"Deleted the backups' old folder", timeout=5, start=mark)
            assert not old.exists()
        finally:
            server.stop()
        proc = dragonbackup_cli('--store', str(new / 'world'), 'list', '--json')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert len(json.loads(proc.stdout)) == (3 if other else 2), proc.stdout
    finally:
        if other:
            shutil.rmtree(outside, ignore_errors=True)


@pytest.mark.parametrize('mc_version', FABRIC_TARGETS)
def test_environment_restore_on_dedicated_server(tmp_path, mc_version):
    mod = os.environ.get('DRAGONBACKUP_TEST_MOD_JAR') or built_fabric_mod_jar(mc_version)
    api = fabric_api_jar_for(mc_version)
    # A custom level-name: the mod must use the server's real world folder, both to back it
    # up and to keep it out of game folder snapshots.
    server = TestServer(tmp_path / 'server', mc_version, mods=[mod, api],
                        properties={'level-name': 'survival'}, dragonbackup_config=TestServer.engine_config())
    server.prepare()
    root = server.root
    (root / 'config' / 'marker_a.txt').write_text('v1\n')
    (root / 'mods' / 'extra-notes.txt').write_text('kept in snapshot 0\n')
    (root / 'old copy').mkdir()  # an old world left in the server folder
    (root / 'old copy' / 'level.dat').write_bytes(b'old')
    x, y, z = MARKER
    server.start()
    try:
        server.command('forceload add 0 0')
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        mark = server.line_count()
        server.command('dragonbackup start gamefolder')
        result = server.wait_for_log(r'Game folder backup #\d+ complete|failed', timeout=900, start=mark)
        assert 'fail' not in result.lower(), result
        # Operators are told about the old world, which is backed up with the game folder.
        server.wait_for_log(r'Game folder: old copy/ holds a world', timeout=30, start=mark)
        env_store = next((root / 'dragon_backups' / '_gamefolders').iterdir())
        env_contents = tmp_path / 'env-snapshot-0'
        proc = dragonbackup_cli('--store', str(env_store), 'restore', '0', str(env_contents), '--confirm')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (env_contents / 'config' / 'marker_a.txt').exists()
        assert not (env_contents / 'survival').exists(), 'the world folder leaked into the game folder snapshot'

        # Change the game folder after the snapshot; the world keeps its block.
        (root / 'config' / 'marker_a.txt').write_text('v2\n')
        (root / 'config' / 'marker_b.txt').write_text('new after snapshot\n')
        (root / 'mods' / 'extra-notes.txt').unlink()

        server.command('dragonbackup restore gamefolder 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)  # the mod stops the server; a helper swaps afterwards
        wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
    finally:
        server.stop()

    state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'}, timeout=10)
    assert state['status'] == 'swapped', state
    assert f'mods/{built_fabric_mod_jar(mc_version).name}' in kept_by_restore(state), 'the mod was written again, not left as it was'
    assert (root / 'config' / 'marker_a.txt').read_text() == 'v1\n'
    assert not (root / 'config' / 'marker_b.txt').exists()
    assert (root / 'mods' / 'extra-notes.txt').read_text() == 'kept in snapshot 0\n'
    # The world and the backups are not part of the game folder and must survive.
    assert block_at(server.world, x, y, z) == 'minecraft:gold_block'
    assert any((root / 'dragon_backups').glob('*/store.db'))
    # Both stores survived the swap intact, including the pre-restore backups.
    world_store = root / 'dragon_backups' / 'survival'
    env_store = next((root / 'dragon_backups' / '_gamefolders').iterdir())
    for store in (world_store, env_store):
        proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
        assert proc.returncode == 0, (store, proc.stdout + proc.stderr)
    listing = dragonbackup_cli('--store', str(world_store), 'list').stdout
    assert 'Pre-restore' in listing, listing

    # The server starts again on the restored game folder.
    restarted = TestServer(root, mc_version, properties=dict(server.properties))
    restarted.loader = 'fabric'
    restarted.start()
    try:
        response = restarted.command('dragonbackup list gamefolder')
        assert 'nknown' not in response, response
        assert 'nknown' not in restarted.command('dbackup list'), 'the /dbackup alias is missing'
    finally:
        restarted.stop()


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_a_restore_swap_cut_short_is_undone_before_the_world_opens(tmp_path, mc_version):
    """The server (or the computer) stopped while a restore swapped folders: the state file
    still says "swapping". At the next start the mod moves the folders back before the world
    opens, and tells the operators to run the restore again."""
    import json
    server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config())
    with server:
        server.command('save-all flush')
    world = server.world
    session = tmp_path / 'session'
    restored, rollback = session / 'restored' / 'world', session / 'rollback' / 'world'
    shutil.copytree(world, restored)
    (restored / 'restored-marker.txt').write_text('restored\n')
    (world / 'backups').mkdir()
    (world / 'backups' / 'other-mod.zip').write_text('kept through restores\n')
    rollback.parent.mkdir(parents=True)
    os.rename(world, rollback)  # cut short after moving the live world away
    state_file = tmp_path / 'dragonbackup_restore_state_server.json'  # where versions before 2026-12-28 kept it
    state_file.write_text(json.dumps({
        'status': 'swapping', 'swap_of': 'prepared', 'swap_entry': 0, 'swap_step': 'move_restored',
        'swap_entries': [[str(world), str(restored), str(rollback)]],
        'live_world_path': str(world), 'restored_world_path': str(restored), 'rollback_world_path': str(rollback),
        'restore_session_root': str(session), 'snapshot_version': 0}))
    mark = server.line_count()
    with server:
        server.wait_for_log(r'undoing or finishing it before any world opens', timeout=1, start=mark)
        server.wait_for_log(r'cut short while it swapped folders and was undone', timeout=60, start=mark)
    assert not (world / 'restored-marker.txt').exists()
    assert (world / 'backups' / 'other-mod.zip').read_text() == 'kept through restores\n'
    assert not state_file.exists(), 'cleaned up once the world started'
    queue = next(server.root.glob('dragon_backups/**/orphaned-data.json'))
    queued = [Path(e['path']).resolve() for e in json.loads(queue.read_text())['entries']]
    assert session.resolve() in queued, 'the restored copy is queued for deletion, kept in case the undo went wrong'


@pytest.mark.skipif(os.name == 'nt' or (hasattr(os, 'geteuid') and os.geteuid() == 0), reason='a read-only folder stops a move only for a user')
@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_a_swap_that_cannot_be_settled_at_startup_stops_the_server(tmp_path, mc_version):
    """A swap cut short that the starting server cannot move back (on Windows: the game
    folder's files it has open; here: a folder that cannot be written) stops the server
    before any world opens, and leaves it to a helper run once it has exited; the next
    start settles it."""
    import json
    server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config())
    with server:
        server.command('save-all flush')
    world = server.world
    session = tmp_path / 'session'
    restored, rollback = session / 'restored' / 'world', session / 'rollback' / 'world'
    shutil.copytree(world, restored)
    rollback.parent.mkdir(parents=True)
    os.rename(world, rollback)
    state_file = restore_state_file(server.root)
    state_file.parent.mkdir()
    state_file.write_text(json.dumps({
        'status': 'swapping', 'swap_of': 'prepared', 'swap_entry': 0, 'swap_step': 'move_restored',
        'swap_entries': [[str(world), str(restored), str(rollback)]],
        'live_world_path': str(world), 'restored_world_path': str(restored), 'rollback_world_path': str(rollback),
        'restore_session_root': str(session), 'snapshot_version': 0}))
    os.chmod(rollback.parent, 0o500)  # the live world cannot be moved back out of it
    try:
        mark = server.line_count()
        with pytest.raises(RuntimeError, match='exited'):
            server.start()
        assert server.process.wait(timeout=60) == 1
        assert server.lines_since(mark, r'the game stops now'), 'no word of why the server stopped'
        assert not server.lines_since(mark, r'Preparing (level|spawn)'), 'a world opened half moved'
        assert (state_file.with_name(state_file.name + '.helper') / 'restore-helper.log').exists(), 'no helper was started'
    finally:
        os.chmod(rollback.parent, 0o700)
    mark = server.line_count()
    with server:
        server.wait_for_log(r'cut short while it swapped folders and was undone', timeout=60, start=mark)
    assert (world / 'level.dat').exists() and not state_file.exists()


@pytest.mark.skipif(os.name == 'nt' or (hasattr(os, 'geteuid') and os.geteuid() == 0), reason='a read-only folder stops only a user')
@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_a_server_that_can_write_only_in_its_own_folder_restores(tmp_path, mc_version):
    """Restores write only in the server folder, so they work where the folder holding it cannot
    be written to, as in a container or a launcher's sandbox, and clean up after themselves."""
    root = tmp_path / 'home' / 'server'
    server = TestServer(root, mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config())
    server.prepare()
    note, added = root / 'config' / 'note.txt', server.world / 'made-after-the-backup.txt'
    note.write_text('v1\n')
    sessions = root / '.dragonbackup-restore-sessions'
    state_file = restore_state_file(root)
    ended = {'swapped', 'swapped_preserve_failed', 'swap_failed'}
    os.chmod(root.parent, 0o500)
    try:
        with server:
            assert 'succeeded' in start_backup(server)
            mark = server.line_count()
            server.command('dragonbackup start gamefolder')
            assert 'fail' not in server.wait_for_log(r'Game folder backup #\d+ complete|failed', timeout=900, start=mark).lower()
            added.write_text('gone after the restore\n')
            server.command('dragonbackup restore 0')
            server.command('dragonbackup restore confirm')
            server.wait_for_exit(900)
        assert wait_for_restore_state(root, ended, timeout=10)['status'] == 'swapped'
        assert state_file.exists() and not added.exists()

        with server:
            wait_until_gone(state_file)
            wait_until_gone(sessions)  # empty: nothing is kept in it after a world restore
            note.write_text('v2\n')
            server.command('dragonbackup restore gamefolder 0')
            server.command('dragonbackup restore confirm')
            server.wait_for_exit(900)
            state = wait_for_restore_state(root, ended, timeout=5)  # the server's process stayed until the swap was done
        assert state['status'] == 'swapped', state
        assert note.read_text() == 'v1\n'
        assert (server.world / 'level.dat').exists() and (root / 'dragon_backups' / 'world' / 'store.db').exists()
        [replaced] = sessions.glob('server__dragonbackup_old_*')
        assert (replaced / 'config' / 'note.txt').read_text() == 'v2\n', 'what the restore replaced is not kept'
        with server:
            wait_until_gone(state_file)
    finally:
        os.chmod(root.parent, 0o700)
    assert sorted(p.name for p in root.parent.iterdir()) == ['server'], 'something was written beside the server folder'


@pytest.mark.skipif(os.name == 'nt', reason='the helper is paused with a signal')
@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_a_restore_helper_that_hangs_does_not_keep_the_server_from_starting(tmp_path, mc_version):
    """A helper that is still there but never notices that the game ended (as in a launcher's
    sandbox that keeps it from looking processes up) is given up on after a minute: the
    restore is cancelled, and the helper does nothing when it comes to later."""
    import signal
    root = tmp_path / 'server'
    server = TestServer(root, mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config())
    server.prepare()
    note, state_file = root / 'config' / 'note.txt', restore_state_file(root)
    note.write_text('v1\n')
    helper = None

    def helper_runs():
        return helper in subprocess.run(['pgrep', '-f', pattern], capture_output=True, text=True).stdout.split()

    try:
        with server:
            mark = server.line_count()
            server.command('dragonbackup start gamefolder')
            assert 'fail' not in server.wait_for_log(r'Game folder backup #\d+ complete|failed', timeout=900, start=mark).lower()
            note.write_text('v2\n')
            server.command('dragonbackup restore gamefolder 0')
            server.command('dragonbackup restore confirm')
            pattern = re.escape(state_file.name) + '.*--wait-pid ' + str(server.process.pid) + ' .*--wait-lock'
            deadline = time.monotonic() + 600
            while not helper:
                assert time.monotonic() < deadline, 'no restore helper was started'
                helper = next(iter(subprocess.run(['pgrep', '-f', pattern], capture_output=True, text=True).stdout.split()), None)
                time.sleep(0.02)
            server.process.send_signal(signal.SIGSTOP)  # before it tells the helper to swap
            time.sleep(3)  # the helper has its own lock by then, and waits for the server
            os.kill(int(helper), signal.SIGSTOP)
            server.process.kill()
            server.process.wait(timeout=60)
        assert note.read_text() == 'v2\n', 'swapped before the helper could be paused'
        mark = server.line_count()
        with server:
            assert server.lines_since(mark, r'did not notice that the last run of the game ended')
            assert server.lines_since(mark, r'it is cancelled, and nothing was changed')
            wait_until_gone(state_file)
            os.kill(int(helper), signal.SIGCONT)
            time.sleep(3)
            assert helper_runs() and note.read_text() == 'v2\n', 'the helper went on while the server ran'
        deadline = time.monotonic() + 60
        while helper_runs():
            assert time.monotonic() < deadline, 'the helper still waits after the server exited'
            time.sleep(0.2)
        assert note.read_text() == 'v2\n', 'the cancelled restore was put in place'
    finally:
        if helper and helper_runs():
            os.kill(int(helper), signal.SIGKILL)


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_a_restore_still_being_prepared_when_the_server_stops_is_cancelled(tmp_path, mc_version):
    """The server stopped while a restore was still being prepared (its pre-restore backup
    waiting for the store, held here by another program): the restore is cancelled, rather
    than prepared after the world closed and swapped in, unasked, when the server next stops.
    The operators are told at the next start."""
    mod = os.environ.get('DRAGONBACKUP_TEST_MOD_JAR') or built_fabric_mod_jar(mc_version)
    server = TestServer(tmp_path / 'server', mc_version, mods=[mod, fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config())
    with server:
        assert 'succeeded' in start_backup(server)
        (server.world / 'made-after-the-backup.txt').write_text('kept\n')
        store_lock = next(server.root.glob('dragon_backups/**/write.lock'))
        with held_lock(store_lock):
            mark = server.line_count()
            server.command('dragonbackup restore 0')
            server.command('dragonbackup restore confirm')
            server.wait_for_log(r'Spawning backup process', timeout=120, start=mark)
            # Many chunks to save, so that the cancelled restore ends before the worlds are closed
            # (with few, on a fast disk, it ends after): it is recorded either way.
            for x in range(0, 1024, 256):
                server.command(f'forceload add {x} 0 {x + 255} 255')
            time.sleep(2)
            try:
                server.command('stop')
            except (ConnectionError, OSError):
                pass
            server.wait_for_log(r'The world closed before the restore was ready: the restore is cancelled', timeout=60, start=mark)
            try:  # Minecraft saves the chunks first, which took over 4 minutes on a hard drive
                server.process.wait(timeout=900)
                stopped = True
            except subprocess.TimeoutExpired:
                stopped = False
        server.process.wait(timeout=300)
    state_file = restore_state_file(server.root)
    assert json.loads(state_file.read_text())['status'] == 'cancelled', 'prepared after the world closed'
    assert stopped, 'the server waited for the restore to be prepared before it stopped'
    mark = server.line_count()
    with server:
        server.wait_for_log(r'The restore of world was cancelled: the server stopped before it was ready', timeout=60, start=mark)
    assert not state_file.exists()
    assert (server.world / 'made-after-the-backup.txt').read_text() == 'kept\n', 'swapped in when the server next stopped'
    sessions = server.root / 'dragon_backups' / '.temp-copies' / 'restore-sessions'
    assert not sessions.exists() or not any(sessions.iterdir()), 'the cancelled restore left its files'


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_a_link_is_restored_through_with_restore_through_links(tmp_path, mc_version):
    """restoreThroughLinks and a ">" rule in the shared rule file: the restore restores what the
    link leads to, the link stays, and what it held before is kept beside it, queued for
    deletion like the rest of what the restore replaced."""
    server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config(restoreThroughLinks=True))
    shared = tmp_path / 'shared-data'
    with server:
        server.command('forceload add 0 0')
        shared.mkdir()
        (shared / 'notes.txt').write_text('as backed up\n')
        link_folder(server.world / 'linked', shared)
        rules = server.root / 'config' / 'dragonbackup' / 'rules' / 'world-backup.txt'
        rules.write_text(rules.read_text() + '\n>linked\n')
        assert 'succeeded' in start_backup(server)
        (shared / 'notes.txt').write_text('changed since\n')
        (shared / 'added.txt').write_text('added since\n')
        server.command('dragonbackup restore 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
    state = wait_for_restore_state(server.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'}, timeout=60)
    assert state['status'] == 'swapped', state
    linked = server.world / 'linked'
    assert linked.is_symlink() or getattr(os.path, 'isjunction', lambda p: False)(linked), 'the link stays'
    assert os.path.samefile(linked, shared)
    assert (shared / 'notes.txt').read_text() == 'as backed up\n' and not (shared / 'added.txt').exists()
    [(_, _, _, replaced, session)] = state['through_links']
    assert (Path(replaced) / 'added.txt').read_text() == 'added since\n'
    # Minecraft 1.20+ opens a world with a link in it only to where allowed_symlinks.txt allows.
    (server.root / 'allowed_symlinks.txt').write_text(f'[prefix]{shared.resolve()}\n')
    with server:
        pass  # the cleanup after a restore runs at startup
    queued = [Path(e['path']).resolve() for e in json.loads((server.root / 'dragon_backups' / 'orphaned-data.json').read_text())['entries']]
    assert Path(session).resolve() in queued


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_a_linked_world_is_backed_up_and_restored_only_when_allowed(tmp_path, mc_version):
    """The world folder is a link (on Windows a junction) to a folder elsewhere, which a
    link that came with a world or pack from someone else could choose. linkedWorlds "off": backups are
    refused, naming the link; "backup": backed up through it, restores refused; "on": the
    folder the link leads to is restored, and the link stays."""
    server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                        dragonbackup_config=TestServer.engine_config())
    with server:
        server.command('save-all flush')
    elsewhere = tmp_path / 'other-drive' / 'world'
    elsewhere.parent.mkdir()
    shutil.move(str(server.world), str(elsewhere))
    link_folder(server.world, elsewhere)
    config_file = server.root / 'config' / 'dragonbackup' / 'dragonbackup.json'

    def configure(**settings):
        config = json.loads(config_file.read_text())
        config.update(settings)
        config_file.write_text(json.dumps(config, indent=2))

    server.start()
    try:
        mark = server.line_count()
        assert 'failed' in start_backup(server)
        assert server.lines_since(mark, r'is a link to .*linkedWorlds'), 'the refusal does not name the link and the setting'
        assert not list(server.root.glob('dragon_backups/*/snapshots/*.json')), 'backed up although refused'
    finally:
        server.stop()

    configure(linkedWorlds='backup')
    server.start()
    try:
        assert 'succeeded' in start_backup(server)
        (elsewhere / 'made-after-the-backup.txt').write_text('gone after the restore\n')
        response = server.command('dragonbackup restore 0')
        assert 'is a link to' in response and 'linkedWorlds' in response and '"on"' in response, response
        assert 'ncorrect' not in server.command('dragonbackup restore confirm')
        time.sleep(5)
        assert (elsewhere / 'made-after-the-backup.txt').exists(), 'restored although refused'
    finally:
        server.stop()

    configure(linkedWorlds='on')
    server.start()
    try:
        server.command('dragonbackup restore 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
    finally:
        server.stop()
    state = wait_for_restore_state(server.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'}, timeout=10)
    assert state['status'] == 'swapped', state
    assert os.path.samefile(server.world, elsewhere), 'the link still leads to the restored world'
    assert server.world.is_symlink() or getattr(os.path, 'isjunction', lambda p: False)(server.world)
    assert (elsewhere / 'level.dat').is_file()
    assert not (elsewhere / 'made-after-the-backup.txt').exists()


@pytest.mark.skipif(sys.platform != 'darwin', reason='makes a second disk with hdiutil (macOS)')
@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_a_restore_with_the_backups_on_another_drive_is_prepared_beside_the_world(tmp_path, mc_version):
    """With the store and temp copies on another drive, a world restore is prepared on the
    world's drive (.dragonbackup-restore-sessions beside it), so the swap renames: what it
    replaced is kept there, and the world is restored."""
    image, volume = tmp_path / 'disk.sparseimage', tmp_path / 'volume'
    subprocess.run(['hdiutil', 'create', '-size', '3g', '-fs', 'APFS', '-volname', 'DBOTHER', '-type', 'SPARSE', str(image)],
                   check=True, capture_output=True)
    volume.mkdir()
    subprocess.run(['hdiutil', 'attach', '-nobrowse', '-mountpoint', str(volume), str(image)], check=True, capture_output=True)
    try:
        store = volume / 'store'
        store.mkdir()  # backupStore outside the game folder must exist
        server = TestServer(tmp_path / 'server', mc_version, mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                            dragonbackup_config=TestServer.engine_config(backupStore=str(store), tempCopyBase=str(volume / 'temp')))
        with server:
            assert 'succeeded' in start_backup(server)
            (server.world / 'made-after-the-backup.txt').write_text('gone after the restore\n')
            server.command('dragonbackup restore 0')
            server.command('dragonbackup restore confirm')
            server.wait_for_exit(900)
        state = wait_for_restore_state(server.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'}, timeout=10)
        assert state['status'] == 'swapped', state
        sessions = server.world.parent / '.dragonbackup-restore-sessions'
        assert Path(state['restore_session_root']).parent == sessions, state['restore_session_root']
        kept = list(sessions.glob('dragonbackup_restore_*/rollback/*/made-after-the-backup.txt'))
        assert kept, 'what the restore replaced is not kept beside the world'
        assert not (server.world / 'made-after-the-backup.txt').exists()
        assert (server.world / 'level.dat').is_file()
        assert not list((volume / 'temp').glob('restore-sessions/dragonbackup_restore_*')), 'prepared on the other drive'
    finally:
        subprocess.run(['hdiutil', 'detach', '-force', str(volume)], capture_output=True)
