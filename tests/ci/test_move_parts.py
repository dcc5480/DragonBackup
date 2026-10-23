"""Moving files and region files between a store's two parts afterwards: `move-private`
takes paths the patterns select out of the store itself into its private part, in every
snapshot, and `move-main` takes them back. The stored versions move as they are (same
numbers, same diffs), are checked where they now are, and only then go from where they
were; every snapshot restores exactly as before."""
import json
import os
import shutil
import sqlite3
import tempfile
from pathlib import Path

from conftest import cli, manifest, payload

from test_private_store import bytes_tree
from test_store_editing import PUBLIC, restores_as, store_state, stored_bytes, write_nether, write_world
from test_store_editing import PLAYER, backed_up as backed_up_public

PLAYER_FILE = f'playerdata/{PLAYER}.dat'


def move(store, command, *args, ok=True):
    proc = cli('--store', str(store), command, *map(str, args), '--json')
    if ok:
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return json.loads(proc.stdout)
    return proc


def private(store):
    return store / 'private' / 'store'


def rows(db, sql):
    conn = sqlite3.connect(db)
    try:
        return conn.execute(sql).fetchall()
    finally:
        conn.close()


def stored_paths(db):
    return ({r[0] for r in rows(db, 'SELECT DISTINCT path FROM files')}
            | {r[0] for r in rows(db, 'SELECT path FROM regions JOIN chunks USING (region_id)')})


def restore_all(store, tmp_path, label):
    """Every snapshot restored: {index: {path: bytes}}."""
    out = {}
    for path in sorted((store / 'snapshots').glob('*_*.json')):
        index = int(path.stem.rsplit('_', 1)[1])
        target = Path(tempfile.mkdtemp(dir=tmp_path)) / f'{label}-{index}'
        proc = cli('--store', str(store), 'restore', str(index), str(target))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        out[index] = bytes_tree(target)
    return out


def test_moving_files_and_a_region_file_into_the_private_part_and_back(tmp_path):
    store, copies = backed_up_public(tmp_path, steps=3, write=write_nether)
    moving = ['logs/2026-10-01-1.log.gz', 'logs/latest.log', 'DIM-1/region/r.0.0.mca', PLAYER_FILE]
    assert PLAYER_FILE.encode() in stored_bytes(store)

    result = move(store, 'move-private', '--path', 'logs/', '--path', 'playerdata/', '--path', 'DIM-1/', '--note', 'belongs there')
    assert result['moved'] == {str(i): sorted(moving) for i in range(3)}
    assert result['stored_whole_moved'] == 0 and result['private_snapshots_made'] == 3, 'no snapshot had a private part'
    for index in range(3):
        assert not set(moving) & (set(payload(store, index)['regions']) | set(payload(store, index)['other_files']))
        assert manifest(store, index)['edits'][-1] == {**manifest(store, index)['edits'][-1], 'action': 'moved', 'to': 'private',
                                                        'paths_moved': 4, 'note': 'belongs there'}
        held = payload(private(store), index)
        assert set(moving) <= set(held['regions']) | set(held['other_files'])
        assert manifest(private(store), index)['edits'][-1]['from'] == 'main'
    # The versions moved as they were: the nether chunk is still a diff of version 0.
    assert payload(private(store), 1)['regions']['DIM-1/region/r.0.0.mca']['0,0'] == 'D:1:0'
    assert not set(moving) & stored_paths(store / 'store.db')
    assert set(moving) <= stored_paths(private(store) / 'store.db')
    assert PLAYER_FILE.encode() not in stored_bytes(store) and b'UUID of player' not in stored_bytes(store)
    restores_as(store, tmp_path, copies, lambda i, rel: False)

    result = move(store, 'move-main', '--path', 'logs/', '--path', 'playerdata/', '--path', 'DIM-1/')
    assert result['moved'] == {str(i): sorted(moving) for i in range(3)}
    assert not set(moving) & stored_paths(private(store) / 'store.db')
    assert payload(store, 2)['regions']['DIM-1/region/r.0.0.mca']['0,0'] == 'D:1:0'
    restores_as(store, tmp_path, copies, lambda i, rel: False)
    assert move(store, 'move-main', '--path', 'logs/')['moved'] == {}


def test_a_path_whose_history_alternates_between_the_parts(tmp_path):
    """The rules changed back and forth, so the log was kept in one part, then the other."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    public = tmp_path / 'public.txt'
    public.write_text(PUBLIC)
    copies = []
    for step in range(5):
        write_world(world, step)
        args = ['--store', str(store), 'backup', str(world), '--no-environment']
        if step % 2 == 0:
            args += ['--policy-file', str(public)]
        assert cli(*args).returncode == 0
        copies.append(tmp_path / f'step-{step}')
        shutil.copytree(world, copies[-1])
    in_main = {i for i in range(5) if 'logs/latest.log' in payload(store, i)['other_files']
               and not payload(store, i)['other_files']['logs/latest.log'].__str__().startswith('R')}
    assert in_main == {0, 2, 4}
    before = restore_all(store, tmp_path, 'before')

    result = move(store, 'move-private', '--path', 'logs/latest.log')
    assert sorted(result['moved']) == ['0', '1', '2', '3', '4'], 'removal markers move too'
    assert result['private_snapshots_made'] == 3, 'snapshots 0, 2 and 4 kept nothing privately'
    assert not {'logs/latest.log'} & stored_paths(store / 'store.db')
    assert restore_all(store, tmp_path, 'private') == before
    restores_as(store, tmp_path, copies, lambda i, rel: False)

    move(store, 'move-main', '--path', 'logs/', '--path', 'playerdata/')
    assert not {'logs/latest.log', PLAYER_FILE} & stored_paths(private(store) / 'store.db')
    assert restore_all(store, tmp_path, 'main') == before


def test_a_snapshot_sharing_a_private_part_gets_its_own(tmp_path):
    """A chunk range backup names the previous snapshot's private part; once a path moves
    into the private part, it has its own, which starts as a copy of that one."""
    from storeinfo import metadata
    from test_chunk_restore import VERSION
    from test_end_to_end import write_world as write_chunks
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_chunks(world, VERSION, 'a')
    (world / 'logs').mkdir()
    (world / 'logs' / 'latest.log').write_text('private\n')
    (world / 'notes.txt').write_text('first\n')
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    shutil.rmtree(world / 'region')
    write_chunks(world, VERSION, 'b')
    proc = cli('--store', str(store), 'backup', str(world), '--from', '0,0', '--to', '1,1')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert metadata(store, 1)['private_snapshot'] == 0
    before = restore_all(store, tmp_path, 'before')

    result = move(store, 'move-private', '--path', 'notes.txt', '--path', 'region/r.1.0.mca')
    assert sorted(result['moved']) == ['0', '1'] and result['private_snapshots_made'] == 1
    assert metadata(store, 1)['private_snapshot'] == 1
    shared = payload(private(store), 1)['other_files']
    assert 'logs/latest.log' in shared and 'notes.txt' in shared
    assert restore_all(store, tmp_path, 'after') == before
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    # The region file is the private part's now, so a chunk range backup there takes one there.
    proc = cli('--store', str(store), 'backup', str(world), '--from', '32,0', '--to', '33,1')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert metadata(store, 2)['private_snapshot'] == 2 and 'region/r.1.0.mca' not in payload(store, 2)['regions']
    assert 'region/r.1.0.mca' in payload(private(store), 2)['regions']
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    # Snapshot 0's own private part is untouched by snapshot 1's: deleting 1 leaves 0 whole.
    assert json.loads(cli('--store', str(store), 'delete', '1', '--json').stdout)['deleted'] == [1]
    assert restore_all(store, tmp_path, 'deleted')[0] == before[0]


def test_moving_needs_the_private_part_the_snapshots_name(tmp_path):
    store, copies = backed_up_public(tmp_path, steps=2)
    assert not private(store).exists(), 'nothing private: no private part yet'
    copy = tmp_path / 'copy'
    shutil.copytree(store, copy)
    move(copy, 'move-private', '--path', 'notes.txt')
    assert (private(copy) / 'store.db').is_file()
    restores_as(copy, tmp_path, copies, lambda i, rel: False)

    shared = tmp_path / 'shared'
    shutil.copytree(copy, shared, ignore=shutil.ignore_patterns('private'))
    for command in ('move-private', 'move-main'):
        proc = move(shared, command, '--path', 'level.dat', ok=False)
        assert proc.returncode != 0 and 'copied without private/' in proc.stdout + proc.stderr
    assert move(store, 'move-main', '--path', 'notes.txt')['moved'] == {}


def test_versions_referring_to_a_path_that_stays_are_stored_whole(tmp_path):
    """A copied file is stored as a reference to the original, and a log renamed with lines
    added as an append diff of the old name's version: moving one without the other stores
    the moved version whole, and moving the other leaves the one that stays to remove's rules."""
    content = os.urandom(8192)
    lines = b''.join(b'[12:00:00] line %d of a long log\n' % i for i in range(40000))

    def write(world, step):
        write_world(world, step)
        (world / 'maps').mkdir(exist_ok=True)
        (world / 'maps' / ('original.bin' if step == 0 else 'copy.bin')).write_bytes(content)
        if step == 0:
            (world / 'logs' / 'server.log').write_bytes(lines)
        else:
            (world / 'maps' / 'original.bin').unlink()
            (world / 'logs' / 'server.log').unlink()
            (world / 'logs' / 'server-1.log').write_bytes(lines + b'[12:00:01] stopping\n')

    store, copies = backed_up_public(tmp_path, steps=2, write=write)
    other = tmp_path / 'other'
    shutil.copytree(store, other)
    result = move(other, 'move-private', '--path', 'maps/original.bin', '--path', 'logs/server.log')
    assert result['stored_whole_moved'] == 0 and result['stored_whole'] == 2, 'the versions that stay, as remove does'
    restores_as(other, tmp_path, copies, lambda i, rel: False)

    result = move(store, 'move-private', '--path', 'maps/copy.bin', '--path', 'logs/server-1.log')
    assert result['stored_whole_moved'] == 2, result
    restores_as(store, tmp_path, copies, lambda i, rel: False)

    result = move(store, 'move-private', '--path', 'maps/', '--path', 'logs/')
    assert result['stored_whole_moved'] == 0, 'what they referred to moves with them'
    restores_as(store, tmp_path, copies, lambda i, rel: False)
    result = move(store, 'move-main', '--path', 'maps/original.bin', '--path', 'logs/server.log')
    assert result['stored_whole_moved'] == 0, 'nothing moving refers to a path that stays'
    restores_as(store, tmp_path, copies, lambda i, rel: False)


def test_an_interrupted_move_is_finished_by_moving_again(tmp_path):
    """Stopped after the private part named the moved versions but before the store itself
    lost them, the path is in both parts; moving again finishes the job."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    copies = []
    for step in range(3):
        write_nether(world, step)
        assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
        copies.append(tmp_path / f'step-{step}')
        shutil.copytree(world, copies[-1])
    done = tmp_path / 'done'
    shutil.copytree(store, done)
    move(done, 'move-private', '--path', 'notes.txt', '--path', 'DIM-1/')
    shutil.rmtree(private(store))
    shutil.copytree(private(done), private(store))
    restores_as(store, tmp_path, copies, lambda i, rel: False)

    result = move(store, 'move-private', '--path', 'notes.txt', '--path', 'DIM-1/')
    assert sorted(result['moved']) == ['0', '1', '2'] and result['rows_copied'] == 0, 'already there'
    assert not {'notes.txt', 'DIM-1/region/r.0.0.mca'} & stored_paths(store / 'store.db')
    restores_as(store, tmp_path, copies, lambda i, rel: False)
    assert move(store, 'move-private', '--path', 'notes.txt')['moved'] == {}


def test_a_large_file_moves_with_its_parts(tmp_path):
    big = bytes(range(256)) * (65 * 4096)   # 65 MiB: stored in parts

    def write(world, step):
        write_world(world, step)
        (world / 'big.bin').write_bytes(big + b'more' * step)

    store, copies = backed_up_public(tmp_path, steps=2, write=write)
    move(store, 'move-private', '--path', 'big.bin')
    assert rows(store / 'store.db', 'SELECT count(*) FROM file_parts') == [(0,)]
    assert rows(private(store) / 'store.db', 'SELECT count(*) FROM file_parts')[0][0] > 0
    restores_as(store, tmp_path, copies, lambda i, rel: False)
    move(store, 'move-main', '--path', 'big.bin')
    assert rows(private(store) / 'store.db', 'SELECT count(*) FROM file_parts') == [(0,)]
    restores_as(store, tmp_path, copies, lambda i, rel: False)


def test_a_dry_run_changes_nothing_and_usage(tmp_path):
    store, _ = backed_up_public(tmp_path)
    before = store_state(store)
    result = move(store, 'move-private', '--path', 'logs/', '--dry-run')
    assert result['dry_run'] and sorted(result['moved']) == ['0', '1']
    assert store_state(store) == before and not private(store).exists()
    assert move(store, 'move-private', '--path', 'no-such-file')['moved'] == {}
    assert move(store, 'move-private', ok=False).returncode == 2
    assert move(store, 'move-main', 'logs/', ok=False).returncode == 2
