"""Damage in the store itself (a failing disk): the rolling check after a backup finds it
(mod-mirror --check-store-every), and the next backup repairs what the world has still and
stores nothing against the rest, so it and those after it restore exactly."""
import contextlib
import json
import os
import shutil
import sqlite3
import subprocess
import time

import pytest
from conftest import CORPUS, cli, corpus_versions
from java_cli import java_command
from test_end_to_end import write_world
from test_jar_storage import jar, noise, text

from compare_worlds import compare
from mcdata.region import RegionFileWriter

VERSION = corpus_versions()[-1]
LARGE = noise(6, 1 << 20) + bytes(64 << 20)  # LargeFiles.THRESHOLD and more


def private(store):
    return store / 'private' / 'store'


def flip(store, table, where='1', column='data'):
    """Changes a byte in the middle of each row's data, as a disk would: nothing in SQLite notices."""
    with contextlib.closing(sqlite3.connect(store / 'store.db')) as conn, conn:
        rows = conn.execute(f'SELECT rowid, {column} FROM {table} WHERE {where}').fetchall()
        assert rows, f'nothing to damage in {table} where {where}'
        for rowid, data in rows:
            middle = len(data) // 2
            conn.execute(f'UPDATE {table} SET {column} = ? WHERE rowid = ?', (data[:middle] + bytes([data[middle] ^ 1]) + data[middle + 1:], rowid))
    return len(rows)


def query(store, sql):
    with contextlib.closing(sqlite3.connect(store / 'store.db')) as conn:
        return conn.execute(sql).fetchall()


def check(tmp_path, store, every=1):
    out = tmp_path / 'checked.json'
    proc = cli('mod-mirror', '--store-path', str(store), '--check-store-every', str(every), '--notify-failure-path', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    (result,) = json.loads(out.read_text())['stores']
    assert 'failed' not in result, result
    return result


def backup(store, world):
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return proc.stdout + proc.stderr


def restores_exactly(tmp_path, store, world, version='latest'):
    out = tmp_path / 'restored'
    proc = cli('--store', str(store), 'restore', version, str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    problems, summary = compare(world, out, exact=True)
    assert not problems, f'{summary}: {problems[:5]}'
    shutil.rmtree(out)


def damaged(store):
    return [v for s in (store, private(store)) if (s / 'store.db').is_file()
            for (row,) in query(s, "SELECT value FROM store_meta WHERE key = 'damaged_versions'") for v in json.loads(row)['versions']]


def make(world):
    write_world(world, VERSION, 'a')
    (world / 'mods').mkdir()
    (world / 'mods' / 'one.jar').write_bytes(jar({'a.png': noise(1, 9000), 'b.txt': text(2, 9000)}))
    (world / 'mods' / 'two.jar').write_bytes(jar({'c.txt': text(3, 9000)}))
    (world / 'data').mkdir()
    (world / 'data' / 'big.bin').write_bytes(noise(4, 30_000))
    (world / 'data' / 'same.bin').write_bytes(noise(4, 30_000))
    (world / 'data' / 'large.bin').write_bytes(LARGE)  # stored in parts
    (world / 'notes.txt').write_bytes(text(5, 9000))
    (world / 'playerdata').mkdir(exist_ok=True)
    (world / 'playerdata' / '00000000-0000-0000-0000-000000000001.dat').write_bytes(noise(7, 5000))


@pytest.mark.parametrize('table', ['chunks', 'files', 'jars', 'file_parts', 'jar_groups', 'private'])
def test_everything_damaged_is_repaired_from_the_world(tmp_path, table):
    world, store = tmp_path / 'world', tmp_path / 'store'
    make(world)
    backup(store, world)
    assert 'damaged' not in check(tmp_path, store)
    if table == 'jars':  # what a jar is put together from again, not its content
        flip(store, 'files', "path LIKE '%.jar'")
    elif table == 'private':
        flip(private(store), 'files', 'length(data) > 20')
    else:
        flip(store, table, 'length(data) > 20 AND encoding < 2' if table == 'files' else 'length(data) > 20')
    backup(store, world)
    assert cli('--store', str(store), 'restore', 'latest', str(tmp_path / 'bad')).returncode != 0, 'the damage is in the new backup too'

    result = check(tmp_path, store)
    assert result['damaged'] > 0 and result['example']
    assert damaged(store)
    assert 'damaged' not in check(tmp_path, store), 'told already'

    said = backup(store, world)
    assert 'Damage in the store' in said
    restores_exactly(tmp_path, store, world)
    assert not damaged(store)  # the backups before are whole again as well
    restores_exactly(tmp_path, store, world, '0')
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    assert 'Damage in the store' not in backup(store, world)
    restores_exactly(tmp_path, store, world)
    assert 'damaged' not in check(tmp_path, store)


def test_a_chunk_changed_since_is_stored_whole_once_and_built_on_from_there(tmp_path):
    """The world no longer has the damaged bytes: the chunk's versions built on them are lost, but
    nothing stored from now on leads back to them."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    pairs = sorted((CORPUS / '26.3' / 'pairs').glob('*.a.bin'))  # they change more than their times
    region = world / 'region' / 'r.0.0.mca'
    region.parent.mkdir(parents=True)

    def play(side):
        writer = RegionFileWriter(region)
        for i, path in enumerate(pairs[:8]):
            blob = (path if side == 'a' else path.with_name(path.name.replace('.a.bin', '.b.bin'))).read_bytes()
            writer.add_chunk(i, 0, blob, timestamp=1700000000)
        writer.finalize()

    play('a')
    backup(store, world)
    play('b')
    backup(store, world)
    diffs = query(store, 'SELECT cx FROM chunks WHERE version = 1 AND is_diff = 1')
    assert diffs, 'no chunk of these was stored as a change'
    cx = diffs[0][0]
    flip(store, 'chunks', f'cx = {cx} AND version = 0')
    assert check(tmp_path, store)['damaged'] == 2, 'the version damaged, and the one built on it'
    assert 'stored again whole' in backup(store, world)
    assert query(store, 'SELECT cx, is_diff FROM chunks WHERE version = 2') == [(cx, 0)], 'only this chunk, whole'
    restores_exactly(tmp_path, store, world)
    assert len(damaged(store)) == 2, 'only the backups before use them'

    play('a')  # as the damaged version was: repaired now
    said = backup(store, world)
    restores_exactly(tmp_path, store, world)
    base = query(store, f'SELECT is_diff FROM chunks WHERE version = 3 AND cx = {cx}')
    assert base in ([(1,)], [(0,)]), said
    play('b')
    backup(store, world)
    restores_exactly(tmp_path, store, world)
    assert cli('--store', str(store), 'verify', '4', '--deep').returncode == 0
    assert cli('--store', str(store), 'verify', '1', '--deep').returncode != 0, 'the check is not fooled'


def test_the_check_goes_through_the_store_in_parts(tmp_path):
    """Damage is found within one round, wherever it is, and each part is a share of the store."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    make(world)
    for i in range(40):
        (world / 'data' / f'noise-{i}.bin').write_bytes(noise(100 + i, 100_000))
    backup(store, world)
    keys = query(store, 'SELECT count(*) FROM regions')[0][0] + query(store, 'SELECT count(DISTINCT path) FROM files')[0][0]
    checked = []
    for _ in range(keys + 1):
        checked.append(check(tmp_path, store, 6)['checked'])
        if 'the last of the store' in checked[-1]:
            break
    assert 'the last of the store' in checked[-1] and 2 <= len(checked) <= 7, checked
    flip(store, 'chunks', 'rowid = (SELECT max(rowid) FROM chunks)')
    found = [r for r in (check(tmp_path, store, 6) for _ in range(len(checked))) if 'damaged' in r]
    assert len(found) == 1 and found[0]['damaged'] == 1


def test_the_mods_next_copy_takes_every_file(tmp_path):
    """The copy index is gone and the next backup reads everything: the files to repair from are all in the copy."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    make(world)
    copy = tmp_path / 'copy'
    shutil.copytree(world, copy)
    proc = cli('mod-backup', '--world-path', str(world), '--store-path', str(store), '--restore-path', str(copy), '--validate')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (store / 'private' / 'copy-index.json').is_file()
    flip(store, 'chunks', 'rowid = (SELECT min(rowid) FROM chunks)')
    assert check(tmp_path, store)['damaged'] == 1
    assert not (store / 'private' / 'copy-index.json').exists()
    assert query(store, "SELECT value FROM store_meta WHERE key = 'read_all_next'") == [('1',)]


@pytest.mark.skipif(os.name == 'nt', reason='the lock is taken with fcntl')
def test_a_check_cut_short_is_done_again_and_finds_the_damage(tmp_path):
    """Killed (the computer turned off) between finding damage and listing it: the next check
    takes the same part again, not the one after it."""
    import fcntl
    world, store = tmp_path / 'world', tmp_path / 'store'
    make(world)
    backup(store, world)
    flip(store, 'chunks', 'rowid = (SELECT min(rowid) FROM chunks)')
    with open(store / 'write.lock', 'a+b') as lock:
        fcntl.lockf(lock, fcntl.LOCK_EX)  # everything is checked, then the check waits to list what it found
        proc = subprocess.Popen([*java_command(), 'mod-mirror', '--store-path', str(store), '--check-store-every', '1'],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 60
            while not any(': checked ' in p.read_text() for p in (store / 'private' / 'logs').glob('*.log')):
                assert proc.poll() is None and time.monotonic() < deadline, 'the check did not get that far'
                time.sleep(0.1)
            time.sleep(1.5)
            assert proc.poll() is None, 'it did not wait for the lock'
        finally:
            proc.kill()
            proc.wait()
        fcntl.lockf(lock, fcntl.LOCK_UN)
    assert not (store / 'private' / 'store-check.json').exists() and not damaged(store)
    assert check(tmp_path, store)['damaged'] == 1
    assert (store / 'private' / 'store-check.json').exists()


def test_damage_a_mirror_finds_in_the_store_is_looked_into_at_once(tmp_path):
    """The mirror's sync met it, not this time's part of the store: everything is checked now."""
    world, store, mirrors = tmp_path / 'world', tmp_path / 'store', tmp_path / 'mirrors'
    make(world)
    backup(store, world)

    def sync(every):
        out = tmp_path / 'synced.json'
        proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirrors), '--check-store-every', str(every),
                   '--notify-failure-path', str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return json.loads(out.read_text())

    assert 'damaged' not in sync(1)['stores'][0]
    flip(store, 'files', "path = 'notes.txt'")
    with contextlib.closing(sqlite3.connect(store / 'store.db')) as conn, conn:  # as after an edit: every row is compared
        conn.execute("INSERT OR REPLACE INTO store_meta (key, value) VALUES ('change_mark', 'another')")
    result = sync(1000)
    assert 'storeDamaged' in result['mirrors'][0], result
    assert result['stores'][0]['damaged'] == 1
    backup(store, world)
    restores_exactly(tmp_path, store, world)
