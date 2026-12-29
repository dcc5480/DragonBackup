"""A backup's temporary copies leave out what did not change (CopyIndex): after each backup
the mods run, the store's copy index lists the files the next one would not read again; the
world's copy leaves those out and names them (--carried), the game folder's copy (the
engine's own) leaves them out itself, and the snapshot takes their entries from the one
before, checked against it. A file named that does not match fails the backup and deletes
the index, so the next copy takes everything."""
import json
import os
import shutil
import time
import zipfile

import pytest
from conftest import cli, corpus_versions, manifest, payload
from test_end_to_end import write_world


def age(root, seconds=3600):
    t = time.time() - seconds
    for p in root.rglob('*'):
        if p.is_file():
            os.utime(p, (t, t))


def files(root):
    return {p.relative_to(root).as_posix(): p.read_bytes() for p in sorted(root.rglob('*')) if p.is_file()}


def make(tmp_path):
    world, game, store = tmp_path / 'world', tmp_path / 'game', tmp_path / 'stores' / 'w'
    write_world(world, corpus_versions()[-1], 'a')
    (world / 'data').mkdir()
    (world / 'data' / 'scores.dat').write_bytes(b'scores' * 50)
    (game / 'mods').mkdir(parents=True)
    with zipfile.ZipFile(game / 'mods' / 'a.jar', 'w') as z:
        z.writestr('a/A.class', b'\xca\xfe\xba\xbe' + os.urandom(3000))
    (game / 'config').mkdir()
    (game / 'config' / 'a.cfg').write_text('setting=1')
    (game / 'options.txt').write_text('fov:70')
    age(world)
    age(game)
    return world, game, store


def log(store):
    return ''.join(p.read_text(errors='replace') for p in sorted((store / 'private' / 'logs').glob('*.log')))


def index(store):
    path = store / 'private' / 'copy-index.json'
    return json.loads(path.read_text()) if path.exists() else None


def copy_world(world, dest, idx):
    """The world copied as the mod copies it: files the index has as they are now left out
    (the mod also compares samples and modes; the engine checks each against its snapshot)."""
    carried = {}
    for p in sorted(world.rglob('*')):
        if not p.is_file():
            continue
        key = p.relative_to(world).as_posix()
        entry = (idx or {}).get('files', {}).get(key)
        if entry and entry[0] == p.stat().st_size and entry[1] == p.stat().st_mtime_ns // 1_000_000:
            carried[key] = entry
            continue
        (dest / key).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(p, dest / key)
    dest.mkdir(parents=True, exist_ok=True)
    return carried


def backup(tmp_path, world, game, store, n, carried=None, version=None, jvm_args=()):
    copy = tmp_path / f'copy-{n}'
    started = int(time.time() * 1000)
    if carried is None:
        carried = copy_world(world, copy, index(store))
    else:
        copy_world(world, copy, None)
        for key in carried:
            (copy / key).unlink()
    args = ['mod-backup', '--world-path', str(world), '--store-path', str(store), '--restore-path', str(copy),
            '--copied-at', str(started), '--environment-path', str(game), '--environment-name', 'game', '--validate']
    if carried:
        listed = tmp_path / f'carried-{n}.json'
        listed.write_text(json.dumps({'format': 1, 'version': version if version is not None else index(store)['version'],
                                      'files': carried}))
        args += ['--carried', str(listed)]
    return cli(*args, jvm_args=jvm_args), carried


def test_unchanged_files_stay_out_of_both_copies(tmp_path):
    world, game, store = make(tmp_path)
    environment = store.parent / '_environments' / 'game'
    proc, carried = backup(tmp_path, world, game, store, 0)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not carried
    first = index(store)
    assert first['version'] == 0
    assert 'region/r.1.0.mca' in first['files'] and first['files']['region/r.1.0.mca'][4] == 1
    assert 'data/scores.dat' in first['files']
    assert index(environment)['version'] == 0

    (world / 'icon.png').write_bytes(b'\x89PNG changed')
    (world / 'data' / 'new.dat').write_bytes(b'new')
    (game / 'config' / 'a.cfg').write_text('setting=2')
    proc, carried = backup(tmp_path, world, game, store, 1)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'region/r.1.0.mca' in carried and 'data/scores.dat' in carried
    assert 'icon.png' not in carried and 'data/new.dat' not in carried
    assert manifest(store, 1)['stats']['files_not_read_again'] >= len(carried)
    assert '2 unchanged' in log(store) and 'left out of the world copy' in log(store)  # the game folder's copy left its own out
    assert index(store)['version'] == 1 and index(environment)['version'] == 1

    for store_path, live, name in ((store, world, 'world'), (environment, game, 'game')):
        out = tmp_path / f'restored-{name}'
        restore = cli('--store', str(store_path), 'restore', '1', str(out), *(['--confirm'] if name == 'game' else []))
        assert restore.returncode == 0, restore.stdout + restore.stderr
        assert files(out) == files(live), name


def test_private_files_stay_out_of_both_copies_too(tmp_path):
    """Files the rules keep in the private section (a world's player files; the game folder's
    logs and screenshots, which can be many) are indexed too, marked private: the next copy
    leaves them out like the rest, and the private snapshot takes them from the one before."""
    world, game, store = make(tmp_path)
    environment = store.parent / '_environments' / 'game'
    (world / 'playerdata').mkdir()
    (world / 'playerdata' / 'p.dat').write_bytes(b'player' * 100)
    (game / 'logs').mkdir()
    (game / 'logs' / '2026-01-01-1.log.gz').write_bytes(os.urandom(2000))
    (game / 'screenshots').mkdir()
    (game / 'screenshots' / 'a.png').write_bytes(b'\x89PNG' + os.urandom(5000))
    age(world)
    age(game)
    proc, _ = backup(tmp_path, world, game, store, 0)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert index(store)['files']['playerdata/p.dat'][5] == 1  # the private section's
    assert 'region/r.1.0.mca' in index(store)['files'] and len(index(store)['files']['region/r.1.0.mca']) == 5
    for key in ('logs/2026-01-01-1.log.gz', 'screenshots/a.png'):
        assert index(environment)['files'][key][5] == 1, key

    proc, carried = backup(tmp_path, world, game, store, 1)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'playerdata/p.dat' in carried
    for store_path, key in ((store, 'playerdata/p.dat'), (environment, 'logs/2026-01-01-1.log.gz'),
                            (environment, 'screenshots/a.png')):
        private = store_path / 'private' / 'store'
        assert key in payload(private, 1)['other_files'], key
        assert manifest(private, 1)['stats']['files_not_read_again'] >= 1
    copied = [line for line in log(store).splitlines() if 'unchanged (' in line and 'left out' in line]
    assert copied and '; 5 unchanged' in copied[-1], copied  # the game folder's five, its log and screenshot too

    # A mirror has each store's index as it is, so the first backup into it, used as the store, skips the same.
    for store_path in (store, environment):
        mirrors = tmp_path / 'mirrors'
        proc = cli('mod-mirror', '--store-path', str(store_path), '--mirror', str(mirrors))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        copies = [p for p in mirrors.rglob('copy-index.json') if p.relative_to(mirrors).parts[-3] == store_path.name]
        assert len(copies) == 1 and copies[0].read_bytes() == (store_path / 'private' / 'copy-index.json').read_bytes()
    for store_path, live, name in ((store, world, 'world'), (environment, game, 'game')):
        out = tmp_path / f'restored-{name}'
        restore = cli('--store', str(store_path), 'restore', '1', str(out), *(['--confirm'] if name == 'game' else []))
        assert restore.returncode == 0, restore.stdout + restore.stderr
        assert files(out) == files(live), name


def test_a_file_the_rules_move_to_the_other_section_is_copied(tmp_path):
    """A "?" rule added since the last backup (or new defaults in an update) moves unchanged
    files to the private section: the copy takes them, so the backup can read them into it."""
    world, game, store = make(tmp_path)
    environment = store.parent / '_environments' / 'game'
    proc, _ = backup(tmp_path, world, game, store, 0)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'config/a.cfg' in index(environment)['files']
    rules = game / 'dragonbackup' / 'rules' / 'backup.txt'
    for n, (rule, private) in enumerate((('?config/a.cfg\n', True), ('', False)), 1):
        rules.parent.mkdir(parents=True, exist_ok=True)
        rules.write_text(rule)
        proc, _ = backup(tmp_path, world, game, store, n)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        # "R:<version>" marks a file this section no longer has
        assert str(payload(environment, n)['other_files']['config/a.cfg']).startswith('R:') is private
        if private:
            assert not str(payload(environment / 'private' / 'store', n)['other_files']['config/a.cfg']).startswith('R:')
        out = tmp_path / f'rules-{n}'
        restore = cli('--store', str(environment), 'restore', str(n), str(out), '--confirm')
        assert restore.returncode == 0, restore.stdout + restore.stderr
        assert (out / 'config' / 'a.cfg').read_text() == 'setting=1'


def test_a_file_named_that_did_change_fails_the_backup(tmp_path):
    world, game, store = make(tmp_path)
    proc, _ = backup(tmp_path, world, game, store, 0)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    idx = index(store)
    entry = list(idx['files']['data/scores.dat'])
    entry[1] += 5000  # a time the snapshot does not have
    proc, _ = backup(tmp_path, world, game, store, 1, carried={'data/scores.dat': entry}, version=idx['version'])
    assert proc.returncode != 0
    assert 'left out of the copy as unchanged' in log(store)
    assert index(store) is None  # the next copy takes everything
    proc, carried = backup(tmp_path, world, game, store, 2)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not carried


def test_files_from_an_older_snapshot_are_refused(tmp_path):
    world, game, store = make(tmp_path)
    proc, _ = backup(tmp_path, world, game, store, 0)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    stale = index(store)
    proc, _ = backup(tmp_path, world, game, store, 1)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    # Named as unchanged since snapshot 0, while 1 is the one before.
    proc, _ = backup(tmp_path, world, game, store, 2, carried={'data/scores.dat': stale['files']['data/scores.dat']},
                     version=stale['version'])
    assert proc.returncode != 0
    assert 'not the snapshot before this one' in log(store)


def test_a_chunk_range_backup_keeps_the_index_but_for_its_range(tmp_path):
    from test_chunk_range_backup import copy_range
    world, game, store = make(tmp_path)
    (world / 'playerdata').mkdir(exist_ok=True)
    (world / 'playerdata' / '1.dat').write_bytes(b'player' * 50)
    age(world)
    proc, _ = backup(tmp_path, world, game, store, 0)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    before = index(store)
    assert 'region/r.0.0.mca' in before['files'] and 'region/r.1.0.mca' in before['files']

    chunks = tmp_path / 'chunks'
    chunks.mkdir()
    copy_range(world, chunks, 0, 0, 1, 1)
    proc = cli('mod-backup', '--world-path', str(world), '--store-path', str(store), '--restore-path', str(chunks),
               '--from=0,0', '--to=1,1', '--dimension', 'region', '--validate')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    # Outside its range it is snapshot 0, read when that one was: the index holds on but for
    # the region file it merged.
    after = index(store)
    assert after['version'] == 1 and after['skip_before'] == before['skip_before']
    assert after['full_read_due'] == before['full_read_due']
    assert set(after['files']) == set(before['files']) - {'region/r.0.0.mca'}
    assert 'playerdata/1.dat' in after['files'], 'a file of the private section, which the range backup shares'
    for key in ('read_at', 'full_read_at'):
        assert manifest(store, 0)[key] and manifest(store, 1)[key] == manifest(store, 0)[key], key

    proc, carried = backup(tmp_path, world, game, store, 2)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'region/r.1.0.mca' in carried and 'data/scores.dat' in carried and 'region/r.0.0.mca' not in carried
    out = tmp_path / 'restored'
    restore = cli('--store', str(store), 'restore', '2', str(out))
    assert restore.returncode == 0, restore.stdout + restore.stderr
    assert files(out) == files(world)


def _last_read(entry, region):
    """When a file was last read whole: its read_in, or the snapshot it is stored from."""
    if region:
        return entry.get('_read_in', -1)
    if 'read_in' in entry:
        return entry['read_in']
    ref = entry['ref']
    return int(ref.split(':')[1]) if isinstance(ref, str) and ref.startswith('D:') else int(ref)


def _marked(snapshot):
    return ({k for k, e in snapshot['regions'].items() if isinstance(e, dict) and e.get('_reread')}
            | {k for k, e in snapshot['other_files'].items() if isinstance(e, dict) and e.get('reread')})


def test_the_rolling_read_takes_a_share_of_the_unchanged_files_at_each_backup(tmp_path):
    """Each backup marks for the next the unchanged files read longest ago, about a
    rereadEvery-th of their bytes: the copy index leaves them out, so the copy takes them, and
    the next backup reads them whole. Nothing changes here, yet within rereadEvery backups
    every file has been read again; no backup reads everything at once."""
    every = 3
    jvm = (f'-Ddragonbackup.rereadEvery={every}',)
    world, game, store = make(tmp_path)
    proc, _ = backup(tmp_path, world, game, store, 0, jvm_args=jvm)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    for n in range(1, 3 * every + 1):
        if n == every:
            # A file added (larger than the rest) and one grown: read as changed, then in turn.
            (world / 'data' / 'big.dat').write_bytes(os.urandom(300_000))
            with open(world / 'data' / 'scores.dat', 'ab') as f:
                f.write(b'more' * 5000)
            for p in (world / 'data' / 'big.dat', world / 'data' / 'scores.dat'):
                t = time.time() - 600
                os.utime(p, (t, t))
        total = sum(p.stat().st_size for p in world.rglob('*') if p.is_file())
        marked = _marked(payload(store, n - 1))
        assert marked, n
        assert not marked & set(index(store)['files']), 'what the next backup reads is left out of the copy index'
        proc, carried = backup(tmp_path, world, game, store, n, jvm_args=jvm)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert not marked & set(carried), 'the copy took them'
        stats = manifest(store, n)['stats']
        assert stats['files_reread'] == len(marked), n
        assert 0 < stats['files_reread_next'] and stats['files_not_read_again'] > 0, n
        assert stats['bytes_reread_next'] < total, 'never everything at once'
        if n >= every:
            snapshot = payload(store, n)
            for region in (True, False):
                entries = snapshot['regions' if region else 'other_files']
                stale = {k: _last_read(e, region) for k, e in entries.items() if isinstance(e, dict) and ('_mtime' in e or 'mtime' in e)}
                assert all(n - v <= every for v in stale.values()), (n, {k: v for k, v in stale.items() if n - v > every})
    out = tmp_path / 'restored'
    assert cli('--store', str(store), 'restore', str(3 * every), str(out)).returncode == 0
    assert files(out) == files(world)


@pytest.mark.skipif(os.name == 'nt' or hasattr(os, 'geteuid') and os.geteuid() == 0, reason='needs a file its owner cannot read')
def test_a_game_folder_file_that_cannot_be_read_does_not_stop_backups(tmp_path):
    world, game, store = make(tmp_path)
    locked = game / 'config' / 'locked.cfg'
    locked.write_text('no one may read this')
    locked.chmod(0)
    proc, _ = backup(tmp_path, world, game, store, 0)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    environment = store.parent / '_environments' / 'game'
    out = tmp_path / 'out'
    assert cli('--store', str(environment), 'restore', '0', str(out), '--confirm').returncode == 0
    names = files(out)
    assert 'locked.cfg' in log(environment) + log(store) + proc.stdout + proc.stderr
    assert not any('locked.cfg' in n for n in names) and any('a.cfg' in n for n in names)
    assert not list(environment.glob('.temp-environment-copies/*'))


@pytest.mark.skipif(os.name == 'nt', reason='makes a symbolic link')
def test_world_folders_that_are_links_keep_their_names(tmp_path):
    """A server with its worlds in several folders, the main one a link (linkedWorlds): the
    snapshot names each folder as the server does, not by where a link leads."""
    from test_mod_commands import write
    server, store = tmp_path / 'server', tmp_path / 'store'
    write(tmp_path / 'disk2' / 'big', {'level.dat': 'level', 'data/a.dat': 'a'})
    write(server, {'world_nether/level.dat': 'nether'})
    (server / 'world').symlink_to(tmp_path / 'disk2' / 'big')
    proc = cli('mod-backup', '--world-path', str(server / 'world'), '--additional-world-path', str(server / 'world_nether'),
               '--store-path', str(store))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '0', str(out)).returncode == 0
    assert {k: v.decode() for k, v in files(out).items()} == {'world/level.dat': 'level', 'world/data/a.dat': 'a', 'world_nether/level.dat': 'nether'}
