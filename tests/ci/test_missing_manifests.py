"""A snapshot whose manifest is missing from snapshots/ (lost, deleted by hand, left behind
when the store was copied) still has its rows in store.db, which records the snapshots it
holds: every command warns, the editing commands refuse to erase what only it names, the
next backup leaves its rows and its number alone, a mirror keeps its files, and recover
--missing-snapshots rebuilds it (exact from its payload if that is still there, else a
partial snapshot from its rows); delete N gives it up."""
import json
import shutil
import sqlite3
import tempfile
from pathlib import Path

import pytest

from conftest import cli, manifest

from compare_worlds import compare
from test_store_editing import backed_up, row_counts


def lose(store, version, payload=False):
    """Moves snapshot version's manifest (and with payload its payload) out of the store."""
    aside = store.parent / f'aside-{version}'
    aside.mkdir()
    lost = list((store / 'snapshots').glob(f'*_{version}.json'))
    if payload:
        lost += list((store / 'snapshots' / 'payloads').glob(f'*_{version}.*payload.json.gz'))
    assert lost
    for p in lost:
        shutil.move(str(p), str(aside / p.name))
    return aside


def rows_at(store, version):
    conn = sqlite3.connect(store / 'store.db')
    try:
        return sum(conn.execute(f'SELECT count(*) FROM {t} WHERE version = ?', (version,)).fetchone()[0] for t in ('chunks', 'files'))
    finally:
        conn.close()


def versions(store):
    return sorted(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*_*.json'))


def restored(store, tmp_path, index, *args):
    out = Path(tempfile.mkdtemp(dir=tmp_path)) / 'restored'
    return cli('--store', str(store), 'restore', str(index), str(out), *args), out


def test_a_lost_manifest_keeps_its_snapshots_data(tmp_path):
    store, copies = backed_up(tmp_path, steps=4)
    mirrors = tmp_path / 'mirrors'
    assert cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirrors)).returncode == 0
    mirror = mirrors / store.name
    before, at3 = row_counts(store), rows_at(store, 3)
    assert at3 > 0
    lose(store, 3)

    proc = cli('--store', str(store), 'list')
    assert proc.returncode == 0 and 'Snapshot(s) [3] of this store are missing' in proc.stderr, proc.stderr
    for args in (['delete', '1'], ['remove', '--path', 'notes.txt'], ['rewrite', 'Alex', 'Bob'],
                 ['move-private', '--path', 'notes.txt'], ['apply-private-rules', '--private', 'notes.txt']):
        proc = cli('--store', str(store), *args)
        assert proc.returncode != 0 and 'Nothing was changed' in proc.stderr, (args, proc.stdout + proc.stderr)
    assert row_counts(store) == before

    # The next backup says so, leaves its rows, and takes the number after it.
    proc = cli('--store', str(store), 'backup', str(tmp_path / 'world'), '--no-game-folder',
               '--policy-file', str(tmp_path / 'public.txt'))
    assert proc.returncode == 0 and 'are missing' in proc.stdout + proc.stderr, proc.stdout + proc.stderr
    assert rows_at(store, 3) == at3
    assert versions(store) == [0, 1, 2, 4]

    # The mirror keeps its copy of the lost manifest, and says why.
    proc = cli('mod-mirror', '--store-path', str(store), '--mirror', str(mirrors))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert list((mirror / 'snapshots').glob('*_3.json')) and list((mirror / 'snapshots').glob('*_4.json'))

    # Rebuilt around its payload, which is still there: exact.
    proc = cli('--store', str(store), 'recover', '--missing-snapshots')
    assert proc.returncode == 0 and 'Snapshot 3: manifest rebuilt around its payload' in proc.stdout, proc.stdout + proc.stderr
    assert 'missing' not in cli('--store', str(store), 'list').stderr
    assert manifest(store, 3)['metadata']['rebuilt']['from'] == 'payload'
    proc, out = restored(store, tmp_path, 3)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    problems, summary = compare(copies[3], out, exact=True)
    assert not problems, f'{summary}: {problems[:3]}'

    # Lost with its payload: rebuilt from its rows, a partial snapshot.
    lose(store, 2, payload=True)
    proc = cli('--store', str(store), 'recover', '--missing-snapshots')
    assert proc.returncode == 0 and 'Snapshot 2: its payload is gone too' in proc.stdout, proc.stdout + proc.stderr
    assert manifest(store, 2)['name'] == 'Partial: manifest lost'
    proc, out = restored(store, tmp_path, 2)
    assert proc.returncode != 0 and 'is partial' in proc.stderr, proc.stderr
    proc, out = restored(store, tmp_path, 2, '--allow-partial')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    # What changed in it was stored under its number: as it was.
    for rel in ('level.dat', 'logs/latest.log', 'region/r.0.0.mca'):
        assert (out / rel).read_bytes() == (copies[2] / rel).read_bytes(), rel
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0


def test_a_lost_snapshot_is_given_up_by_deleting_it_by_number(tmp_path):
    store, copies = backed_up(tmp_path, steps=3)
    clean = tmp_path / 'clean'
    shutil.copytree(store, clean)
    assert cli('--store', str(clean), 'delete', '1').returncode == 0
    lose(store, 1, payload=True)
    proc = cli('--store', str(store), 'delete', '1', '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert json.loads(proc.stdout)['missing_given_up'] == [1]
    assert row_counts(store) == row_counts(clean)
    assert 'missing' not in cli('--store', str(store), 'list').stderr
    for index in (0, 2):
        proc, out = restored(store, tmp_path, index)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(copies[index], out, exact=True)
        assert not problems, f'snapshot {index}: {summary}'
    # Edits run again.
    assert cli('--store', str(store), 'remove', '--path', 'notes.txt').returncode == 0


@pytest.mark.parametrize('command', [
    ('remove', '--path', 'level.dat'),
    ('rewrite', 'no such text', 'x'),
    ('move-private', '--path', 'level.dat'),
    ('delete', '0'),
    ('backup',),
])
def test_a_delete_cut_short_is_finished_though_its_snapshot_is_still_held(tmp_path, command):
    """After a power cut the store could still say it holds a snapshot whose files a delete had
    deleted: every edit but that delete refused to run, and backups did not finish it."""
    store, copies = backed_up(tmp_path, steps=4)
    at1 = rows_at(store, 1)
    assert at1 > 0
    lose(store, 1)
    (store / 'private').mkdir(exist_ok=True)
    (store / 'private' / 'unfinished-edit.json').write_text(json.dumps(
        {'command': 'delete', 'snapshots': [1], 'compact': True, 'force': False, 'started': '2026-12-30T15:04:52Z'}))
    assert 'are missing' not in cli('--store', str(store), 'list').stderr
    args = (*command, str(copies[-1]), '--no-game-folder') if command == ('backup',) else command
    proc = cli('--store', str(store), *args)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not (store / 'private' / 'unfinished-edit.json').exists()
    assert 'missing' not in cli('--store', str(store), 'list').stderr
    assert 1 not in versions(store) and rows_at(store, 1) < at1
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
