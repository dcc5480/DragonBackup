"""World restores write only what differs (KeptFiles): a file the world has already as the
snapshot has it stays, checked by its hash; the swap moves those files from the old folder into
the restored one; and the next backup goes on from the snapshot restored."""
import json
import os
import shutil
import subprocess
import time

import java_cli
import pytest
from conftest import cli, corpus_versions, manifest, payload
from test_copy_index import age, files
from test_end_to_end import write_world

VERSION = corpus_versions()[-1]
REGION = 'region/r.1.0.mca'  # the same in side a and world_a's later backups


def tree(root):
    return {k: (v, (root / k).stat().st_mtime_ns // 1_000_000) for k, v in files(root).items()}


def index(store):
    """The copy index, if it is of the newest snapshot and the one it goes by is still there (as CopyIndex.read)."""
    path = store / 'private' / 'copy-index.json'
    idx = json.loads(path.read_text()) if path.exists() else None
    numbers = [int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*_*.json')]
    return idx if idx and idx.get('newest', idx['version']) == max(numbers) and idx['version'] in numbers else None


def backup(tmp_path, world, store, n, roots=()):
    """A backup as the mods make it: a copy that leaves out what the index has as it is on the disk."""
    copy, idx, carried = tmp_path / f'copy-{n}', index(store), {}
    started = int(time.time() * 1000)
    for root in roots or [world]:
        for p in sorted(root.rglob('*')):
            if not p.is_file() or 'backups' in p.parts:  # (what the rules leave out)
                continue
            key = p.relative_to(root.parent if roots else root).as_posix()
            entry, st = (idx or {}).get('files', {}).get(key), p.stat()
            if entry and (entry[6] if len(entry) > 6 else entry[0], entry[1]) == (st.st_size, st.st_mtime_ns // 1_000_000):
                carried[key] = entry
                continue
            (copy / key).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(p, copy / key)
    for root in roots or [world]:
        (copy / root.name if roots else copy).mkdir(parents=True, exist_ok=True)
    args = ['mod-backup', '--world-path', str(world), '--store-path', str(store), '--restore-path', str(copy),
            '--copied-at', str(started), '--validate',
            *(a for root in roots[1:] for a in ('--additional-world-path', str(root)))]
    if carried:
        listed = tmp_path / f'carried-{n}.json'
        listed.write_text(json.dumps({'format': 1, 'version': idx['version'], 'files': carried}))
        args += ['--carried', str(listed)]
    proc = cli(*args)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return carried


def prepare(tmp_path, store, version, live, *extra):
    """The restore as the mods run it; returns the swap's state and its file."""
    session = tmp_path / 'session'
    record = session / 'kept-files.json'
    session.mkdir(exist_ok=True)
    proc = cli('--store', str(store), 'restore', str(version), str(session / live.name), '--swap-into', str(live),
               '--snapshot-kind', 'world', '--keep-unchanged', str(record), *extra)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    state = {'status': 'prepared', 'live_world_path': str(live), 'restored_world_path': str(session / live.name),
             'rollback_world_path': str(session / 'rollback' / (live.name + '__old')), 'store_path': str(store)}
    if record.exists():
        state['kept_files'] = str(record)
    (session / 'state.json').write_text(json.dumps(state))
    return state, session / 'state.json'


def swap(path, code=0):
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == code, proc.stdout + proc.stderr
    return json.loads(path.read_text())


def fully_restored(tmp_path, store, version):
    out = tmp_path / f'full-{version}'
    proc = cli('--store', str(store), 'restore', str(version), str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return files(out)


@pytest.fixture
def played(tmp_path):
    """A world backed up, played (chunks and files added, changed and gone), and backed up again."""
    world, store = tmp_path / 'saves' / 'World1', tmp_path / 'stores' / 'w'
    write_world(world, VERSION, 'a')
    (world / 'data').mkdir()
    (world / 'data' / 'scores.dat').write_bytes(b'scores' * 50)
    (world / 'data' / 'big.bin').write_bytes(os.urandom(1_200_000))
    (world / 'playerdata').mkdir()
    (world / 'playerdata' / 'someone.dat').write_bytes(b'player' * 20)
    age(world)
    backup(tmp_path, world, store, 0)
    later = tmp_path / 'later'
    write_world(later, VERSION, 'b')
    shutil.copy2(later / 'region' / 'r.0.0.mca', world / 'region' / 'r.0.0.mca')
    shutil.copy2(world / REGION, world / 'region' / 'r.4.4.mca')  # explored since
    (world / 'data' / 'scores.dat').write_bytes(b'higher' * 50)
    (world / 'data' / 'since.txt').write_text('since')
    age(world / 'region', 1800)
    age(world / 'data', 1800)
    os.utime(world / REGION, (time.time() - 3600,) * 2)
    backup(tmp_path, world, store, 1)
    return world, store


def test_a_restore_writes_only_what_differs(tmp_path, played):
    world, store = played
    want = fully_restored(tmp_path, store, 0)
    before, inode = tree(world), (world / 'data' / 'big.bin').stat().st_ino
    state, path = prepare(tmp_path, store, 0, world)
    written, kept = files(tmp_path / 'session' / 'World1'), json.loads((tmp_path / 'session' / 'kept-files.json').read_text())['kept']
    assert 'data/big.bin' in kept and 'poi/r.5.5.mca' in kept and not set(kept) & set(written)
    assert 'level.dat' in written and 'data/scores.dat' in written and 'region/r.0.0.mca' in written
    assert tree(world) == before  # nothing touched while the world is open
    assert swap(path)['status'] == 'swapped'
    assert files(world) == want
    assert (world / 'data' / 'big.bin').stat().st_ino == inode  # moved, not written again
    old = files(tmp_path / 'session' / 'rollback' / 'World1__old')
    assert old['data/since.txt'] == b'since' and 'region/r.4.4.mca' in old and 'data/big.bin' not in old

    # The next backup goes on from the snapshot restored: it reads next to nothing and stores nothing.
    now = index(store)
    assert (now['version'], now['newest']) == (0, 1)
    carried = backup(tmp_path, world, store, 2)
    assert 'region/r.0.0.mca' in carried and 'data/scores.dat' in carried, sorted(carried)
    stats = manifest(store, 2)['stats']
    assert stats['added_chunks'] == stats['updated_chunks'] == stats['diff_chunks'] == 0, stats
    assert index(store)['version'] == 2 and 'newest' not in index(store)
    assert fully_restored(tmp_path, store, 2) == want
    assert 'region/r.0.0.mca' in backup(tmp_path, world, store, 3)  # and so does the one after
    proc = cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr


@pytest.fixture
def all_marked(monkeypatch):
    """Every backup marks all it may for the next to read again (the rolling read, a 24th of it by default)."""
    monkeypatch.setattr(java_cli, 'DEFAULT_JVM_ARGS', ['-Ddragonbackup.rereadEvery=1'])


def test_files_marked_to_be_read_again_stay_too(tmp_path, all_marked, played):
    """The copy index leaves out what the rolling read marked, so that the next backup reads it;
    a restore reads what it keeps anyway, so it does not write those files again."""
    world, store = played
    want = fully_restored(tmp_path, store, 0)
    assert not index(store)['files']  # all marked
    inode = (world / 'data' / 'big.bin').stat().st_ino
    damaged = world / 'poi' / 'r.5.5.mca'  # as it was by size and time, but not by its hash
    st, data = damaged.stat(), bytearray(damaged.read_bytes())
    data[-1] ^= 1
    damaged.write_bytes(bytes(data))
    os.utime(damaged, ns=(st.st_atime_ns, st.st_mtime_ns))
    state, path = prepare(tmp_path, store, 0, world)
    kept = json.loads((tmp_path / 'session' / 'kept-files.json').read_text())['kept']
    assert {'data/big.bin', 'playerdata/someone.dat', REGION} <= set(kept), sorted(kept)
    assert not {'poi/r.5.5.mca', 'data/scores.dat', 'region/r.0.0.mca', 'level.dat'} & set(kept), sorted(kept)
    assert swap(path)['status'] == 'swapped'
    assert files(world) == want
    assert (world / 'data' / 'big.bin').stat().st_ino == inode


def test_chunks_and_files_that_come_back_after_a_restore_are_not_stored_again(tmp_path, played):
    world, store = played
    shutil.copytree(world, tmp_path / 'was')
    swap(prepare(tmp_path, store, 0, world)[1])
    backup(tmp_path, world, store, 2)
    assert str(payload(store, 2)['regions']['region/r.4.4.mca']['0,0']).startswith('R')  # known as removed
    shutil.rmtree(world)
    shutil.copytree(tmp_path / 'was', world)
    backup(tmp_path, world, store, 3)
    assert manifest(store, 3)['stats']['added_chunks'] == 0, manifest(store, 3)['stats']
    assert fully_restored(tmp_path, store, 3) == files(tmp_path / 'was')


def test_what_changed_right_after_a_restore_is_compared_with_both(tmp_path, played):
    """Chunks as in the newest snapshot again at the first backup after the restore are named, not stored."""
    world, store = played
    was = (world / 'region' / 'r.0.0.mca').read_bytes()
    swap(prepare(tmp_path, store, 0, world)[1])
    (world / 'region' / 'r.0.0.mca').write_bytes(was)
    backup(tmp_path, world, store, 2)
    stats = manifest(store, 2)['stats']
    assert stats['added_chunks'] == stats['updated_chunks'] == stats['diff_chunks'] == 0, stats
    assert fully_restored(tmp_path, store, 2)['region/r.0.0.mca'] == fully_restored(tmp_path, store, 1)['region/r.0.0.mca']


@pytest.mark.parametrize('name', ['data/big.bin', REGION])
def test_a_damaged_file_is_restored_though_its_size_and_time_are_as_backed_up(tmp_path, played, name):
    world, store = played
    want, times = fully_restored(tmp_path, store, 0), (world / name).stat()
    data = bytearray((world / name).read_bytes())
    data[9000:9100] = bytes(b ^ 0xFF for b in data[9000:9100])
    (world / name).write_bytes(data)
    os.utime(world / name, ns=(times.st_atime_ns, times.st_mtime_ns))
    _, path = prepare(tmp_path, store, 0, world)
    assert name in files(tmp_path / 'session' / 'World1')
    swap(path)
    assert files(world) == want


def test_files_the_game_changes_as_it_closes_are_restored_after_all(tmp_path, played):
    world, store = played
    want = fully_restored(tmp_path, store, 0)
    _, path = prepare(tmp_path, store, 0, world)
    kept = json.loads((tmp_path / 'session' / 'kept-files.json').read_text())['kept']
    assert 'data/big.bin' in kept and 'poi/r.5.5.mca' in kept
    with open(world / 'data' / 'big.bin', 'r+b') as f:
        f.write(b'saved while closing')
    (world / 'poi' / 'r.5.5.mca').unlink()
    swap(path)
    assert files(world) == want
    assert 'data/big.bin' not in index(store)['files']
    backup(tmp_path, world, store, 2)
    assert fully_restored(tmp_path, store, 2) == want


def interrupted(tmp_path, path, moved):
    """The swap stopped while it moved the kept files: the folders in place, the first `moved` of the files too."""
    state = json.loads(path.read_text())
    live, restored, old = (os.path.realpath(state[k]) for k in ('live_world_path', 'restored_world_path', 'rollback_world_path'))
    os.makedirs(os.path.dirname(old))
    os.rename(live, old)
    os.rename(restored, live)
    kept = sorted(json.loads(open(state['kept_files']).read())['kept'])
    for key in kept[:moved]:
        os.rename(os.path.join(old, key), os.path.join(live, key))
    path.write_text(json.dumps(dict(state, status='swapping', swap_of='prepared', swap_entries=[[live, restored, old]],
                                    swap_entry=1, swap_step='keep', swap_order='moves_first')))
    return kept, old


@pytest.mark.parametrize('moved', [0, 1, 99])
def test_a_swap_cut_short_while_it_moves_kept_files_is_finished(tmp_path, played, moved):
    world, store = played
    want = fully_restored(tmp_path, store, 0)
    _, path = prepare(tmp_path, store, 0, world)
    interrupted(tmp_path, path, moved)
    assert swap(path)['status'] == 'swapped'
    assert files(world) == want and index(store)['version'] == 0


def test_a_swap_that_cannot_move_a_kept_file_puts_everything_back(tmp_path, played):
    world, store = played
    before = tree(world)
    _, path = prepare(tmp_path, store, 0, world)
    kept, old = interrupted(tmp_path, path, 2)
    lost = kept[-1]
    os.unlink(os.path.join(old, lost))
    state = swap(path, code=1)
    assert state['status'] == 'swap_failed' and 'everything was put back' in state['swap_failure_reason'], state
    assert tree(world) == {k: v for k, v in before.items() if k != lost}


def test_several_world_folders_keep_what_each_has(tmp_path):
    server, store = tmp_path / 'server', tmp_path / 'stores' / 'w'
    roots = [server / 'World1', server / 'World1_nether']
    for root in roots:
        write_world(root, VERSION, 'a')
        (root / 'backups').mkdir()
        (root / 'backups' / 'other.zip').write_bytes(b'not backed up')
    age(server)
    backup(tmp_path, roots[0], store, 0, roots)
    (roots[0] / 'icon.png').write_bytes(b'changed')
    (roots[1] / 'region' / 'r.7.7.mca').write_bytes((roots[1] / REGION).read_bytes())
    backup(tmp_path, roots[0], store, 1, roots)
    want = fully_restored(tmp_path, store, 0)
    _, path = prepare(tmp_path, store, 0, roots[0])
    kept = json.loads((tmp_path / 'session' / 'kept-files.json').read_text())['kept']
    assert f'World1/{REGION}' in kept and 'World1_nether/icon.png' in kept, sorted(kept)
    swap(path)
    for root in roots:
        now = files(root)
        assert now.pop('backups/other.zip') == b'not backed up'
        assert now == {k.split('/', 1)[1]: v for k, v in want.items() if k.startswith(root.name + '/')}
    carried = backup(tmp_path, roots[0], store, 2, roots)
    assert f'World1/{REGION}' in carried and manifest(store, 2)['stats']['added_chunks'] == 0


def test_a_kept_file_in_a_folder_that_otherwise_persists_stays(tmp_path):
    """backups/ is left out of backups but for one file a rule lets in: the folder is carried over piece by piece."""
    world, store = tmp_path / 'saves' / 'World1', tmp_path / 'stores' / 'w'
    write_world(world, VERSION, 'a')
    (world / 'dragonbackup' / 'rules').mkdir(parents=True)
    (world / 'dragonbackup' / 'rules' / 'backup.txt').write_text('/extra/*\n!/extra/in.txt\n')
    (world / 'extra').mkdir()
    (world / 'extra' / 'in.txt').write_text('in')
    (world / 'extra' / 'out.txt').write_text('out')
    age(world)
    backup(tmp_path, world, store, 0)
    (world / 'icon.png').write_bytes(b'changed')
    backup(tmp_path, world, store, 1)
    _, path = prepare(tmp_path, store, 0, world)
    swap(path)
    assert (world / 'extra' / 'in.txt').read_text() == 'in' and (world / 'extra' / 'out.txt').read_text() == 'out'


def test_the_snapshots_around_a_restore_can_be_deleted(tmp_path, played):
    world, store = played
    swap(prepare(tmp_path, store, 0, world)[1])
    with open(world / 'region' / 'r.0.0.mca', 'r+b') as f:  # another chunk's timestamp: the file is read
        f.seek(4096 + 4 * 1000)
        f.write(b'\0\0\0\1')
    backup(tmp_path, world, store, 2)
    want = fully_restored(tmp_path, store, 2)
    for version in ('0', '1'):
        proc = cli('--store', str(store), 'delete', version)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        proc = cli('--store', str(store), 'verify', 'all', '--deep')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    shutil.rmtree(tmp_path / 'full-2')
    assert fully_restored(tmp_path, store, 2) == want


@pytest.mark.parametrize('why', ['no index', 'a backup since', 'the snapshot restored deleted'])
def test_without_a_current_index_everything_is_written_or_copied(tmp_path, played, why):
    world, store = played
    if why == 'the snapshot restored deleted':
        swap(prepare(tmp_path, store, 0, world)[1])
        assert cli('--store', str(store), 'delete', '0').returncode == 0
        want = files(world)
        backup(tmp_path, world, store, 2)
        assert fully_restored(tmp_path, store, 2) == want
        return
    want = fully_restored(tmp_path, store, 0)
    if why == 'no index':
        (store / 'private' / 'copy-index.json').unlink()
    else:
        assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    state, path = prepare(tmp_path, store, 0, world)
    assert not json.loads((tmp_path / 'session' / 'kept-files.json').read_text())['kept']
    assert files(tmp_path / 'session' / 'World1') == want
    swap(path)
    assert files(world) == want
    assert 'data/big.bin' in backup(tmp_path, world, store, 3)  # what the restore wrote is not copied again even so


def test_a_chunk_backup_after_a_restore_lists_the_rest_as_restored(tmp_path, played):
    """Not as the newest snapshot, which is the world before the restore."""
    world, store = played
    want = fully_restored(tmp_path, store, 0)
    swap(prepare(tmp_path, store, 0, world)[1])
    copy = tmp_path / 'chunks'
    (copy / 'region').mkdir(parents=True)
    shutil.copy2(world / 'region' / 'r.0.0.mca', copy / 'region' / 'r.0.0.mca')
    proc = cli('mod-backup', '--world-path', str(world), '--store-path', str(store), '--restore-path', str(copy), '--validate',
               '--from', '0,0', '--to', '3,3', '--dimension', 'region')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    now = fully_restored(tmp_path, store, 2)
    assert 'data/since.txt' not in now and 'region/r.4.4.mca' not in now
    assert now == want
    assert 'data/big.bin' in backup(tmp_path, world, store, 3)  # and the next backup still leaves the rest out
    assert manifest(store, 3)['stats']['added_chunks'] == 0
    assert fully_restored(tmp_path, store, 3) == want


@pytest.mark.parametrize('restored', [False, True])
def test_an_edit_since_does_not_fail_the_next_backup(tmp_path, played, restored):
    """A path removed from the snapshots after the copy index was written is read and stored again."""
    world, store = played
    if restored:
        swap(prepare(tmp_path, store, 0, world)[1])
    proc = cli('--store', str(store), 'remove', '--path', 'data/big.bin')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'data/big.bin' not in backup(tmp_path, world, store, 2)
    assert fully_restored(tmp_path, store, 2)['data/big.bin'] == (world / 'data' / 'big.bin').read_bytes()


@pytest.mark.parametrize('through', [True, False])
def test_files_a_link_leads_to_are_never_moved_out_of_there(tmp_path, through):
    """A ">" rule backs up what a link leads to: it is elsewhere, perhaps another world's too,
    so a restore writes those files, unchanged or not, and moves none away."""
    world, store, elsewhere = tmp_path / 'saves' / 'World1', tmp_path / 'stores' / 'w', tmp_path / 'other-drive' / 'linked'
    write_world(world, VERSION, 'a')
    (elsewhere / 'sub').mkdir(parents=True)
    (elsewhere / 'sub' / 'same.txt').write_text('same')
    (elsewhere / 'changed.txt').write_text('as backed up')
    try:
        os.symlink(elsewhere, world / 'linked', target_is_directory=True)
    except OSError:
        pytest.skip('this system makes no symbolic links here')
    rules = tmp_path / 'world-backup.txt'
    rules.write_text('>linked\n')
    age(world)
    age(elsewhere)
    proc = cli('mod-backup', '--world-path', str(world), '--store-path', str(store), '--policy-file', str(rules), '--validate')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'linked/sub/same.txt' in index(store)['files']
    (elsewhere / 'changed.txt').write_text('changed since')
    state, path = prepare(tmp_path, store, 0, world, '--backup-policy-file', str(rules))
    kept = json.loads((tmp_path / 'session' / 'kept-files.json').read_text())['kept']
    assert REGION in kept and not [k for k in kept if k.startswith('linked/')], sorted(kept)
    path.write_text(json.dumps(dict(state, world_backup_policy_file=str(rules), restore_through_links=through)))
    assert swap(path)['status'] == 'swapped'
    assert {k: v for k, v in files(world / 'linked').items()} == {'sub/same.txt': b'same', 'changed.txt': b'as backed up'}
    assert (world / 'linked').is_symlink() == through
    assert (elsewhere / 'sub' / 'same.txt').read_text() == 'same'
    assert (elsewhere / 'changed.txt').read_text() == ('as backed up' if through else 'changed since')


# Game folders (the snapshot of a game folder restored, alone or with a world).

def write_game(game, roots=('saves/World1',)):
    (game / 'mods').mkdir(parents=True)
    (game / 'mods' / 'big.jar').write_bytes(os.urandom(300_000))
    (game / 'mods' / 'gone.jar').write_bytes(b'gone' * 100)
    (game / 'config' / 'deep' / 'er').mkdir(parents=True)
    (game / 'config' / 'deep' / 'er' / 'same.cfg').write_text('same')
    (game / 'config' / 'mod.cfg').write_text('as backed up')
    (game / 'options.txt').write_text('fov:70')
    (game / 'servers.dat').write_bytes(b'servers')
    (game / 'cache').mkdir()
    (game / 'cache' / 'index.bin').write_text('left out of backups')
    for root in roots:
        write_world(game / root, VERSION, 'a')
    age(game)


def backup_game(game, store, *excluded):
    proc = cli('mod-backup-game-folder', '--game-folder-path', str(game), '--store-path', str(store), '--game-folder-name', 'g', '--validate',
               *(a for e in excluded for a in ('--exclude-path', str(game / e))))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return proc.stdout + proc.stderr


def prepare_game(game, store, version, worlds, world_store=None, world_version=0, keep=True, bundle=False, extra=()):
    """A game folder restore as the mods run it, with the world (worlds: its folders) if world_store is given."""
    session = game / '.dragonbackup-restore-sessions' / 'dragonbackup_env_restore_1'
    restored, old = session / game.name, session.parent / (game.name + '__old')
    session.mkdir(parents=True)
    records = {'kept_environment_files': session / 'kept-game-folder-files.json', 'kept_files': session / 'kept-files.json'}
    proc = cli('--store', str(store), 'restore', str(version), str(restored), '--confirm', '--swap-into', str(game), '--snapshot-kind',
               'environment', *(a for w in worlds for a in ('--exclude-path', w)), *extra,
               *(('--keep-unchanged', str(records['kept_environment_files'])) if keep else ()))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    relpaths = []
    if world_store:
        out = restored / worlds[0]
        proc = cli('--store', str(world_store), 'restore', str(world_version), str(out), '--swap-into', str(game / worlds[0]),
                   '--snapshot-kind', 'world', *(('--keep-unchanged', str(records['kept_files'])) if keep else ()))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        if bundle:  # as BackupProcess.unbundleRestoredWorlds
            aside = out.with_name(out.name + '.dragonbackup_bundle')
            out.rename(aside)
            for child in sorted(aside.iterdir()):
                child.rename(out.with_name(child.name))
                relpaths.append(out.with_name(child.name).relative_to(restored).as_posix())
            aside.rmdir()
    state = {'status': 'prepared_external_swap', 'live_environment_path': str(game), 'restored_environment_path': str(restored),
             'rollback_environment_path': str(old), 'live_world_path': str(game / worlds[0]), 'restored_world_path': str(restored / worlds[0]),
             'rollback_world_path': str(old / worlds[0]), 'environment_only_restore': not world_store, 'restored_world_relpaths': relpaths,
             'environment_preserve_exclude_relpaths': list(worlds), 'store_path': str(store),
             **{k: str(p) for k, p in records.items() if p.exists()}}
    path = game.parent / 'state.json'
    path.write_text(json.dumps(state))
    return state, path


def game_tree(game):
    return {k: v for k, v in tree(game).items() if not k.startswith('.dragonbackup-restore-sessions/')}


def twin(tmp_path, game):
    """The same game folder elsewhere, for a restore that writes everything."""
    other = tmp_path / 'twin' / game.name
    shutil.copytree(game, other)
    return other


def test_a_game_folder_restore_writes_only_what_differs(tmp_path):
    game, store = tmp_path / 'mc' / 'game', tmp_path / 'stores' / 'g'
    write_game(game)
    (game / 'mods' / 'huge.zip').write_bytes(os.urandom(65 << 20))  # stored in parts
    age(game)
    backup_game(game, store, 'saves/World1')
    (game / 'config' / 'mod.cfg').write_text('changed')
    (game / 'mods' / 'new.jar').write_bytes(b'new')
    (game / 'mods' / 'gone.jar').unlink()
    backup_game(game, store, 'saves/World1')
    other = twin(tmp_path, game)
    swap(prepare_game(other, store, 0, ['saves/World1'], keep=False)[1])
    before, inodes = game_tree(game), {k: (game / k).stat().st_ino for k in ('mods/big.jar', 'options.txt')}

    state, path = prepare_game(game, store, 0, ['saves/World1'])
    written = files(tmp_path / 'mc' / 'game' / '.dragonbackup-restore-sessions' / 'dragonbackup_env_restore_1' / 'game')
    kept = json.loads(open(state['kept_environment_files']).read())['kept']
    assert set(written) == {'config/mod.cfg', 'mods/gone.jar'}, sorted(written)
    assert set(kept) == {'mods/big.jar', 'mods/huge.zip', 'config/deep/er/same.cfg', 'options.txt', 'servers.dat'}
    assert game_tree(game) == before
    assert swap(path)['status'] == 'swapped'
    assert game_tree(game) == game_tree(other)
    assert {k: (game / k).stat().st_ino for k in inodes} == inodes  # moved, not written again
    assert set(files(game / '.dragonbackup-restore-sessions' / 'game__old')) == {'config/mod.cfg', 'mods/new.jar'}

    now = index(store)
    assert (now['version'], now['newest']) == (0, 1)
    backup_game(game, store, 'saves/World1')
    stats = manifest(store, 2)['stats']
    assert not [k for k, v in stats.items() if v and k in ('added_files', 'updated_files', 'diff_files')], stats
    assert fully_restored_game(tmp_path, store, 2) == fully_restored_game(tmp_path, store, 0)


def fully_restored_game(tmp_path, store, version):
    out = tmp_path / f'full-game-{version}'
    proc = cli('--store', str(store), 'restore', str(version), str(out), '--confirm')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return files(out)


@pytest.mark.parametrize('roots', [('saves/World1',), ('World1', 'World1_nether')])
def test_a_world_restored_with_the_game_folder_keeps_what_it_has(tmp_path, roots):
    """In saves/ beside other worlds, or a server's several world folders in one snapshot."""
    game, store, worlds = tmp_path / 'mc' / 'game', tmp_path / 'stores' / 'g', tmp_path / 'stores' / 'w'
    write_game(game, roots)
    (game / 'saves' / 'Other').mkdir(parents=True)
    (game / 'saves' / 'Other' / 'level.dat').write_bytes(b'another world')
    several = [game / r for r in roots] if len(roots) > 1 else ()
    backup_game(game, store, *roots)
    backup(tmp_path, game / roots[0], worlds, 0, several)
    for root in roots:
        (game / root / 'icon.png').write_bytes(b'changed')
        (game / root / 'since.txt').write_text('since')
    (game / 'config' / 'mod.cfg').write_text('changed')
    backup_game(game, store, *roots)
    backup(tmp_path, game / roots[0], worlds, 1, several)
    other = twin(tmp_path, game)
    swap(prepare_game(other, store, 0, roots, worlds, keep=False, bundle=bool(several))[1])

    state, path = prepare_game(game, store, 0, roots, worlds, bundle=bool(several))
    kept = json.loads(open(state['kept_files']).read())['kept']
    prefixes = [r + '/' for r in roots] if several else ['']
    assert all(p + REGION in kept for p in prefixes), sorted(kept)
    # As the game closed, it wrote one of the files kept in each world.
    for root in roots:
        (game / root / 'poi' / 'r.5.5.mca').write_bytes(b'saved while closing')
    assert swap(path)['status'] == 'swapped'
    assert game_tree(game) == game_tree(other)
    assert not list(game.rglob('*.changed'))
    assert (index(worlds)['version'], index(store)['version']) == (0, 0)
    assert prefixes[0] + 'poi/r.5.5.mca' not in index(worlds)['files']
    backup(tmp_path, game / roots[0], worlds, 2, several)
    assert manifest(worlds, 2)['stats']['added_chunks'] == 0


def test_a_world_in_a_linked_folder_is_restored_whole_with_the_game_folder(tmp_path):
    """saves/ leads to another drive: the swap moves the link away, so nothing is moved out of there."""
    game, store, worlds, elsewhere = tmp_path / 'mc' / 'game', tmp_path / 'stores' / 'g', tmp_path / 'stores' / 'w', tmp_path / 'drive' / 'saves'
    write_game(game)
    elsewhere.parent.mkdir()
    (game / 'saves').rename(elsewhere)
    try:
        os.symlink(elsewhere, game / 'saves', target_is_directory=True)
    except OSError:
        pytest.skip('this system makes no symbolic links here')
    backup_game(game, store, 'saves/World1')
    backup(tmp_path, game / 'saves' / 'World1', worlds, 0)
    want, there = files(game / 'saves' / 'World1'), tree(elsewhere)
    state, path = prepare_game(game, store, 0, ['saves/World1'], worlds, extra=['--outside-links', 'ignore'])
    assert json.loads(open(state['kept_files']).read())['kept']
    swap(path)
    assert files(game / 'saves' / 'World1') == want
    assert tree(elsewhere) == there


@pytest.mark.parametrize('lost', [False, True])
def test_a_game_folder_swap_cut_short_while_it_moves_kept_files(tmp_path, lost):
    """Finished by the next run; or, if one of the files is gone, everything goes back."""
    game, store, worlds = tmp_path / 'mc' / 'game', tmp_path / 'stores' / 'g', tmp_path / 'stores' / 'w'
    write_game(game)
    backup_game(game, store, 'saves/World1')
    backup(tmp_path, game / 'saves' / 'World1', worlds, 0)
    (game / 'config' / 'mod.cfg').write_text('changed')
    backup_game(game, store, 'saves/World1')
    before = game_tree(game)
    state, path = prepare_game(game, store, 0, ['saves/World1'], worlds)
    live, restored, old = (os.path.realpath(state[k]) for k in ('live_environment_path', 'restored_environment_path', 'rollback_environment_path'))
    os.makedirs(old)
    entries, sides = [], []
    for name in ('config', 'mods', 'options.txt', 'saves', 'servers.dat'):
        os.rename(os.path.join(live, name), os.path.join(old, name))
        both = os.path.exists(os.path.join(restored, name))
        if both:
            os.rename(os.path.join(restored, name), os.path.join(live, name))
        entries.append([os.path.join(d, name) for d in (live, restored, old)])
        sides.append('both' if both else 'live')
    assert sides == ['both', 'both', 'live', 'both', 'live']
    os.rename(os.path.join(old, 'options.txt'), os.path.join(live, 'options.txt'))  # the first of them
    if lost:
        os.unlink(os.path.join(old, 'mods', 'big.jar'))
    path.write_text(json.dumps(dict(state, status='swapping', swap_of='prepared_external_swap', swap_entries=entries, swap_entry=len(entries),
                                    swap_step='keep', swap_entry_sides=sides, swap_kept_in_place=['.dragonbackup-restore-sessions', 'cache'])))
    after = swap(path, code=1 if lost else 0)
    if lost:
        assert after['status'] == 'swap_failed' and 'everything was put back' in after['swap_failure_reason'], after
        assert game_tree(game) == {k: v for k, v in before.items() if k != 'mods/big.jar'}
    else:
        want = dict(before, **{'config/mod.cfg': game_tree(game)['config/mod.cfg']})
        assert after['status'] == 'swapped' and game_tree(game) == want
        assert (game / 'config' / 'mod.cfg').read_text() == 'as backed up'


# From the command line, into a folder with files in it.

def loud(*args):
    """The CLI with its summaries, which cli() silences."""
    proc = subprocess.run([*java_cli.java_command(), *args], capture_output=True, text=True, env=java_cli.java_env())
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return proc.stdout + proc.stderr


@pytest.mark.parametrize('kind', ['world', 'game folder'])
def test_a_command_line_restore_writes_only_what_differs(tmp_path, kind):
    source, store, out = tmp_path / 'source', tmp_path / 'store', tmp_path / 'out'
    write_game(source, ['World1'])
    target = source / 'World1' if kind == 'world' else source
    if kind == 'world':
        proc = cli('--store', str(store), 'backup', str(target), '--no-game-folder')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    else:
        backup_game(target, store, 'World1')
    restore = ['--store', str(store), 'restore', '0', str(out), '--confirm']
    assert 'left as they were' not in loud(*restore)
    want = tree(out)
    changed, damaged = ('icon.png', REGION) if kind == 'world' else ('config/mod.cfg', 'mods/big.jar')
    size = len((out / damaged).read_bytes())
    (out / changed).write_bytes(b'changed')
    times = (out / damaged).stat()
    (out / damaged).write_bytes(b'\1' * size)
    os.utime(out / damaged, ns=(times.st_atime_ns, times.st_mtime_ns))
    same = 'level.dat' if kind == 'world' else 'options.txt'
    os.utime(out / same, (1, 1))  # only its time
    (out / 'extra.txt').write_text('not in the snapshot')
    os.chmod(out / same, 0o444)  # could not be written
    said = loud(*restore)
    os.chmod(out / same, 0o644)
    assert 'file(s) already as in the snapshot were left as they were' in said
    now = tree(out)
    assert now.pop('extra.txt')[0] == b'not in the snapshot'
    assert now == want
    said = loud('--store', str(store), 'restore-files', '0', str(out), '--path', changed)
    assert '0 restored, 0 failed; 1 file(s) already as in the snapshot' in said
