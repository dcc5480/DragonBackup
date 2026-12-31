"""Mirrors (backup --mirror DIR): a second, complete copy of each store in DIR (laid out as the
backup folder: DIR/<store>, DIR/_gamefolders/<name>), brought up to date after each backup,
which restores as the store does. After plain backups a sync copies only the rows added;
after an edit it compares every row. A folder that is not this store's mirror is refused,
and a sync that fails is a warning: the backup itself succeeds."""
import sqlite3
import subprocess
import tempfile
from pathlib import Path

from conftest import cli
from java_cli import java_command, java_env

from make_store_fixture import UUID, write_world
from test_private_store import bytes_tree

OWN_KEYS = ('mirror_of', 'mirror_state', 'mirror_verified', 'mirror_check')
# The rolling mirror check takes all of a mirror at each sync (a 24th by default).
WHOLE = ('--check-every', '1')


def backup(store, world, mirrors, *extra):
    args = ['--store', str(store), 'backup', str(world)]
    args += list(extra) if extra else ['--no-game-folder']
    for m in mirrors:
        args += ['--mirror', str(m)]
    # Not quiet: the mirror's line is printed only then.
    proc = subprocess.run([*java_command(), *args], capture_output=True, text=True, env=java_env())
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return proc


def tables(db):
    """Every row of every table (store_meta but a mirror's own keys), in key order."""
    conn = sqlite3.connect(db)
    try:
        out = {}
        names = [r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")]
        for name in names:
            rows = conn.execute(f'SELECT * FROM "{name}"').fetchall()
            if name == 'store_meta':
                rows = [r for r in rows if r[0] not in OWN_KEYS]
            out[name] = sorted(rows, key=repr)
        return out
    finally:
        conn.close()


def files(store):
    return {p.relative_to(store).as_posix(): p.read_bytes() for p in sorted(store.rglob('*'))
            if p.is_file() and p.parts[len(store.parts)] in ('snapshots', 'private')
            and 'logs' not in p.relative_to(store).parts and not p.name.startswith('store.db') and p.name != 'write.lock'}


def same_store(store, mirror):
    assert tables(mirror / 'store.db') == tables(store / 'store.db')
    assert files(mirror) == files(store)
    if (store / 'private' / 'store' / 'store.db').exists():
        assert tables(mirror / 'private' / 'store' / 'store.db') == tables(store / 'private' / 'store' / 'store.db')


def restored(store, index, tmp_path):
    target = Path(tempfile.mkdtemp(dir=tmp_path)) / 'world'
    proc = cli('--store', str(store), 'restore', str(index), str(target))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return bytes_tree(target)


def test_a_mirror_is_a_whole_store_kept_up_to_date(tmp_path):
    world, store, mirrors = tmp_path / 'world', tmp_path / 'backups' / 'MyWorld', tmp_path / 'mirrors'
    world.mkdir()
    write_world(world, 0)
    proc = backup(store, world, [mirrors])
    mirror = mirrors / 'MyWorld'
    assert f'Mirror {mirror}: made' in proc.stdout
    same_store(store, mirror)
    for step in (1, 2):
        write_world(world, step)
        proc = backup(store, world, [mirrors])
        assert 'copied' in proc.stdout and 'compared whole' not in proc.stdout, proc.stdout
        same_store(store, mirror)
    # The private section (the player file, the log) is mirrored too, and restores from the mirror.
    assert (mirror / 'private' / 'store' / 'store.db').exists()
    for i in range(3):
        assert restored(mirror, i, tmp_path) == restored(store, i, tmp_path)
    assert f'playerdata/{UUID}.dat' in restored(mirror, 2, tmp_path)
    proc = cli('--store', str(mirror), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr

    # Edits change and delete rows: the next sync compares every row and makes the mirror the same.
    for args in (['remove', '--path', 'logs/'], ['delete', '1'], ['rewrite', 'line', 'LINE']):
        proc = cli('--store', str(store), *args)
        assert proc.returncode == 0, proc.stdout + proc.stderr
    write_world(world, 3)
    proc = backup(store, world, [mirrors])
    assert 'compared whole' in proc.stdout, proc.stdout
    same_store(store, mirror)
    for i in (0, 2, 3):
        assert restored(mirror, i, tmp_path) == restored(store, i, tmp_path)
    # Nothing new: nothing copied.
    proc = backup(store, world, [mirrors])
    same_store(store, mirror)


def test_the_environment_store_is_mirrored_beside_the_world_store(tmp_path):
    world, game = tmp_path / 'game' / 'saves' / 'World', tmp_path / 'game'
    world.mkdir(parents=True)
    write_world(world, 0)
    (game / 'config').mkdir()
    (game / 'config' / 'a.toml').write_text('a = 1\n')
    store, mirrors = tmp_path / 'backups' / 'World', tmp_path / 'mirrors'
    backup(store, world, [mirrors], '--game-folder', str(game), '--game-folder-name', 'pack')
    same_store(store, mirrors / 'World')
    same_store(tmp_path / 'backups' / '_gamefolders' / 'pack', mirrors / '_gamefolders' / 'pack')


def test_the_logs_and_the_copy_index_are_mirrored_too(tmp_path):
    """For troubleshooting if the store is lost: a log added to gets only the bytes added, one
    changed otherwise is copied whole, one the store compressed away is removed; of the status
    files, those of runs that failed (any status but success, or unreadable) are copied, as the
    mod keeps them for good, and not those of runs that succeeded nor progress files; the copy
    index follows the store's."""
    import os
    world, store, mirrors = tmp_path / 'world', tmp_path / 'backups' / 'MyWorld', tmp_path / 'mirrors'
    world.mkdir()
    write_world(world, 0)
    logs = store / 'private' / 'logs'
    logs.mkdir(parents=True)
    # A month long past: the next command compresses it into its .gz.
    (logs / 'dragonbackup-2020-01.log').write_text('2020-01-05 10:00:00 old line\n')
    (logs / 'lag.log').write_text('tick\n' * 2000)
    (logs / 'notify').mkdir()
    (logs / 'notify' / 'dragonbackup_progress_1.json').write_text('{}')
    (logs / 'notify' / 'dragonbackup_notify_1.json').write_text('{"status": "success"}')
    (logs / 'notify' / 'dragonbackup_notify_2.json').write_text('{"status": "backup_failed", "error": "disk full"}')
    (logs / 'notify' / 'dragonbackup_notify_3.json').write_text('{"status": ')
    (store / 'private' / 'copy-index.json').parent.mkdir(parents=True, exist_ok=True)
    (store / 'private' / 'copy-index.json').write_text('{"format": 1}')
    backup(store, world, [mirrors])
    mirror = mirrors / 'MyWorld'
    mirror_logs = mirror / 'private' / 'logs'

    def sync():
        proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirrors))
        assert proc.returncode == 0, proc.stdout + proc.stderr

    names = sorted(p.name for p in mirror_logs.iterdir())
    assert 'dragonbackup-2020-01.log.gz' in names and 'dragonbackup-2020-01.log' not in names, names
    assert sorted(p.name for p in (mirror_logs / 'notify').iterdir()) == [
        'dragonbackup_notify_2.json', 'dragonbackup_notify_3.json']
    assert (mirror_logs / 'notify' / 'dragonbackup_notify_2.json').read_text() == '{"status": "backup_failed", "error": "disk full"}'
    assert (mirror_logs / 'lag.log').read_bytes() == (logs / 'lag.log').read_bytes()
    assert (mirror / 'private' / 'copy-index.json').read_text() == '{"format": 1}'
    # The month's log: what the mirror has is the start of the store's (the sync's own lines come after).
    month = [n for n in names if n.endswith('.log') and n != 'lag.log']
    assert len(month) == 1, names
    assert (logs / month[0]).read_bytes().startswith((mirror_logs / month[0]).read_bytes())

    # Added to: only the bytes added are written. A mark at the mirror's start (time kept) stays.
    copy = mirror_logs / 'lag.log'
    st = copy.stat()
    copy.write_bytes(b'T' + copy.read_bytes()[1:])
    os.utime(copy, ns=(st.st_atime_ns, st.st_mtime_ns))
    with open(logs / 'lag.log', 'a') as f:
        f.write('late\n')
    sync()
    assert copy.read_bytes() == b'T' + (logs / 'lag.log').read_bytes()[1:]
    # Changed otherwise (its end differs): copied whole.
    (logs / 'lag.log').write_text('other\n' * 3000)
    (store / 'private' / 'copy-index.json').write_text('{"format": 1, "files": {}}')
    sync()
    assert copy.read_bytes() == (logs / 'lag.log').read_bytes()
    assert (mirror / 'private' / 'copy-index.json').read_text() == '{"format": 1, "files": {}}'
    # Removed from the store: removed from the mirror.
    (logs / 'lag.log').unlink()
    (store / 'private' / 'copy-index.json').unlink()
    (logs / 'notify' / 'dragonbackup_notify_2.json').unlink()
    # Written again as a success: the mirror's copy goes.
    (logs / 'notify' / 'dragonbackup_notify_3.json').write_text('{"status": "success"}')
    sync()
    assert not copy.exists() and not (mirror / 'private' / 'copy-index.json').exists()
    assert list((mirror_logs / 'notify').iterdir()) == []
    same_store(store, mirror)


def snapshot_numbers(store):
    return sorted(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*.json'))


def test_an_edit_brings_the_mirrors_up_to_date(tmp_path):
    """An edit syncs the mirrors given (--mirror) and those the store's game lists
    (mirrorFolders in config/dragonbackup/dragonbackup.json, whose store-location.json names
    the store's folder): one in the game folder, one in a folder elsewhere (in a folder named
    after the game's); one listed but not made yet is left for the next backup. --no-mirror
    syncs none. An edit of a mirror itself is undone by the next sync, which compares it
    whole. An edit cut short in the store is carried into the mirror until it is finished."""
    import json
    game = tmp_path / 'Pack'
    world = game / 'saves' / 'World'
    store = game / 'dragon_backups' / 'World'
    config = game / 'config' / 'dragonbackup'
    config.mkdir(parents=True)
    elsewhere = tmp_path / 'elsewhere'
    (config / 'dragonbackup.json').write_text(json.dumps({'mirrorFolders': ['mirrors', str(elsewhere), 'not-yet']}))
    (config / 'store-location.json').write_text(json.dumps({'in_use': str(game / 'dragon_backups')}))
    inside, outside, manual = game / 'mirrors', elsewhere / 'Pack', tmp_path / 'manual'
    for step in range(5):
        write_world(world, step)
        backup(store, world, [inside, outside, manual])
    for m in (inside, outside, manual):
        same_store(store, m / 'World')

    # Both the game's mirrors follow; the one only given to backups does not, unless given.
    assert cli('--store', str(store), 'delete', '1').returncode == 0
    for m in (inside, outside):
        same_store(store, m / 'World')
    assert 1 in snapshot_numbers(manual / 'World')
    assert not (game / 'not-yet').exists()
    assert cli('--store', str(store), 'delete', '2', '--mirror', str(manual)).returncode == 0
    for m in (inside, outside, manual):
        same_store(store, m / 'World')
    proc = cli('--store', str(store), 'remove', '--path', 'logs/*', '--no-mirror')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert tables(inside / 'World' / 'store.db') != tables(store / 'store.db')

    # Edited itself, a mirror says what the next sync does, and the sync makes it the store's again.
    proc = cli('--store', str(inside / 'World'), 'delete', '0', '--no-mirror')
    assert proc.returncode == 0 and 'this store is a mirror' in proc.stderr, proc.stdout + proc.stderr
    assert 0 not in snapshot_numbers(inside / 'World')
    proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(inside))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    same_store(store, inside / 'World')

    # An edit cut short: its record goes with the rows, and goes when the store's does.
    record = store / 'private' / 'unfinished-edit.json'
    record.write_text(json.dumps({'command': 'remove', 'snapshots': [3], 'paths': ['no/such/file'], 'compact': False}))
    assert cli('mod-mirror', '--store-path', str(store), '--mirror', str(inside)).returncode == 0
    assert (inside / 'World' / 'private' / 'unfinished-edit.json').read_bytes() == record.read_bytes()
    proc = cli('--store', str(inside / 'World'), 'list')
    assert 'was cut short' in proc.stderr, proc.stderr
    record.unlink()
    assert cli('mod-mirror', '--store-path', str(store), '--mirror', str(inside)).returncode == 0
    assert not (inside / 'World' / 'private' / 'unfinished-edit.json').exists()


def test_a_folder_that_is_not_this_stores_mirror_is_refused(tmp_path):
    world = tmp_path / 'world'
    world.mkdir()
    write_world(world, 0)
    taken = tmp_path / 'taken'
    (taken / 'MyWorld').mkdir(parents=True)
    (taken / 'MyWorld' / 'notes.txt').write_text('mine')
    proc = backup(tmp_path / 'a' / 'MyWorld', world, [taken])
    assert 'Warning: mirror' in proc.stderr and 'holds other files' in proc.stderr
    assert sorted(p.name for p in (taken / 'MyWorld').iterdir()) == ['notes.txt']
    # A mirror of another store (same name) is not synced into.
    backup(tmp_path / 'b' / 'MyWorld', world, [tmp_path / 'm'])
    proc = backup(tmp_path / 'a' / 'MyWorld', world, [tmp_path / 'm'])
    assert 'mirrors another store' in proc.stderr, proc.stderr
    # Nor a store itself.
    proc = backup(tmp_path / 'c' / 'MyWorld', world, [tmp_path / 'a'])
    assert 'not a mirror' in proc.stderr, proc.stderr


def test_a_damaged_or_cut_short_mirror_is_made_whole_again(tmp_path):
    world, store, mirrors = tmp_path / 'world', tmp_path / 'backups' / 'MyWorld', tmp_path / 'mirrors'
    world.mkdir()
    for step in range(2):
        write_world(world, step)
        backup(store, world, [mirrors])
    mirror = mirrors / 'MyWorld'
    conn = sqlite3.connect(mirror / 'store.db')
    conn.execute('DELETE FROM chunks WHERE rowid IN (SELECT rowid FROM chunks LIMIT 3)')
    conn.execute("UPDATE files SET data = x'00' WHERE rowid = (SELECT min(rowid) FROM files)")
    conn.execute("DELETE FROM store_meta WHERE key = 'mirror_state'")  # as a sync cut short leaves it
    conn.commit()
    conn.close()
    (mirror / 'snapshots').joinpath('stray.json').write_text('{}')
    proc = backup(store, world, [mirrors])
    same_store(store, mirror)
    assert not (mirror / 'snapshots' / 'stray.json').exists()


def test_a_mirror_backed_up_into_becomes_a_store_of_its_own(tmp_path):
    world, store, mirrors = tmp_path / 'world', tmp_path / 'backups' / 'MyWorld', tmp_path / 'mirrors'
    world.mkdir()
    write_world(world, 0)
    backup(store, world, [mirrors])
    mirror = mirrors / 'MyWorld'
    write_world(world, 1)
    proc = backup(mirror, world, [])
    assert 'now a store of its own' in proc.stderr, proc.stderr
    proc = backup(store, world, [mirrors])
    assert 'not a mirror' in proc.stderr, proc.stderr
    assert restored(mirror, 1, tmp_path) == restored(store, 1, tmp_path)


def test_mod_mirror_syncs_the_stores_a_mod_names(tmp_path):
    """The mods' background sync (mod-mirror): the world and game folder stores' mirrors, each
    reported in the notification, a failed one too, with exit 0."""
    import json
    world, game = tmp_path / 'game' / 'saves' / 'World', tmp_path / 'game'
    world.mkdir(parents=True)
    write_world(world, 0)
    (game / 'config').mkdir()
    (game / 'config' / 'a.toml').write_text('a = 1\n')
    store, env = tmp_path / 'backups' / 'World', tmp_path / 'backups' / '_gamefolders' / 'pack'
    backup(store, world, [], '--game-folder', str(game), '--game-folder-name', 'pack')
    blocked = tmp_path / 'file'
    blocked.write_text('not a folder')
    notify = tmp_path / 'notify.json'
    proc = cli('mod-mirror', '--store-path', str(store), '--game-folder-store-path', str(env),
               '--mirror', str(tmp_path / 'mirrors'), '--mirror', str(blocked / 'm'), '--notify-failure-path', str(notify))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    result = json.loads(notify.read_text())
    assert [m['ok'] for m in result['mirrors']] == [True, True, False, False], result
    same_store(store, tmp_path / 'mirrors' / 'World')
    same_store(env, tmp_path / 'mirrors' / '_gamefolders' / 'pack')


def test_a_mirror_keeps_space_free_on_its_drive(tmp_path):
    """Too little room for a new mirror: none is started. Too little for what a backup added:
    the mirror keeps what it has, and catches up once there is room. One already up to date is
    not refused, and what an edit erased goes from the mirror however full its drive is."""
    import json
    world, store, mirror = tmp_path / 'World', tmp_path / 'backups' / 'World', tmp_path / 'mirrors' / 'World'
    write_world(world, 0)
    backup(store, world, [])
    notify = tmp_path / 'notify.json'

    def sync(keep):
        proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirror.parent), '--keep-free', keep,
                   '--notify-failure-path', str(notify))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        [m] = json.loads(notify.read_text())['mirrors']
        return m

    refused = sync('1000000TB')
    assert not refused['ok'] and 'the mirror takes' in refused['message'] and 'mirrors keep at least' in refused['message'], refused
    assert not mirror.exists()
    assert sync('0')['ok']
    assert sync('1000000TB')['ok'], 'nothing to copy'
    write_world(world, 1)
    backup(store, world, [])
    refused = sync('1000000TB')
    assert not refused['ok'] and 'mirrors keep at least' in refused['message'], refused
    assert 'brings the mirror up to date' in refused['message']
    assert snapshot_numbers(mirror) == [0]
    proc = cli('--store', str(mirror), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    # --keep-free given to backup is for its mirrors too (0: none).
    backup(store, world, [mirror.parent], '--no-game-folder', '--keep-free', '0')
    same_store(store, mirror)
    # An edit's sync keeps none.
    proc = cli('--store', str(store), 'delete', '1', '--mirror', str(mirror.parent))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert snapshot_numbers(mirror) == [0, 2]


def test_mod_mirror_checks_each_mirror(tmp_path):
    """mod-mirror --check-every N: each sync checks an Nth of the mirror (here all of it at
    once: WHOLE), a new mirror's first sync too. A damaged mirror (a stored chunk's bytes
    changed in the mirror alone) is reported as damaged by the check that reaches it, with
    the store's copy found sound; the next sync then compares it whole, copies the store's
    rows over the damage and checks what was damaged again: sound. The logs, which record no
    hash, are compared byte for byte as a pass starts: a failed run's status file that no
    longer reads in the mirror is copied again; one that differs while both read is reported
    and left on both sides, as nothing says which is sound. The store is not touched."""
    import json
    import os
    world = tmp_path / 'World'
    write_world(world, 0)
    store, mirrors = tmp_path / 'backups' / 'World', tmp_path / 'mirrors'
    backup(store, world, [])
    failed = store / 'private' / 'logs' / 'notify' / 'dragonbackup_notify_1.json'
    failed.parent.mkdir(parents=True, exist_ok=True)
    failed.write_text('{"status": "backup_failed", "message": "disk full"}')
    other = failed.with_name('dragonbackup_notify_2.json')
    other.write_text('{"status": "restore_failed", "message": "no room"}')
    notify = tmp_path / 'notify.json'

    def mod_mirror():
        proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirrors), *WHOLE,
                   '--notify-failure-path', str(notify))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        [m] = json.loads(notify.read_text())['mirrors']
        assert m['ok'], m
        return m

    first = mod_mirror()
    assert first.get('verified') is True and 'damaged' not in first and 'pass through the whole mirror ended' in first['checked'], first
    mirror_db = mirrors / 'World' / 'store.db'
    conn = sqlite3.connect(mirror_db)
    try:
        row = conn.execute('SELECT rowid, length(data) FROM chunks WHERE length(data) > 64 LIMIT 1').fetchone()
        assert row, 'no stored chunk to damage'
        conn.execute('UPDATE chunks SET data = randomblob(?) WHERE rowid = ?', row[::-1])
        copy = mirrors / 'World' / 'private' / 'logs' / 'notify' / failed.name
        st = copy.stat()
        copy.write_text('{"status": "backup_failed", "message": "disk fall"}')  # same size and time, other bytes
        os.utime(copy, ns=(st.st_atime_ns, st.st_mtime_ns))
        broken = copy.with_name(other.name)
        st = broken.stat()
        broken.write_text('{"status": "restore_failed", "message": "no room"]')  # same size and time, no longer JSON
        os.utime(broken, ns=(st.st_atime_ns, st.st_mtime_ns))
        conn.commit()
    finally:
        conn.close()
    third = mod_mirror()
    assert third.get('verified') is False and "the store's copy is undamaged" in third.get('damaged', ''), third
    assert 'notify/dragonbackup_notify_2.json: damaged in the mirror, replaced by the store\'s' in third.get('files', ''), third
    assert broken.read_bytes() == other.read_bytes()
    assert 'notify/dragonbackup_notify_1.json: differs from the store\'s, and both read cleanly: left as it is on both sides' \
        in third.get('files', ''), third
    assert b'disk fall' in copy.read_bytes() and b'disk full' in failed.read_bytes()
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    repair = mod_mirror()
    assert 'compared whole' in repair['message'], repair
    assert 'damaged' not in repair, repair  # checked again: sound
    assert cli('--store', str(mirrors / 'World'), 'verify', 'all', '--deep').returncode == 0
    same_store(store, mirrors / 'World')


def test_the_mirror_check_goes_through_the_mirror_a_part_at_a_time(tmp_path):
    """With a thousandth of the mirror per sync (so one region file or file: a store's
    database has pages of 64 KiB, more than this one's data), a pass through the mirror takes
    several syncs, each saying what it checked, and ends verified. Data a backup adds after
    that is checked by the next pass: a new chunk version damaged in the mirror alone is found
    within one pass, and the sync after repairs it."""
    import json
    world = tmp_path / 'World'
    write_world(world, 0)
    store, mirrors = tmp_path / 'backups' / 'World', tmp_path / 'mirrors'
    mirror = mirrors / 'World'
    backup(store, world, [])
    notify = tmp_path / 'notify.json'

    def mod_mirror():
        proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirrors), '--check-every', '1000',
                   '--notify-failure-path', str(notify))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        [m] = json.loads(notify.read_text())['mirrors']
        assert m['ok'], m
        return m

    syncs = [mod_mirror()]
    while 'verified' not in syncs[-1]:
        assert len(syncs) < 20, syncs
        syncs.append(mod_mirror())
    assert syncs[-1]['verified'] is True and len(syncs) >= 2, syncs
    assert all(s.get('checked') for s in syncs), syncs
    per_pass = len(syncs)

    write_world(world, 1)
    backup(store, world, [])
    mod_mirror()  # copies the new rows (and starts the next pass)
    conn = sqlite3.connect(mirror / 'store.db')
    try:
        rowid, size = conn.execute('SELECT rowid, length(data) FROM chunks ORDER BY rowid DESC LIMIT 1').fetchone()
        conn.execute('UPDATE chunks SET data = randomblob(?) WHERE rowid = ?', (size, rowid))
        conn.commit()
    finally:
        conn.close()
    for _ in range(per_pass + 2):
        found = mod_mirror()
        if 'damaged' in found:
            break
    assert "the store's copy is undamaged" in found.get('damaged', ''), found
    repair = mod_mirror()
    assert 'compared whole' in repair['message'] and 'damaged' not in repair, repair
    assert cli('--store', str(mirror), 'verify', 'all', '--deep').returncode == 0
    same_store(store, mirror)


def test_the_mirror_check_finds_versions_missing_from_the_mirror(tmp_path):
    """Rows the mirror lacks fail no hash (nothing is there to rebuild): the check compares
    each region file's and file's index with the store's and reports a version the store
    holds that the mirror is missing, or records otherwise; the next sync compares the mirror
    whole and copies it back, and the check after finds nothing."""
    import json
    world = tmp_path / 'World'
    write_world(world, 0)
    store, mirrors = tmp_path / 'backups' / 'World', tmp_path / 'mirrors'
    mirror = mirrors / 'World'
    backup(store, world, [])
    notify = tmp_path / 'notify.json'

    def mod_mirror():
        proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirrors), *WHOLE,
                   '--notify-failure-path', str(notify))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        [m] = json.loads(notify.read_text())['mirrors']
        assert m['ok'], m
        return m

    assert mod_mirror().get('verified') is True
    conn = sqlite3.connect(mirror / 'store.db')
    try:
        # A full version no diff is based on: nothing else fails with it.
        conn.execute('DELETE FROM chunks WHERE rowid = (SELECT max(rowid) FROM chunks)')
        conn.commit()
    finally:
        conn.close()
    found = mod_mirror()
    damaged = found.get('damaged', '')
    assert found.get('verified') is False and damaged.startswith('1 stored version damaged or missing (chunk '), found
    assert 'missing (the store has it)' in damaged and "the store's copy is undamaged" in damaged, found
    repair = mod_mirror()
    assert 'compared whole' in repair['message'] and 'damaged' not in repair and repair.get('verified') is True, repair
    assert cli('--store', str(mirror), 'verify', 'all', '--deep').returncode == 0
    same_store(store, mirror)


def test_damage_in_the_store_is_never_copied_over_a_sound_mirror(tmp_path):
    """The store damaged and its mirror sound: a whole comparison (here forced by clearing the
    mirror's sync state, as an edit or a failed check does) finds the chunk row changed in
    place, checks the store's by its recorded hash, and keeps the mirror's; the sync reports
    the store damaged, and the mirror still verifies and restores exactly."""
    import json
    world = tmp_path / 'World'
    write_world(world, 0)
    store, mirrors = tmp_path / 'backups' / 'World', tmp_path / 'mirrors'
    backup(store, world, [])
    notify = tmp_path / 'notify.json'

    def mod_mirror():
        proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirrors), '--notify-failure-path', str(notify))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        [m] = json.loads(notify.read_text())['mirrors']
        assert m['ok'], m
        return m

    mod_mirror()
    expected = restored(store, 0, tmp_path)
    conn = sqlite3.connect(store / 'store.db')
    try:
        row = conn.execute('SELECT rowid, length(data) FROM chunks WHERE is_diff = 0 AND blob_hash IS NOT NULL LIMIT 1').fetchone()
        assert row, 'no full chunk version to damage'
        conn.execute('UPDATE chunks SET data = randomblob(?) WHERE rowid = ?', row[::-1])
        conn.commit()
    finally:
        conn.close()
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode != 0
    mirror_db = sqlite3.connect(mirrors / 'World' / 'store.db')
    try:
        mirror_db.execute("DELETE FROM store_meta WHERE key = 'mirror_state'")
        mirror_db.commit()
    finally:
        mirror_db.close()
    result = mod_mirror()
    assert 'fail their recorded hash' in result.get('storeDamaged', '') and 'copied' not in result['message'], result
    assert cli('--store', str(mirrors / 'World'), 'verify', 'all', '--deep').returncode == 0
    assert restored(mirrors / 'World', 0, tmp_path) == expected


def test_the_check_compares_snapshot_files_and_keeps_the_sound_copy(tmp_path):
    """The check compares, as each pass starts, each snapshot file the mirror and the store both have (same
    size and time) byte for byte: a mirror's payload that no longer reads (its gzip CRC) is
    replaced by the store's; a store's that no longer reads is replaced by the mirror's; two manifests that both read but differ are reported and left alone."""
    import json
    import os
    world = tmp_path / 'World'
    write_world(world, 0)
    store, mirrors = tmp_path / 'backups' / 'World', tmp_path / 'mirrors'
    backup(store, world, [])
    notify = tmp_path / 'notify.json'
    mirror = mirrors / 'World'

    def check():
        proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirrors), *WHOLE,
                   '--notify-failure-path', str(notify))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        [m] = json.loads(notify.read_text())['mirrors']
        return m

    def damage(path, at, new=None):
        """One byte changed (or the file rewritten as new), its size and time kept."""
        st = path.stat()
        data = bytearray(path.read_bytes()) if new is None else bytearray(new)
        if new is None:
            data[at] ^= 0xFF
        assert len(data) == st.st_size
        path.write_bytes(bytes(data))
        os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns))

    check()
    [payload] = (store / 'snapshots' / 'payloads').glob('*.gz')
    mirror_payload = mirror / 'snapshots' / 'payloads' / payload.name
    good = payload.read_bytes()

    damage(mirror_payload, len(good) - 6)  # in the CRC: the mirror's no longer reads
    m = check()
    assert 'replaced by the store' in m.get('files', ''), m
    assert mirror_payload.read_bytes() == good

    damage(payload, len(good) - 6)  # now the store's
    m = check()
    assert 'damaged in the store, replaced by the mirror' in m.get('files', ''), m
    assert mirror_payload.read_bytes() == good and payload.read_bytes() == good

    [manifest] = (store / 'snapshots').glob('*.json')
    text = manifest.read_text()
    assert '"World"' in text
    damage(mirror / 'snapshots' / manifest.name, 0, text.replace('"World"', '"Worle"', 1).encode())
    m = check()
    assert 'both read' in m.get('files', ''), m
    assert '"Worle"' in (mirror / 'snapshots' / manifest.name).read_text() and manifest.read_text() == text


def test_the_folder_of_game_folder_stores_is_renamed_from_its_name_before(tmp_path):
    """_environments, in test builds before 2026-12-31: in the backup folder and in a mirror; links in older snapshots still lead there."""
    world, game = tmp_path / 'game' / 'saves' / 'World', tmp_path / 'game'
    world.mkdir(parents=True)
    (world / 'region').mkdir()
    write_world(world, 0)
    (game / 'mods').mkdir()
    (game / 'mods' / 'a.jar').write_bytes(b'jar')
    backups, mirrors = tmp_path / 'backups', tmp_path / 'mirrors'
    extra = ('--game-folder', str(game), '--game-folder-name', 'pack')
    backup(backups / 'World', world, [mirrors], *extra)
    for folder in (backups, mirrors):
        (folder / '_gamefolders').rename(folder / '_environments')
        for path in (*(folder / 'World').rglob('*_0.json'), *(folder / '_environments').rglob('*_0.json')):
            path.write_text(path.read_text().replace('_gamefolders', '_environments'))
    (game / 'mods' / 'a.jar').write_bytes(b'changed')
    backup(backups / 'World', world, [mirrors], *extra)
    for folder in (backups, mirrors):
        assert not (folder / '_environments').exists()
        assert len(list((folder / '_gamefolders' / 'pack' / 'snapshots').glob('*.json'))) == 2
    for version, jar in ((0, b'jar'), (1, b'changed')):
        out = tmp_path / f'out-{version}'
        proc = cli('--store', str(backups / 'World'), 'restore', str(version), str(out), '--restore-game-folder', '--confirm',
                   '--game-folder-output', str(tmp_path / f'game-{version}'))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (tmp_path / f'game-{version}' / 'mods' / 'a.jar').read_bytes() == jar
