"""Commands the mods run besides backups: restore-files, the world swap after a restore
(complete-restore-swap), and the temporary copies interrupted backups leave behind
(advance-tempcopy-queue, prune orphaned)."""
import json
import os

import pytest
from conftest import cli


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
