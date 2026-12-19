"""Moving files and region files between a store's two sections afterwards: `move-private`
takes paths the patterns select out of the store itself into its private section, in every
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


def test_moving_files_and_a_region_file_into_the_private_section_and_back(tmp_path):
    store, copies = backed_up_public(tmp_path, steps=3, write=write_nether)
    moving = ['logs/2026-10-01-1.log.gz', 'logs/latest.log', 'DIM-1/region/r.0.0.mca', PLAYER_FILE]
    assert PLAYER_FILE.encode() in stored_bytes(store)

    result = move(store, 'move-private', '--path', 'logs/', '--path', 'playerdata/', '--path', 'DIM-1/', '--note', 'belongs there')
    assert result['moved'] == {str(i): sorted(moving) for i in range(3)}
    assert result['stored_whole_moved'] == 0 and result['private_snapshots_made'] == 3, 'no snapshot had a private section'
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
    """The rules changed back and forth, so the log was kept in one section, then the other."""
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


def test_a_snapshot_sharing_a_private_section_gets_its_own(tmp_path):
    """A chunk range backup names the previous snapshot's private section; once a path moves
    into the private section, it has its own, which starts as a copy of that one."""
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

    # Snapshot 1 lists snapshot 0's notes.txt and untouched r.1.0: it goes on sharing 0's part.
    result = move(store, 'move-private', '--path', 'notes.txt', '--path', 'region/r.1.0.mca')
    assert sorted(result['moved']) == ['0', '1'] and result['private_snapshots_made'] == 0
    assert metadata(store, 1)['private_snapshot'] == 0
    assert {'notes.txt', 'logs/latest.log'} <= set(payload(private(store), 0)['other_files'])
    assert restore_all(store, tmp_path, 'after') == before
    # The range changed r.0.0's chunks, so snapshot 1's r.0.0 differs from 0's: its own part,
    # starting as a copy of 0's.
    result = move(store, 'move-private', '--path', 'region/r.0.0.mca')
    assert result['private_snapshots_made'] == 1 and metadata(store, 1)['private_snapshot'] == 1
    shared = payload(private(store), 1)
    assert {'notes.txt', 'logs/latest.log'} <= set(shared['other_files'])
    assert {'region/r.0.0.mca', 'region/r.1.0.mca'} <= set(shared['regions'])
    assert restore_all(store, tmp_path, 'own') == before
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    # The region file is the private section's now, so a chunk range backup there takes one there.
    proc = cli('--store', str(store), 'backup', str(world), '--from', '32,0', '--to', '33,1')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert metadata(store, 2)['private_snapshot'] == 2 and 'region/r.1.0.mca' not in payload(store, 2)['regions']
    assert 'region/r.1.0.mca' in payload(private(store), 2)['regions']
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    # Snapshot 0's own private section is untouched by snapshot 1's: deleting 1 leaves 0 whole.
    assert json.loads(cli('--store', str(store), 'delete', '1', '--json').stdout)['deleted'] == [1]
    assert restore_all(store, tmp_path, 'deleted')[0] == before[0]


def test_two_moves_within_a_second(tmp_path):
    """Edits name their new payloads by the second: one within the same second as the last
    must not overwrite a payload another snapshot's delta is based on."""
    from java_cli import run_with_engine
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
    assert cli('--store', str(store), 'backup', str(world), '--from', '0,0', '--to', '1,1').returncode == 0
    before = restore_all(store, tmp_path, 'before')
    s = str(store)
    proc = run_with_engine(Path(__file__).parent / 'helpers' / 'RunInOneProcess.java',
                           '--store', s, '-q', 'move-private', '--path', 'notes.txt', '--path', 'region/r.1.0.mca', '--then',
                           '--store', s, '-q', 'move-private', '--path', 'region/r.0.0.mca')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert restore_all(store, tmp_path, 'after') == before
    assert cli('--store', s, 'verify', 'all', '--deep').returncode == 0


def test_moving_needs_the_private_section_the_snapshots_name(tmp_path):
    store, copies = backed_up_public(tmp_path, steps=2)
    assert not private(store).exists(), 'nothing private: no private section yet'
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


def test_a_move_leaving_copies_behind_is_refused_unless_asked(tmp_path):
    """A copied file is stored as a reference to the original, and a log renamed with lines
    added as an append diff of the old name's version: moving one without the other would
    leave its content where it was, so the move is refused, listing them, before anything
    changes. With --leave-copies, the moved version is stored whole, and one that stays and
    was built on a moved one is left to remove's rules."""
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
    before = store_state(store)
    for paths in (['maps/original.bin', 'logs/server.log'], ['maps/copy.bin', 'logs/server-1.log']):
        args = [a for p in paths for a in ('--path', p)]
        dry = move(store, 'move-private', *args, '--dry-run')
        assert len(dry['copies_left']) == 2 and all(any(p in c for p in paths) for c in dry['copies_left']), dry
        proc = move(store, 'move-private', *args, ok=False)
        out = proc.stdout + proc.stderr
        assert proc.returncode != 0 and '--leave-copies' in out and 'Nothing was moved' in out, out
        assert 'maps/copy.bin' in out and 'maps/original.bin' in out and 'server-1.log' in out
        assert store_state(store) == before
        assert not (store / 'private' / 'unfinished-edit.json').exists(), 'refused: nothing to finish'
    other = tmp_path / 'other'
    shutil.copytree(store, other)
    result = move(other, 'move-private', '--path', 'maps/original.bin', '--path', 'logs/server.log', '--leave-copies')
    assert result['stored_whole_moved'] == 0 and result['stored_whole'] == 2, 'the versions that stay, as remove does'
    restores_as(other, tmp_path, copies, lambda i, rel: False)

    result = move(store, 'move-private', '--path', 'maps/copy.bin', '--path', 'logs/server-1.log', '--leave-copies')
    assert result['stored_whole_moved'] == 2, result
    restores_as(store, tmp_path, copies, lambda i, rel: False)

    result = move(store, 'move-private', '--path', 'maps/', '--path', 'logs/')
    assert result['stored_whole_moved'] == 0 and result['copies_left'] == [], 'what they referred to moves with them'
    restores_as(store, tmp_path, copies, lambda i, rel: False)
    # move-main only warns: the copies staying private keep nothing from anyone. (The renamed
    # log was stored whole by the --leave-copies move above, so only the copy is listed.)
    args = ['--store', str(store), 'move-main', '--path', 'maps/original.bin', '--path', 'logs/server.log']
    proc = cli(*args, '--dry-run')
    assert proc.returncode == 0 and 'Warning: 1 version(s)' in proc.stderr and 'maps/copy.bin' in proc.stderr, proc.stderr
    result = move(store, 'move-main', '--path', 'maps/original.bin', '--path', 'logs/server.log')
    assert result['stored_whole_moved'] == 0, 'nothing moving refers to a path that stays'
    assert len(result['copies_left']) == 1 and result['moved'], result
    restores_as(store, tmp_path, copies, lambda i, rel: False)


def test_an_interrupted_move_is_finished_by_moving_again(tmp_path):
    """Stopped after the private section named the moved versions but before the store itself
    lost them, the path is in both sections; moving again finishes the job."""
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


def test_rule_file_marks_are_refused_in_command_patterns(tmp_path):
    """A leading "?" or ">" marks a rule in a rule file. In a command's pattern it would
    be a wildcard or a name (and in --exclude a private rule), so it is refused with a
    hint; "\\?" and "\\>" stand for the character itself."""
    store, _ = backed_up_public(tmp_path)
    world = tmp_path / 'world'
    for args in (['move-private', '--path', '?logs/'], ['move-main', '--path', '!?logs/'],
                 ['remove', '--path', '>logs/'], ['apply-private-rules', '--private', '?logs/'],
                 ['apply-private-rules', '--private', '!logs/'],
                 ['backup', str(world), '--no-environment', '--exclude', '?logs/'],
                 ['backup', str(world), '--no-environment', '--include', '>link'],
                 ['backup', str(world), '--environment', str(tmp_path), '--environment-private', '?x']):
        proc = cli('--store', str(store), *args)
        assert proc.returncode == 2 and 'rule file' in proc.stderr, (args, proc.stderr)
    if os.name == 'nt':
        return   # Windows file names cannot hold "?"
    (world / '?odd').write_text('a name that starts with ?')
    (world / 'xodd').write_text('not this one')
    before = store_state(store)
    assert move(store, 'remove', '--path', '\\?odd', '--dry-run')['removed'] == {}
    assert store_state(store) == before
    assert cli('--store', str(store), 'backup', str(world), '--no-environment', '--exclude', '\\?odd').returncode == 0
    latest = max(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*_*.json'))
    files = payload(store, latest)['other_files']
    assert '?odd' not in files and 'xodd' in files, sorted(files)
    result = move(store, 'remove', '--path', '\\?odd', '--path', 'xodd', '--snapshots', str(latest), '--dry-run')
    assert result['removed'] == {str(latest): ['xodd']}, result


def test_a_small_copy_with_the_same_content_counts_too(tmp_path):
    """Files under 4 KiB are not stored as references, but one with the same content as a
    moving file still holds it: the move is refused. Empty files do not count."""
    def write(world, step):
        write_world(world, step)
        (world / 'config').mkdir(exist_ok=True)
        (world / 'config' / 'token.txt').write_text('secret-token-1234')
        (world / 'config' / 'token-backup.txt').write_text('secret-token-1234')
        (world / 'config' / 'empty-a').write_text('')
        (world / 'empty-b').write_text('')

    store, copies = backed_up_public(tmp_path, steps=1, write=write)
    proc = move(store, 'move-private', '--path', 'config/token.txt', '--path', 'config/empty-a', ok=False)
    assert proc.returncode != 0 and 'config/token-backup.txt v0 stays' in proc.stdout + proc.stderr
    assert 'empty-b' not in proc.stdout + proc.stderr
    assert move(store, 'move-private', '--path', 'config/')['copies_left'] == []
    restores_as(store, tmp_path, copies, lambda i, rel: False)


def test_apply_private_rules(tmp_path):
    """Each backup records the rules it applied in its private data. The rules changed: the
    first two backups kept the logs and the player's file in the store itself, the third
    used the defaults (private). apply-private-rules with the last backup's rules moves the
    earlier ones too; more rules (a file, --private) come after them; and with a rule file
    keeping them in the store itself, they move back."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    public = tmp_path / 'public.txt'
    public.write_text(PUBLIC)
    copies = []
    for step in range(3):
        write_world(world, step)
        args = ['--store', str(store), 'backup', str(world), '--no-environment'] + (['--policy-file', str(public)] if step < 2 else [])
        assert cli(*args).returncode == 0
        copies.append(tmp_path / f'step-{step}')
        shutil.copytree(world, copies[-1])
    recorded = json.loads(next((store / 'private' / 'snapshots').glob('*_2.json')).read_text())['policy_rules']
    assert '?/playerdata/' in recorded[''] and '!?*.log' not in recorded['']
    assert '!?*.log' in json.loads(next((store / 'private' / 'snapshots').glob('*_0.json')).read_text())['policy_rules']['']
    assert 'policy_rules' not in manifest(store, 2)['metadata'], 'kept private'

    def apply(*args, ok=True):
        proc = cli('--store', str(store), 'apply-private-rules', *map(str, args), '--json')
        if ok:
            assert proc.returncode == 0, proc.stdout + proc.stderr
            return json.loads(proc.stdout)
        return proc

    dry = apply('--last-backup-rules', '--dry-run')
    assert sorted(dry['to_private']['moved']) == ['0', '1', '2'], 'snapshot 2 lists them as removed: the markers move too'
    assert dry['to_main']['moved'] == {}
    result = apply('--last-backup-rules')
    assert sorted(result['to_private']['moved']['0']) == ['logs/2026-10-01-1.log.gz', 'logs/latest.log', PLAYER_FILE]
    assert not {'logs/latest.log', PLAYER_FILE} & stored_paths(store / 'store.db')
    restores_as(store, tmp_path, copies, lambda i, rel: False)
    assert apply('--last-backup-rules')['to_private']['moved'] == {}, 'nothing left to move'

    notes = tmp_path / 'notes.txt'
    notes.write_text('?notes.txt\n')
    result = apply('--last-backup-rules', '--rules', notes, '--private', 'level.dat')
    assert all(sorted(paths) == ['level.dat', 'notes.txt'] for paths in result['to_private']['moved'].values())
    restores_as(store, tmp_path, copies, lambda i, rel: False)

    # The defaults with the public rules after them: logs and the player's file come back,
    # and so do notes.txt and level.dat (no "?" rule names them now).
    result = apply('--rules', public)
    assert sorted(result['to_main']['moved']['2']) == sorted(['logs/2026-10-01-1.log.gz', 'logs/latest.log', PLAYER_FILE,
                                                             'level.dat', 'notes.txt'])
    assert not {'logs/latest.log', 'level.dat'} & stored_paths(private(store) / 'store.db')
    restores_as(store, tmp_path, copies, lambda i, rel: False)

    assert apply(ok=False).returncode == 2
    for path in (store / 'private' / 'snapshots').glob('*_2.json'):
        data = json.loads(path.read_text())
        del data['policy_rules']
        path.write_text(json.dumps(data))
    proc = apply('--last-backup-rules', ok=False)
    assert proc.returncode != 0 and 'recorded no rules' in proc.stdout + proc.stderr
