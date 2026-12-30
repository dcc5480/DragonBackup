"""Commands the mods run besides backups: restore-files, the world swap after a restore
(complete-restore-swap), and the temporary copies interrupted backups leave behind
(advance-tempcopy-queue, prune orphaned)."""
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

import pytest
from conftest import cli
from java_cli import java_command, java_env


def write(root, files):
    for name, data in files.items():
        (root / name).parent.mkdir(parents=True, exist_ok=True)
        (root / name).write_bytes(data if isinstance(data, bytes) else data.encode())


def backup(store, root):
    proc = cli('--store', str(store), 'backup', str(root), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr


def test_restore_files_takes_exact_names_and_patterns(tmp_path):
    source, store, out = tmp_path / 'source', tmp_path / 'store', tmp_path / 'out'
    write(source, {'level.dat': 'level', 'config/settings.txt': 'settings', 'config/other.json': '{}', 'notes/todo.txt': 'todo'})
    backup(store, source)
    proc = cli('--store', str(store), 'restore-files', '0', str(out), '--path', 'config/*.txt', '--path', 'level.dat')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (out / 'level.dat').read_text() == 'level'
    assert (out / 'config' / 'settings.txt').read_text() == 'settings'
    assert not (out / 'config' / 'other.json').exists() and not (out / 'notes').exists()


@pytest.mark.skipif(os.name == 'nt', reason='Windows has no POSIX permission bits')
def test_restores_keep_file_permissions(tmp_path):
    source, store = tmp_path / 'source', tmp_path / 'store'
    write(source, {'bin/start.sh': '#!/bin/sh\nexit 0\n', 'level.dat': 'level'})
    os.chmod(source / 'bin' / 'start.sh', 0o755)
    backup(store, source)
    for command in ('restore', 'restore-files'):
        out = tmp_path / command
        extra = ['--path', 'bin/start.sh'] if command == 'restore-files' else []
        proc = cli('--store', str(store), command, '0', str(out), *extra)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (out / 'bin' / 'start.sh').stat().st_mode & 0o777 == 0o755, command


def test_restores_keep_space_free(tmp_path):
    source, store = tmp_path / 'source', tmp_path / 'store'
    write(source, {'level.dat': 'level', 'config/settings.txt': 'settings'})
    backup(store, source)
    for command in ('restore', 'restore-files'):
        out = tmp_path / command
        extra = ['--path', 'config/'] if command == 'restore-files' else []
        proc = cli('--store', str(store), command, '0', str(out), *extra, '--keep-free', '1000000TB')
        assert proc.returncode == 1 and 'restores keep at least' in proc.stderr and '--keep-free 0 restores anyway' in proc.stderr, command
        assert not out.exists() or not any(p.is_file() for p in out.rglob('*')), command  # nothing was written
        proc = cli('--store', str(store), command, '0', str(out), *extra, '--keep-free', '0')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (out / 'config' / 'settings.txt').read_text() == 'settings'


def swap(tmp_path, state):
    path = tmp_path / 'restore-state.json'
    path.write_text(json.dumps(dict(state, status='prepared')))
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert json.loads(path.read_text())['status'] == 'swapped'


def test_world_swap_puts_the_restored_world_in_place_and_keeps_what_backups_leave_out(tmp_path):
    live, restored = tmp_path / 'saves' / 'World1', tmp_path / 'session' / 'World1'
    rollback = tmp_path / 'session' / 'rollback' / 'World1__old'
    write(live, {'level.dat': 'old', 'backups/world-backup.zip': 'current', 'region/r.9.9.mca': 'explored since'})
    write(restored, {'level.dat': 'new', 'region/r.0.0.mca': 'restored'})
    swap(tmp_path, {'live_world_path': str(live), 'restored_world_path': str(restored), 'rollback_world_path': str(rollback)})
    assert (live / 'level.dat').read_text() == 'new'
    assert (live / 'backups' / 'world-backup.zip').read_text() == 'current'
    assert not (live / 'region' / 'r.9.9.mca').exists()
    assert (rollback / 'level.dat').read_text() == 'old'


def test_world_swap_of_several_folders(tmp_path):
    """A Bukkit world restored with its _nether folder (a snapshot of several folders)."""
    saves = tmp_path / 'server'
    live, nether = saves / 'World1', saves / 'World1_nether'
    bundle = tmp_path / 'session' / 'bundle'
    rollback = tmp_path / 'session' / 'rollback' / 'World1__old'
    write(live, {'level.dat': 'old', 'backups/world-backup.zip': 'world current'})
    write(nether, {'level.dat': 'old nether', 'backups/nether-backup.zip': 'nether current'})
    write(bundle, {'World1/level.dat': 'new', 'World1_nether/level.dat': 'new nether'})
    swap(tmp_path, {'live_world_path': str(live), 'restored_world_path': str(bundle), 'rollback_world_path': str(rollback)})
    assert (live / 'level.dat').read_text() == 'new'
    assert (nether / 'level.dat').read_text() == 'new nether'
    assert (live / 'backups' / 'world-backup.zip').read_text() == 'world current'
    assert (nether / 'backups' / 'nether-backup.zip').read_text() == 'nether current'
    assert rollback.exists() and (rollback.parent / 'World1_nether').exists()


def orphan_manifest(path, entries):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({'version': 1, 'entries': entries}))


def test_temporary_copies_are_queued_then_deleted(tmp_path):
    """advance-tempcopy-queue (before each backup) deletes the copies queued the time before,
    with their environment copies, and queues the other leftovers for the next time."""
    temp_base, store = tmp_path / '.temp-copies', tmp_path / 'dragon_backups' / 'World1'
    queued, fresh = temp_base / 'dragonbackup_old', temp_base / 'dragonbackup_new'
    write(queued, {'world/level.dat': 'old', '__environment__/env/mods.txt': 'env'})
    write(fresh, {'world/level.dat': 'new'})
    orphan_manifest(tmp_path / 'dragon_backups' / 'orphaned-data.json', [
        {'category': 'tempcopy', 'path': str(queued), 'status': 'queued', 'world_name': 'Queued',
         'temp_environment_copy_path': str(queued / '__environment__')},
        {'category': 'tempcopy', 'path': str(fresh), 'status': 'orphaned', 'world_name': 'Fresh'},
    ])
    proc = cli('--store', str(store), 'advance-tempcopy-queue', '--temp-base', str(temp_base), '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    summary = json.loads(proc.stdout)
    assert (summary['deleted_world'], summary['deleted_environment'], summary['queued_world'], summary['queued_environment']) \
        == (1, 1, 1, 0), summary
    assert not queued.exists() and fresh.exists()


def test_what_a_restore_replaced_is_kept_until_the_second_backup(tmp_path):
    """The mods queue the world (or game folder) a restore replaced as pre-restore: the next
    backup start queues it, naming it, and the one after deletes it; prune orphaned all
    (not tempcopies) deletes it at once."""
    temp_base, store = tmp_path / 'dragon_backups' / '.temp-copies', tmp_path / 'dragon_backups' / 'World1'
    old = tmp_path / 'dragon_backups' / '.temp-copies' / 'restore-sessions' / 'dragonbackup_restore_1'
    write(old, {'rollback/World1__dragonbackup_old_1/level.dat': 'old'})
    manifest = tmp_path / 'dragon_backups' / 'orphaned-data.json'
    orphan_manifest(manifest, [{'category': 'pre-restore', 'path': str(old), 'status': 'orphaned', 'world_name': 'World1'}])

    def advance():
        proc = cli('--store', str(store), 'advance-tempcopy-queue', '--temp-base', str(temp_base), '--json')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return json.loads(proc.stdout)

    summary = advance()
    assert (summary['queued_pre_restore'], summary['deleted_pre_restore'], summary['queued_world']) == (1, 0, 0), summary
    assert summary['queued_pre_restore_paths'] == [str(old)]
    assert old.exists()
    proc = cli('--store', str(store), 'prune', 'orphaned', 'tempcopies', '--temp-base', str(temp_base))
    assert proc.returncode == 0 and old.exists(), proc.stdout + proc.stderr
    summary = advance()
    assert (summary['queued_pre_restore'], summary['deleted_pre_restore']) == (0, 1), summary
    assert not old.exists()

    write(old, {'level.dat': 'old'})
    orphan_manifest(manifest, [{'category': 'pre-restore', 'path': str(old), 'status': 'orphaned'}])
    proc = cli('--store', str(store), 'prune', 'orphaned', 'all', '--temp-base', str(temp_base))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not old.exists()


def test_prune_deletes_leftover_temporary_copies(tmp_path):
    temp_base, store = tmp_path / '.temp-copies', tmp_path / 'dragon_backups' / 'World1'
    leftover = temp_base / 'dragonbackup_1234'
    write(leftover, {'world/level.dat': 'level-data'})
    proc = cli('--store', str(store), 'prune', 'orphaned', 'tempcopies', '--temp-base', str(temp_base))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not leftover.exists()
    manifest = json.loads((tmp_path / 'dragon_backups' / 'orphaned-data.json').read_text())
    assert manifest['entries'] == []


@pytest.mark.skipif(os.name == 'nt', reason='on Windows the helper always waits for the server to exit')
@pytest.mark.parametrize('kind', ['prepared', 'prepared_external_swap'])
def test_a_server_that_stays_for_its_swap_tells_the_helper_when(tmp_path, kind):
    """A server that stays until its restore is swapped in (a container stops the helper with
    it) says when it is done with its files: with --or-when-told the helper moves nothing while
    the server runs and has said nothing, nor while the world is still locked, then swaps
    without waiting for the server to exit."""
    import fcntl
    game, session = tmp_path / 'server', tmp_path / 'session'
    live = game / 'World1'
    write(game, {'World1/level.dat': 'old', 'World1/session.lock': 'x', 'config/note.txt': 'old'})
    state = {'status': kind, 'live_world_path': str(live)}
    if kind == 'prepared':
        write(session / 'World1', {'level.dat': 'new'})
        state.update(restored_world_path=str(session / 'World1'), rollback_world_path=str(session / 'rollback' / 'World1'))
        swapped = live / 'level.dat'
    else:
        write(session / 'server', {'config/note.txt': 'new'})
        state.update(restored_world_path=str(session / 'server' / 'World1'), rollback_world_path=str(tmp_path / 'old' / 'World1'),
                     live_environment_path=str(game), restored_environment_path=str(session / 'server'),
                     rollback_environment_path=str(tmp_path / 'old'), environment_preserve_exclude_relpaths=['World1'])
        swapped = game / 'config' / 'note.txt'
    path = tmp_path / 'state.json'
    path.write_text(json.dumps(state))
    with (live / 'session.lock').open('a+b') as lock:
        fcntl.lockf(lock, fcntl.LOCK_EX)
        helper = subprocess.Popen([*java_command(), 'complete-restore-swap', '--state-file', str(path), '--wait-pid', str(os.getpid()),
                                   '--or-when-told'], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        try:
            time.sleep(3)
            assert helper.poll() is None and swapped.read_text() == 'old', 'swapped before the server said it was done'
            helper.stdin.write(b'\n')
            helper.stdin.flush()
            time.sleep(2)
            assert helper.poll() is None and swapped.read_text() == 'old', 'swapped while the world was locked'
            fcntl.lockf(lock, fcntl.LOCK_UN)
            out = helper.communicate(timeout=60)[0]
        finally:
            helper.kill()
    assert helper.returncode == 0, out
    assert json.loads(path.read_text())['status'] == 'swapped'
    assert swapped.read_text() == 'new'


# Holds a file locked as a game does until its process ends, then ends without unlocking it.
HOLD_LOCK = '''
import os, sys
with open(sys.argv[1], 'a+b') as f:
    if os.name == 'nt':
        import msvcrt
        msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
    else:
        import fcntl
        fcntl.lockf(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
    print('held', flush=True)
    sys.stdin.readline()
    os._exit(1)
'''


@pytest.mark.parametrize('case', ['exits', 'looking it up hangs', 'cancelled'])
def test_a_helper_goes_by_the_lock_its_game_holds(tmp_path, case):
    """The helper of a game folder restore waits until the game's process lets go of its lock
    (--wait-lock), whatever looking the process up says: a launcher's sandbox may keep it from
    seeing processes, or from getting an answer. A restore cancelled meanwhile (by a game
    started since) is left alone."""
    if case == 'looking it up hangs' and (os.name == 'nt' or sys.platform.startswith('linux')):
        pytest.skip('a stand-in for ps is used on macOS only')
    game, session = tmp_path / 'game', tmp_path / 'session'
    write(game, {'saves/World1/level.dat': 'old', 'config/note.txt': 'old'})
    write(session / 'game', {'saves/World1/level.dat': 'new', 'config/note.txt': 'new'})
    state = {'status': 'prepared_external_swap', 'live_world_path': str(game / 'saves' / 'World1'),
             'restored_world_path': str(session / 'game' / 'saves' / 'World1'), 'rollback_world_path': str(tmp_path / 'old' / 'saves' / 'World1'),
             'live_environment_path': str(game), 'restored_environment_path': str(session / 'game'),
             'rollback_environment_path': str(tmp_path / 'old'), 'environment_preserve_exclude_relpaths': ['saves']}
    path, lock = tmp_path / 'state.json', tmp_path / 'state.json.game'
    path.write_text(json.dumps(state))
    env = java_env()
    if case == 'looking it up hangs':
        write(tmp_path / 'bin', {'ps': '#!/bin/sh\nexec sleep 600\n'})
        (tmp_path / 'bin' / 'ps').chmod(0o755)
        env = dict(env, PATH=f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}")
    running = subprocess.Popen([sys.executable, '-c', HOLD_LOCK, str(lock)], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    helper = None
    try:
        assert running.stdout.readline().strip() == b'held'
        gone = subprocess.Popen([sys.executable, '-c', ''])  # a process no lookup finds any more
        gone.wait()
        helper = subprocess.Popen([*java_command(), 'complete-restore-swap', '--state-file', str(path), '--wait-pid', str(gone.pid),
                                   '--wait-lock', str(lock)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=env)
        time.sleep(3)
        assert helper.poll() is None and (game / 'config' / 'note.txt').read_text() == 'old', 'swapped while the game ran'
        if case == 'cancelled':
            path.write_text(json.dumps(dict(state, status='swap_failed', swap_not_begun=True)))
        running.stdin.write(b'\n')
        running.stdin.flush()
        out = helper.communicate(timeout=60)[0]
    finally:
        running.kill()
        if helper:
            helper.kill()
    assert helper.returncode == 0, out
    cancelled = case == 'cancelled'
    assert json.loads(path.read_text())['status'] == ('swap_failed' if cancelled else 'swapped')
    assert (game / 'config' / 'note.txt').read_text() == ('old' if cancelled else 'new')


@pytest.mark.parametrize('case', ['helper', 'next start'])
def test_what_a_launcher_removes_as_the_game_closes_is_not_put_back(tmp_path, case):
    """A launcher may set files up in the game folder for each start and remove them after it
    (Dawn's Auto Sync: mods/, options.txt and others, and it starts no game while they are
    there). A backup made in the game holds them; a game folder restore does not put them
    back once they went as the game closed, and says so in the helper's log. A swap done at
    the next start instead leaves the ones set up for that start alone."""
    game, session, old = tmp_path / 'game', tmp_path / 'session', tmp_path / 'old'
    write(game, {'saves/World1/level.dat': 'old', 'config/note.txt': 'old', 'options.txt': 'live', 'mods/a.jar': 'live',
                 'removed-since.txt': 'live'})
    write(session / 'game', {'saves/World1/level.dat': 'new', 'config/note.txt': 'new', 'options.txt': 'backup', 'mods/a.jar': 'backup',
                             'gone-before.txt': 'backup'})
    state = {'status': 'prepared_external_swap', 'live_world_path': str(game / 'saves' / 'World1'),
             'restored_world_path': str(session / 'game' / 'saves' / 'World1'), 'rollback_world_path': str(old / 'saves' / 'World1'),
             'live_environment_path': str(game), 'restored_environment_path': str(session / 'game'),
             'rollback_environment_path': str(old), 'environment_preserve_exclude_relpaths': ['saves']}
    path, lock = tmp_path / 'state.json', tmp_path / 'state.json.game'
    if case == 'next start':
        path.write_text(json.dumps(dict(state, removed_on_close=['mods', 'options.txt'])))
        proc = cli('complete-restore-swap', '--state-file', str(path))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (game / 'mods' / 'a.jar').read_text() == 'live' and (game / 'options.txt').read_text() == 'live'
        assert not (old / 'mods').exists() and not (old / 'options.txt').exists()
    else:
        path.write_text(json.dumps(state))
        running = subprocess.Popen([sys.executable, '-c', HOLD_LOCK, str(lock)], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        helper = None
        try:
            assert running.stdout.readline().strip() == b'held'
            helper = subprocess.Popen([*java_command(), 'complete-restore-swap', '--state-file', str(path), '--wait-pid', str(running.pid),
                                       '--wait-lock', str(lock)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            time.sleep(3)
            running.stdin.write(b'\n')
            running.stdin.flush()
            running.wait()
            shutil.rmtree(game / 'mods')  # the launcher, once it sees the process gone, one thing after the other
            time.sleep(1.2)
            (game / 'options.txt').unlink()
            out = helper.communicate(timeout=60)[0].decode()
        finally:
            running.kill()
            if helper:
                helper.kill()
        assert helper.returncode == 0, out
        assert 'not put back by the restore: mods, options.txt' in out
        assert not (game / 'mods').exists() and not (game / 'options.txt').exists()
        assert json.loads(path.read_text())['removed_on_close'] == ['mods', 'options.txt']
        assert (session / 'game' / 'mods' / 'a.jar').read_text() == 'backup'  # kept with the restore's files, for a while
    assert json.loads(path.read_text())['status'] == 'swapped'
    assert (game / 'config' / 'note.txt').read_text() == 'new' and (old / 'config' / 'note.txt').read_text() == 'old'
    assert (game / 'gone-before.txt').read_text() == 'backup'  # gone before the restore, not as the game closed: put back
    assert not (game / 'removed-since.txt').exists() and (old / 'removed-since.txt').exists()


def _two_folder_restore(tmp_path):
    """The layout of test_world_swap_of_several_folders, as entries the engine records."""
    saves, session = tmp_path / 'server', tmp_path / 'session'
    live, nether = saves / 'World1', saves / 'World1_nether'
    bundle, rollback = session / 'bundle', session / 'rollback' / 'World1__old'
    write(live, {'level.dat': 'old', 'backups/world-backup.zip': 'world current'})
    write(nether, {'level.dat': 'old nether', 'backups/nether-backup.zip': 'nether current'})
    write(bundle, {'World1/level.dat': 'new', 'World1_nether/level.dat': 'new nether'})
    entries = [[str(live), str(bundle / 'World1'), str(rollback)],
               [str(nether), str(bundle / 'World1_nether'), str(rollback.parent / 'World1_nether')]]
    state = {'live_world_path': str(live), 'restored_world_path': str(bundle), 'rollback_world_path': str(rollback)}
    return state, [[Path(p) for p in e] for e in entries], entries


def _cut_short(tmp_path, state, entries, entry, step, kind='prepared', order='moves_first'):
    path = tmp_path / 'restore-state.json'
    path.write_text(json.dumps(dict(state, status='swapping', swap_of=kind, swap_entries=entries, swap_entry=entry,
                                    swap_step=step, **({'swap_order': order} if order else {}))))
    return path, cli('complete-restore-swap', '--state-file', str(path))


def _mv(a, b):
    b.parent.mkdir(parents=True, exist_ok=True)
    os.rename(a, b)


def _copy(a, b):
    import shutil
    shutil.copytree(a, b)


def _moved(folder):
    """One folder of a swap moved into place: live to the rollback place, restored into live."""
    live, restored, rollback = folder
    _mv(live, rollback)
    _mv(restored, live)


def _assert_finished(path, paths):
    after = json.loads(path.read_text())
    assert after['status'] == 'swapped' and 'swap_resumed_at' in after, after
    live, nether = paths[0][0], paths[1][0]
    assert (live / 'level.dat').read_text() == 'new'
    assert (nether / 'level.dat').read_text() == 'new nether'
    assert (live / 'backups' / 'world-backup.zip').read_text() == 'world current'
    assert (nether / 'backups' / 'nether-backup.zip').read_text() == 'nether current'
    assert (paths[0][2] / 'level.dat').read_text() == 'old' and (paths[1][2] / 'level.dat').read_text() == 'old nether'


# Where a swap of two folders (w, n: live, restored, rollback) can be cut short while it moves
# them, every folder being moved before anything is carried over, and what is on disk then.
@pytest.mark.parametrize('entry, step, done', [
    (0, 'clear_rollback', lambda w, n: (w[2].mkdir(parents=True), (w[2] / 'stale.dat').write_text('from before'))),
    (0, 'move_live', lambda w, n: None),
    (0, 'move_live', lambda w, n: _mv(w[0], w[2])),
    (0, 'move_live', lambda w, n: (_copy(w[0], w[2]), (w[0] / 'level.dat').unlink())),  # across drives, deleting the source
    (0, 'move_restored', lambda w, n: _mv(w[0], w[2])),
    (0, 'move_restored', lambda w, n: (_mv(w[0], w[2]), _copy(w[1], w[0].with_name(w[0].name + '.dragonbackup-moving')))),
    (0, 'move_restored', lambda w, n: (_mv(w[0], w[2]), _copy(w[1], w[0]), (w[1] / 'level.dat').unlink())),
    (0, 'move_restored', lambda w, n: _moved(w)),
    (1, 'move_live', lambda w, n: (_moved(w), _mv(n[0], n[2]))),
    (1, 'move_restored', lambda w, n: (_moved(w), _moved(n))),
])
def test_a_swap_cut_short_while_moving_folders_is_undone(tmp_path, entry, step, done):
    """The engine records each step before taking it; the mods run complete-restore-swap at
    startup on a state still "swapping". Cut short while moving folders, nothing was carried
    over yet: the folders go back, and the mods ask for the restore to be run again."""
    state, paths, entries = _two_folder_restore(tmp_path)
    done(*paths)
    path, proc = _cut_short(tmp_path, state, entries, entry, step)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'swap_failed' and after['swap_interrupted'], after
    assert after['swap_failure_reason'].endswith('put back as it was before the restore'), after
    (live, restored, rollback), (nether, restored_nether, rollback_nether) = paths
    assert (live / 'level.dat').read_text() == 'old' and (nether / 'level.dat').read_text() == 'old nether'
    assert (live / 'backups' / 'world-backup.zip').read_text() == 'world current'
    assert (nether / 'backups' / 'nether-backup.zip').read_text() == 'nether current'
    assert (restored / 'level.dat').read_text() == 'new', 'the restored copy, back where it was prepared'
    assert (restored_nether / 'level.dat').read_text() == 'new nether'
    assert not rollback.exists() and not rollback_nether.exists()
    assert not list(tmp_path.rglob('*.dragonbackup-moving'))


@pytest.mark.skipif(os.name == 'nt' or (hasattr(os, 'geteuid') and os.geteuid() == 0), reason='a read-only folder stops a move only for a user')
def test_a_swap_cut_short_that_cannot_be_put_back_yet_is_tried_again(tmp_path):
    """Undoing a swap cut short can itself fail (on Windows the game's own files cannot be
    moved while it runs; here, a folder that cannot be written): the state stays "swapping",
    journal and all, and the next run puts everything back."""
    state, paths, entries = _two_folder_restore(tmp_path)
    (live, restored, rollback), _ = paths
    _mv(live, rollback)  # cut short after moving the live world away
    os.chmod(rollback.parent, 0o500)
    try:
        path, proc = _cut_short(tmp_path, state, entries, 0, 'move_restored')
    finally:
        os.chmod(rollback.parent, 0o700)
    assert proc.returncode == 1, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'swapping' and after['swap_undo_failure'], after
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'swap_failed' and after['swap_interrupted'] and 'swap_undo_failure' not in after, after
    assert (live / 'level.dat').read_text() == 'old'



# Cut short while carrying over what persists (entries 2 and 3: the two folders' carry-overs, after both moved).
@pytest.mark.parametrize('entry, step, done', [
    (2, 'preserve', lambda w, n: (_moved(w), _moved(n))),
    (2, 'preserve_moves', lambda w, n: (_moved(w), _moved(n), _mv(w[2] / 'backups', w[0] / 'backups'))),
    (3, 'preserve', lambda w, n: (_moved(w), _moved(n), _mv(w[2] / 'backups', w[0] / 'backups'))),
])
def test_a_swap_cut_short_while_carrying_over_is_finished(tmp_path, entry, step, done):
    """Every folder is in place by then, and the restored copy was forced to disk before the swap."""
    state, paths, entries = _two_folder_restore(tmp_path)
    done(*paths)
    path, proc = _cut_short(tmp_path, state, entries, entry, step)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    _assert_finished(path, paths)


@pytest.mark.parametrize('entry, step, done', [
    (0, 'preserve', lambda w, n: _moved(w)),
    # What was carried over already must not be taken for a restored copy and removed.
    (0, 'preserve_moves', lambda w, n: (_moved(w), _mv(w[2] / 'backups', w[0] / 'backups'))),
    (1, 'move_live', lambda w, n: (_moved(w), _mv(w[2] / 'backups', w[0] / 'backups'))),
])
def test_a_swap_journaled_folder_by_folder_is_finished(tmp_path, entry, step, done):
    """Swaps journaled before 2026-11 carried each folder over right after moving it: once the
    first folder was carried over, moving folders back would leave that behind."""
    state, paths, entries = _two_folder_restore(tmp_path)
    done(*paths)
    path, proc = _cut_short(tmp_path, state, entries, entry, step, order=None)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    _assert_finished(path, paths)
    assert not list(tmp_path.rglob('*.dragonbackup-moving'))


def test_a_swap_whose_restored_copy_is_gone_puts_everything_back(tmp_path):
    """The nether's restored copy is gone (deleted by hand, say) after the world was swapped:
    the world goes back too, so no folder is left half restored."""
    import shutil
    state, paths, entries = _two_folder_restore(tmp_path)
    (live, restored, rollback), (nether, restored_nether, rollback_nether) = paths
    _mv(live, rollback)
    _mv(restored, live)
    _mv(nether, rollback_nether)
    shutil.rmtree(restored_nether)
    path, proc = _cut_short(tmp_path, state, entries, 1, 'move_restored')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'swap_failed' and 'put back as it was' in after['swap_failure_reason'], after
    assert (live / 'level.dat').read_text() == 'old' and (nether / 'level.dat').read_text() == 'old nether'
    assert (restored / 'level.dat').read_text() == 'new', 'the restored copy, back where it was prepared'
    assert not rollback.exists() and not rollback_nether.exists()


def test_a_game_folder_swap_cut_short_is_undone(tmp_path):
    live, restored = tmp_path / 'server', tmp_path / 'session' / 'server'
    rollback = tmp_path / 'server__old'
    write(live, {'world/level.dat': 'current world', 'config/mod.cfg': 'current config'})
    write(restored, {'config/mod.cfg': 'old config'})
    state = {'live_environment_path': str(live), 'restored_environment_path': str(restored),
             'rollback_environment_path': str(rollback), 'live_world_path': str(live / 'world'),
             'rollback_world_path': str(rollback / 'world'), 'environment_only_restore': True,
             'environment_preserve_exclude_relpaths': ['world']}
    _mv(live, rollback)  # cut short after moving the current game folder away
    path, proc = _cut_short(tmp_path, state, [[str(live), str(restored), str(rollback)]], 0, 'move_restored',
                            kind='prepared_external_swap')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'swap_failed' and after['swap_interrupted'], after
    assert (live / 'config' / 'mod.cfg').read_text() == 'current config'
    assert (live / 'world' / 'level.dat').read_text() == 'current world', 'the world kept whole'
    assert (restored / 'config' / 'mod.cfg').read_text() == 'old config'


def test_a_game_folder_swap_cut_short_while_carrying_over_keeps_what_it_moved(tmp_path):
    live, restored = tmp_path / 'server', tmp_path / 'session' / 'server'
    rollback = tmp_path / 'server__old'
    write(live, {'world/level.dat': 'current world', 'world2/level.dat': 'current world2', 'config/mod.cfg': 'current'})
    write(restored, {'config/mod.cfg': 'old config'})
    state = {'live_environment_path': str(live), 'restored_environment_path': str(restored),
             'rollback_environment_path': str(rollback), 'live_world_path': str(live / 'world'),
             'rollback_world_path': str(rollback / 'world'), 'environment_only_restore': True,
             'environment_preserve_exclude_relpaths': ['world', 'world2']}
    _mv(live, rollback)
    _mv(restored, live)
    _mv(rollback / 'world', live / 'world')  # carried over before the cut
    path, proc = _cut_short(tmp_path, state, [[str(live), str(restored), str(rollback)]], 0, 'preserve_env_moves',
                            kind='prepared_external_swap')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (live / 'world' / 'level.dat').read_text() == 'current world'
    assert (live / 'world2' / 'level.dat').read_text() == 'current world2'
    assert (live / 'config' / 'mod.cfg').read_text() == 'old config'


def _game_folder_restore(tmp_path):
    """A game folder restore: config/ in both, mods/new.jar only in the current folder, options.txt
    only in the snapshot; the world and the store are kept as they are."""
    live, restored = tmp_path / 'server', tmp_path / 'session' / 'server'
    rollback = tmp_path / 'server__old'
    write(live, {'config/mod.cfg': 'current config', 'mods/new.jar': 'added since', 'world/level.dat': 'current world',
                 'dragon_backups/world/store.db': 'the store'})
    write(restored, {'config/mod.cfg': 'old config', 'options.txt': 'old options'})
    state = {'live_environment_path': str(live), 'restored_environment_path': str(restored),
             'rollback_environment_path': str(rollback), 'live_world_path': str(live / 'world'),
             'rollback_world_path': str(rollback / 'world'), 'environment_only_restore': True,
             'environment_preserve_exclude_relpaths': ['world', 'dragon_backups/world']}
    return live, restored, rollback, state


def _check_game_folder_restored(live, rollback):
    assert (live / 'config' / 'mod.cfg').read_text() == 'old config'
    assert (live / 'options.txt').read_text() == 'old options'
    assert not (live / 'mods').exists() and (rollback / 'mods' / 'new.jar').read_text() == 'added since'
    assert (rollback / 'config' / 'mod.cfg').read_text() == 'current config'
    assert (live / 'world' / 'level.dat').read_text() == 'current world'
    assert (live / 'dragon_backups' / 'world' / 'store.db').read_text() == 'the store'


def test_a_game_folder_swap_moves_its_entries_not_the_folder(tmp_path):
    """Windows cannot rename a folder that is a program's working folder or holds an open file,
    so the game folder stays and its entries move; what the restore keeps whole and the
    snapshot does not hold (the world, the stores) is not moved at all."""
    live, restored, rollback, state = _game_folder_restore(tmp_path)
    inodes = {p: p.stat().st_ino for p in (live, live / 'world', live / 'dragon_backups')}
    path = tmp_path / 'restore-state.json'
    path.write_text(json.dumps(dict(state, status='prepared_external_swap')))
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'swapped', after
    assert after['swap_kept_in_place'] == ['dragon_backups', 'world'], after
    _check_game_folder_restored(live, rollback)
    assert {p: p.stat().st_ino for p in inodes} == inodes


# The entries the engine records for _game_folder_restore: config (both), mods (current only),
# options.txt (snapshot only); the world and dragon_backups stay in place.
def _game_folder_entries(live, restored, rollback):
    names = ['config', 'mods', 'options.txt']
    return ([[str(live / n), str(restored / n), str(rollback / n)] for n in names],
            {'swap_entry_sides': ['both', 'live', 'restored'], 'swap_kept_in_place': ['dragon_backups', 'world']})


@pytest.mark.parametrize('entry, step, done', [
    (0, 'move_live', lambda l, r, b: b.mkdir()),
    (1, 'move_live', lambda l, r, b: (b.mkdir(), _mv(l / 'config', b / 'config'), _mv(r / 'config', l / 'config'))),
    (2, 'move_restored', lambda l, r, b: (b.mkdir(), _mv(l / 'config', b / 'config'), _mv(r / 'config', l / 'config'),
                                          _mv(l / 'mods', b / 'mods'))),
    (2, 'move_restored', lambda l, r, b: (b.mkdir(), _mv(l / 'config', b / 'config'), _mv(r / 'config', l / 'config'),
                                          _mv(l / 'mods', b / 'mods'), _mv(r / 'options.txt', l / 'options.txt'))),
])
def test_a_game_folder_swap_of_entries_cut_short_is_undone(tmp_path, entry, step, done):
    live, restored, rollback, state = _game_folder_restore(tmp_path)
    entries, sides = _game_folder_entries(live, restored, rollback)
    done(live, restored, rollback)
    path, proc = _cut_short(tmp_path, dict(state, **sides), entries, entry, step, kind='prepared_external_swap')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'swap_failed' and after['swap_interrupted'], after
    assert (live / 'config' / 'mod.cfg').read_text() == 'current config'
    assert (live / 'mods' / 'new.jar').read_text() == 'added since'
    assert not (live / 'options.txt').exists()
    assert (restored / 'config' / 'mod.cfg').read_text() == 'old config'
    assert (restored / 'options.txt').read_text() == 'old options'
    assert (live / 'world' / 'level.dat').read_text() == 'current world'


def test_a_game_folder_swap_of_entries_cut_short_while_carrying_over_is_finished(tmp_path):
    live, restored, rollback, state = _game_folder_restore(tmp_path)
    entries, sides = _game_folder_entries(live, restored, rollback)
    rollback.mkdir()
    _mv(live / 'config', rollback / 'config')
    _mv(restored / 'config', live / 'config')
    _mv(live / 'mods', rollback / 'mods')
    _mv(restored / 'options.txt', live / 'options.txt')
    # The preserve steps come after the last entry.
    path, proc = _cut_short(tmp_path, dict(state, **sides), entries, len(entries), 'preserve_env', kind='prepared_external_swap')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert json.loads(path.read_text())['status'] == 'swapped'
    _check_game_folder_restored(live, rollback)


def test_a_game_folder_swap_of_entries_that_cannot_be_finished_puts_everything_back(tmp_path):
    live, restored, rollback, state = _game_folder_restore(tmp_path)
    entries, sides = _game_folder_entries(live, restored, rollback)
    rollback.mkdir()
    _mv(live / 'config', rollback / 'config')
    _mv(restored / 'config', live / 'config')
    _mv(live / 'mods', rollback / 'mods')
    (restored / 'options.txt').unlink()  # deleted by hand
    path, proc = _cut_short(tmp_path, dict(state, **sides), entries, 2, 'move_restored', kind='prepared_external_swap')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'swap_failed' and 'put back as it was' in after['swap_failure_reason'], after
    assert (live / 'config' / 'mod.cfg').read_text() == 'current config'
    assert (live / 'mods' / 'new.jar').read_text() == 'added since'
    assert not (live / 'options.txt').exists()
    assert (restored / 'config' / 'mod.cfg').read_text() == 'old config', 'the restored copy, back where it was prepared'


def _linked_world(tmp_path, allowed):
    """saves/World, a link to a folder on another drive, and a restore of it prepared;
    allowed: swap_through_link, as the mods record it when linkedWorlds is "on"."""
    saves, elsewhere, session = tmp_path / 'saves', tmp_path / 'other-drive', tmp_path / 'session'
    target, live = elsewhere / 'World', saves / 'World'
    restored, rollback = session / 'World', session / 'rollback' / 'World__old'
    write(target, {'level.dat': 'old'})
    write(restored, {'level.dat': 'new'})
    saves.mkdir()
    try:
        os.symlink(target, live, target_is_directory=True)
    except OSError:
        pytest.skip('this system makes no symbolic links here')
    state = {'status': 'prepared', 'live_world_path': str(live), 'restored_world_path': str(restored),
             'rollback_world_path': str(rollback)}
    if allowed:
        state['swap_through_link'] = True
    path = tmp_path / 'restore-state.json'
    path.write_text(json.dumps(state))
    return path, live, target, restored, rollback


def test_a_world_folder_that_is_a_link_stays_one_when_allowed(tmp_path):
    """With swap_through_link, the folder the link leads to is swapped, and the link still
    leads to it, rather than being moved aside for a folder on the link's drive."""
    path, live, target, restored, rollback = _linked_world(tmp_path, allowed=True)
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert live.is_symlink() and os.path.samefile(live, target)
    assert (target / 'level.dat').read_text() == 'new'
    assert (rollback / 'level.dat').read_text() == 'old'


@pytest.mark.parametrize('defer', [False, True])
def test_a_world_folder_that_is_a_link_is_not_swapped_unless_allowed(tmp_path, defer):
    """Without swap_through_link nothing is moved, the link nor what it leads to: the swap
    fails saying why, even where a failed swap would otherwise wait for the world
    (--defer-if-busy, Windows)."""
    path, live, target, restored, rollback = _linked_world(tmp_path, allowed=False)
    args = ['--defer-if-busy'] if defer else []
    proc = cli('complete-restore-swap', '--state-file', str(path), *args, jvm_args=['-Dos.name=Windows 10'] if defer else ())
    assert proc.returncode == 1, proc.stdout + proc.stderr
    assert 'is a link to' in proc.stderr
    assert live.is_symlink() and os.path.samefile(live, target)
    assert (target / 'level.dat').read_text() == 'old'
    assert (restored / 'level.dat').read_text() == 'new'
    assert not rollback.exists()
    state = json.loads(path.read_text())
    assert state['status'] == 'swap_failed' and 'linkedWorlds' in state['swap_failure_reason'], state


def _world_with_linked_region(tmp_path, through, rule_in='shared'):
    """saves/World, whose region/ is a link to a folder on another drive that a ">region" rule
    backs up through, and a restore of it prepared; through: restore_through_links, as the
    mods record it when restoreThroughLinks is on; rule_in: which rule file holds the rule."""
    saves, elsewhere, session = tmp_path / 'saves', tmp_path / 'other-drive', tmp_path / 'session'
    live, target = saves / 'World', elsewhere / 'region'
    restored, rollback = session / 'World', session / 'rollback' / 'World__old'
    write(live, {'level.dat': 'old'})
    write(target, {'r.0.0.mca': 'old region', 'r.9.9.mca': 'added since'})
    write(restored, {'level.dat': 'new', 'region/r.0.0.mca': 'new region'})
    rollback.parent.mkdir(parents=True)
    try:
        os.symlink(target, live / 'region', target_is_directory=True)
    except OSError:
        pytest.skip('this system makes no symbolic links here')
    shared = tmp_path / 'config' / 'world-backup.txt'
    write(shared.parent, {shared.name: '>region\n' if rule_in == 'shared' else ''})
    if rule_in == 'own':
        write(live, {'dragonbackup/rules/backup.txt': '>region\n'})
    state = {'status': 'prepared', 'live_world_path': str(live), 'restored_world_path': str(restored),
             'rollback_world_path': str(rollback), 'world_backup_policy_file': str(shared)}
    if through:
        state['restore_through_links'] = True
    path = tmp_path / 'restore-state.json'
    path.write_text(json.dumps(state))
    return path, live, target, restored, rollback


def test_a_link_a_shared_rule_names_is_restored_through_when_allowed(tmp_path):
    """restore_through_links: what the link leads to is restored, on its own drive, and the link
    stays as it was; what it held before is kept beside it until the deletion queue takes it."""
    path, live, target, restored, rollback = _world_with_linked_region(tmp_path, through=True)
    link_text = os.readlink(live / 'region')
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (live / 'level.dat').read_text() == 'new'
    assert (live / 'region').is_symlink() and os.readlink(live / 'region') == link_text
    assert sorted(p.name for p in target.iterdir()) == ['r.0.0.mca']
    assert (target / 'r.0.0.mca').read_text() == 'new region'
    after = json.loads(path.read_text())
    assert after['status'] == 'swapped', after
    [(rel, _, staged, replaced, session)] = after['through_links']
    assert rel == 'region' and Path(session).parent == target.parent / '.dragonbackup-restore-sessions'
    assert Path(session).name.startswith('dragonbackup_'), 'a name the deletion queue deletes'
    assert (Path(replaced) / 'r.9.9.mca').read_text() == 'added since' and not Path(staged).exists()
    assert (rollback / 'region').is_symlink(), 'the world as it was keeps its link'


def test_a_link_inside_a_link_restored_through_is_restored_through(tmp_path):
    """region/ leads to a folder elsewhere, and a link inside that folder leads to another:
    ">region" names it too (its path through the outer link), as the backup went through it,
    so what it leads to is restored through as well and both links stay."""
    path, live, target, restored, rollback = _world_with_linked_region(tmp_path, through=True)
    inner = tmp_path / 'third-drive' / 'sub'
    write(inner, {'x.dat': 'old inner'})
    os.symlink(inner, target / 'sub', target_is_directory=True)
    write(restored, {'region/sub/x.dat': 'new inner'})
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (live / 'region').is_symlink() and (target / 'r.0.0.mca').read_text() == 'new region'
    assert (target / 'sub').is_symlink() and os.path.samefile(target / 'sub', inner)
    assert (inner / 'x.dat').read_text() == 'new inner'
    assert [e[0] for e in json.loads(path.read_text())['through_links']] == ['region', 'region/sub']


@pytest.mark.parametrize('through, rule_in', [(False, 'shared'), (True, 'own')])
def test_a_link_is_replaced_by_a_folder_unless_restored_through(tmp_path, through, rule_in):
    """Without restore_through_links, or with the rule only in the world's own rule file (a world
    from someone else could name any link there), the restore puts a folder in the link's place
    and leaves what the link leads to as it was."""
    path, live, target, restored, rollback = _world_with_linked_region(tmp_path, through, rule_in)
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not (live / 'region').is_symlink() and (live / 'region' / 'r.0.0.mca').read_text() == 'new region'
    assert (target / 'r.0.0.mca').read_text() == 'old region' and (target / 'r.9.9.mca').exists()
    assert 'through_links' not in json.loads(path.read_text())
    assert not (target.parent / '.dragonbackup-restore-sessions').exists()


def test_a_swap_through_a_link_cut_short_is_undone(tmp_path):
    """Cut short after the world was swapped and what the link leads to moved aside: both go
    back, and the link still leads to the folder as it was."""
    path, live, target, restored, rollback = _world_with_linked_region(tmp_path, through=True)
    session = target.parent / '.dragonbackup-restore-sessions' / 'dragonbackup_through_links_1'
    staged, replaced = session / 'restored' / 'region', session / 'replaced' / 'region'
    _mv(restored / 'region', staged)  # prepared beside the link's folder, a link in its place
    os.symlink(os.readlink(live / 'region'), restored / 'region', target_is_directory=True)
    state = json.loads(path.read_text())
    state['through_links'] = [['region', str(target), str(staged), str(replaced), str(session)]]
    _moved((live, restored, rollback))
    _mv(target, replaced)
    entries = [[str(live), str(restored), str(rollback)], [str(target), str(staged), str(replaced)]]
    path, proc = _cut_short(tmp_path, state, entries, 1, 'move_restored')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'swap_failed' and after['swap_interrupted'], after
    assert (live / 'level.dat').read_text() == 'old' and (live / 'region').is_symlink()
    assert (target / 'r.0.0.mca').read_text() == 'old region' and (target / 'r.9.9.mca').exists()
    assert (staged / 'r.0.0.mca').read_text() == 'new region' and (restored / 'level.dat').read_text() == 'new'


@pytest.mark.skipif(os.name == 'nt' or os.geteuid() == 0, reason='needs a folder this user cannot write to')
def test_a_world_still_in_use_on_windows_is_left_prepared(tmp_path):
    """--defer-if-busy (the mods' swap at shutdown, on Windows): a world swap that fails before
    anything moved puts it all back and leaves the restore prepared, to be swapped once the game
    lets go of the world. A move refused by permissions stands in for a file held open; the
    JVM is told it runs on Windows."""
    saves, session = tmp_path / 'saves', tmp_path / 'session'
    live, restored, rollback = saves / 'World', session / 'World', session / 'rollback' / 'World__old'
    write(live, {'level.dat': 'old'})
    write(restored, {'level.dat': 'new'})
    rollback.parent.mkdir(parents=True)
    path = tmp_path / 'restore-state.json'
    path.write_text(json.dumps({'status': 'prepared', 'live_world_path': str(live), 'restored_world_path': str(restored),
                                'rollback_world_path': str(rollback)}))
    rollback.parent.chmod(0o555)
    try:
        proc = cli('complete-restore-swap', '--state-file', str(path), '--defer-if-busy', jvm_args=['-Dos.name=Windows 10'])
    finally:
        rollback.parent.chmod(0o755)
    assert proc.returncode == 3, proc.stdout + proc.stderr
    after = json.loads(path.read_text())
    assert after['status'] == 'prepared' and not any(k.startswith('swap_') for k in after), after
    assert (live / 'level.dat').read_text() == 'old' and (restored / 'level.dat').read_text() == 'new'
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (live / 'level.dat').read_text() == 'new'


@pytest.mark.skipif(os.name == 'nt' or hasattr(os, 'geteuid') and os.geteuid() == 0, reason='needs a folder its owner cannot delete from')
def test_a_queued_copy_that_cannot_be_deleted_stays_queued(tmp_path):
    """Every backup and restore tidies this queue first: an entry it cannot delete must not stop them, nor the others."""
    temp_base, store = tmp_path / '.temp-copies', tmp_path / 'dragon_backups' / 'World1'
    stuck, other = temp_base / 'dragonbackup_stuck', temp_base / 'dragonbackup_other'
    write(stuck, {'world/level.dat': 'old'})
    write(other, {'world/level.dat': 'old'})
    queue = tmp_path / 'dragon_backups' / 'orphaned-data.json'
    orphan_manifest(queue, [{'category': 'tempcopy', 'path': str(p), 'status': 'queued', 'world_name': 'W'} for p in (stuck, other)])
    (stuck / 'world').chmod(0o555)
    try:
        proc = cli('--store', str(store), 'advance-tempcopy-queue', '--temp-base', str(temp_base), '--json')
    finally:
        (stuck / 'world').chmod(0o755)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not other.exists() and stuck.exists()
    assert [Path(e['path']).name for e in json.loads(queue.read_text())['entries']] == ['dragonbackup_stuck']
    assert cli('--store', str(store), 'advance-tempcopy-queue', '--temp-base', str(temp_base), '--json').returncode == 0
    assert not stuck.exists()


def _swap_game_folder(tmp_path, state):
    path = tmp_path / 'restore-state.json'
    path.write_text(json.dumps(dict(state, status='prepared_external_swap')))
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert json.loads(path.read_text())['status'] == 'swapped'


def test_a_game_folder_swap_with_names_differing_in_case(tmp_path):
    """The snapshot has Mods/, the game folder mods/: one folder on most Windows and Mac
    disks, two on others. The current one is moved aside either way, never written over."""
    live, restored, rollback, state = _game_folder_restore(tmp_path)
    write(restored, {'Mods/old.jar': 'as in the snapshot'})
    _swap_game_folder(tmp_path, state)
    assert (live / 'Mods' / 'old.jar').read_text() == 'as in the snapshot'
    assert not (live / 'mods' / 'new.jar').exists()
    assert (rollback / 'mods' / 'new.jar').read_text() == 'added since'


@pytest.mark.skipif(os.name == 'nt', reason='makes a symbolic link')
def test_a_game_folder_swap_keeps_a_linked_saves_folder(tmp_path):
    live, restored, rollback, state = _game_folder_restore(tmp_path)
    write(tmp_path / 'disk2', {'Mine/level.dat': 'my world'})
    (live / 'saves').symlink_to(tmp_path / 'disk2')
    _swap_game_folder(tmp_path, state)
    assert (live / 'saves').is_symlink() and (live / 'saves' / 'Mine' / 'level.dat').read_text() == 'my world'


def test_a_swap_that_fails_before_it_moves_anything_is_called_failed(tmp_path):
    live, restored, rollback, state = _game_folder_restore(tmp_path)
    before = {p: p.read_bytes() for p in live.rglob('*') if p.is_file()}
    path = tmp_path / 'restore-state.json'
    write(tmp_path, {'server__old/in the way.txt': 'x'})
    path.write_text(json.dumps(dict(state, status='prepared_external_swap', restored_environment_path=str(tmp_path / 'gone'))))
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode != 0
    assert json.loads(path.read_text())['status'] == 'swap_failed'
    assert {p: p.read_bytes() for p in live.rglob('*') if p.is_file()} == before


def test_validate_lists_files_the_world_no_longer_has(tmp_path):
    source, store = tmp_path / 'source', tmp_path / 'store'
    write(source, {'level.dat': 'level', 'data/map_1.dat': 'map'})
    backup(store, source)
    assert cli('--store', str(store), 'validate', '0', str(source)).returncode == 0
    (source / 'data' / 'map_1.dat').unlink()
    proc = cli('--store', str(store), 'validate', '0', str(source))
    assert proc.returncode != 0 and 'data/map_1.dat' in proc.stdout + proc.stderr and 'INVALID' in proc.stdout + proc.stderr
    # A snapshot of the world without it says so, and holds nothing the world lacks.
    backup(store, source)
    proc = cli('--store', str(store), 'validate', '1', str(source))
    assert proc.returncode == 0, proc.stdout + proc.stderr


def test_options_of_other_commands_are_refused(tmp_path):
    source, store = tmp_path / 'source', tmp_path / 'store'
    write(source, {'level.dat': 'level'})
    proc = cli('--store', str(store), 'backup', str(source), '--no-environment', '--dry-run')
    assert proc.returncode == 2 and 'backup has no option --dry-run' in proc.stderr
    assert not store.exists()
    # The mods' own, which the help leaves out, are taken.
    proc = cli('--store', str(store), 'backup', str(source), '--no-environment', '--initiated-by', 'player', '--initiated-by-name', 'Alex')
    assert proc.returncode == 0, proc.stdout + proc.stderr
