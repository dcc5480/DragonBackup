"""Backups that hold only the files changed since an earlier one (some backup mods' incremental
and differential zips) are imported joined to the snapshot before them, as partial snapshots:
by how the files are named and laid out, by --incremental, or by what they hold."""
import json
import os
import shutil
import zipfile
from pathlib import Path

import pytest
from conftest import cli, corpus_versions, manifest

from storeinfo import metadata
from test_import_command import _set_last_played
from test_partial_imports import chunk, world

T0 = 1_700_000_000_000
HOUR = 3_600_000


def changed_world(tmp_path):
    """Four states of a world. In each later one the game changed level.dat, r.1.0.mca and one
    file; the other region files, icon.png and data/ are as they were."""
    states = [world(tmp_path / 'w0' / 'world', 'a', T0)]
    region = states[0] / 'region'
    shutil.copy(region / 'r.1.0.mca', region / 'r.5.5.mca')  # nobody goes there
    shutil.copy(region / 'r.1.0.mca', region / 'r.6.5.mca')
    changed = []
    for i in (1, 2, 3):
        w = tmp_path / f'w{i}' / 'world'
        shutil.copytree(states[-1], w)
        data = bytearray((w / 'region' / 'r.1.0.mca').read_bytes())
        for c in range(1024):  # every chunk saved again: new times
            if data[c * 4:c * 4 + 4] != b'\0\0\0\0':
                data[4096 + c * 4:4100 + c * 4] = (1_700_000_000 + i).to_bytes(4, 'big')
        (w / 'region' / 'r.1.0.mca').write_bytes(data)
        (w / 'data' / f'new{i}.txt').write_text(f'made in {i}')
        _set_last_played(w, T0 + i * HOUR)
        states.append(w)
        changed.append(['level.dat', 'region/r.1.0.mca', f'data/new{i}.txt'])
    return states, changed


def zip_of(source, dest, names=None, prefix='world/', backslashes=False):
    dest.parent.mkdir(parents=True, exist_ok=True)
    names = names if names is not None else sorted(p.relative_to(source).as_posix() for p in source.rglob('*') if p.is_file())
    with zipfile.ZipFile(dest, 'w', zipfile.ZIP_DEFLATED) as z:
        for n in names:
            entry = zipfile.ZipInfo((prefix + n).replace('/', '\\') if backslashes else prefix + n, (2023, 11, 14, 12, 0, 0))
            if backslashes:  # as Java writes a name it is given (Python would turn it round)
                entry.filename = (prefix + n).replace('/', '\\')
            z.writestr(entry, (source / n).read_bytes())
    return dest


def run_import(store, *sources, fails=False):
    proc = cli('--store', str(store), 'import', *map(str, sources), '--restore-check')
    assert (proc.returncode != 0) == fails, proc.stdout + proc.stderr
    return proc.stderr


def check_joined(tmp_path, store, version, state, before):
    """The snapshot is partial, and restores the world as it was then."""
    m = manifest(store, version)
    assert m['name'] == 'Partial: incremental backup', m['name']
    info = metadata(store, version)['partial']
    assert info['reason'] == 'incremental backup' and info['listed_as_before_from'] == before, info
    out = tmp_path / f'restored{version}'
    proc = cli('--store', str(store), 'restore', str(version), str(out))
    assert proc.returncode == 1 and 'only the files that changed' in proc.stderr and not out.exists(), proc.stderr
    assert cli('--store', str(store), 'restore', str(version), str(out), '--allow-partial').returncode == 0
    for p in state.rglob('*'):
        if p.is_file() and p.suffix != '.mca':
            assert (out / p.relative_to(state)).read_bytes() == p.read_bytes(), p.name
    for p in (state / 'region').glob('*.mca'):
        for x, z in [(0, 0), (1, 0), (0, 1)]:
            assert chunk(out / 'region' / p.name, x, z) == chunk(p, x, z), (p.name, x, z)


def test_a_chain_listed_in_metadata_json(tmp_path):
    states, changed = changed_world(tmp_path)
    folder = tmp_path / 'backups' / 'world' / '2023-11-14_12-00-00'
    full = zip_of(states[0], folder / 'full.zip')
    children = [zip_of(states[i], folder / f'child-000{i}.zip', changed[i - 1]) for i in (1, 2, 3)]
    (folder / 'metadata.json').write_text(json.dumps({
        'backupType': 'INCREMENTAL', 'fullBackup': 'full.zip', 'children': [c.name for c in children], 'format': 'ZIP'}))
    store = tmp_path / 'store'
    err = run_import(store, full, *children)
    assert err.count('metadata.json beside it says so') == 3 and 'builds on' not in err, err
    assert 'partial' not in metadata(store, 0)
    for i in (1, 2, 3):
        check_joined(tmp_path, store, i, states[i], i - 1)
    held = json.loads((store / 'private' / 'logs' / 'partial-snapshot-2.json').read_text())
    assert held['read_whole'] == sorted(changed[1]) and held['archive'] == 'child-0002.zip'

    # One of the chain not there: said, as what changed only in it is as before.
    store = tmp_path / 'store2'
    err = run_import(store, full, children[0], children[2])
    assert '1 backup(s) it builds on are not imported' in err and 'child-0002.zip' in err, err


@pytest.mark.parametrize('kind', ['incremental', 'differential'])
def test_names_ending_in_partial(tmp_path, kind):
    states, changed = changed_world(tmp_path)
    folder = tmp_path / 'backups' / 'world' / kind
    full = zip_of(states[0], folder / 'backup_2023-11-14_12-00-00-full.zip', prefix='', backslashes=True)
    parts = []
    for i in (1, 2):
        names = changed[i - 1] if kind == 'incremental' else sorted({n for c in changed[:i] for n in c})
        parts.append(zip_of(states[i], folder / f'backup_2023-11-14_1{i + 2}-00-00-partial.zip', names, prefix='', backslashes=True))
    store = tmp_path / 'store'
    err = run_import(store, full, *parts)
    assert err.count('its name says so') == 2, err
    for i in (1, 2):
        check_joined(tmp_path, store, i, states[i], i - 1)
    # Without the one before: an incremental backup needs it, a differential one does not.
    err = run_import(tmp_path / 'store2', full, parts[1])
    assert ('builds on are not imported' in err) == (kind == 'incremental'), err


def test_told_by_what_it_holds(tmp_path):
    """Nothing but its contents tells: the names are as those of full backups."""
    states, changed = changed_world(tmp_path)
    zips = [zip_of(states[0], tmp_path / 'z' / 'world_1.zip')]
    zips += [zip_of(states[i], tmp_path / 'z' / f'world_{i + 1}.zip', changed[i - 1]) for i in (1, 2)]
    zips.append(zip_of(states[3], tmp_path / 'z' / 'world_4.zip'))
    store = tmp_path / 'store'
    err = run_import(store, *zips)
    assert err.count('region files of snapshot 0 are not in it') == 2 and err.count('--no-incremental imports it as a whole world') == 2, err
    for i in (1, 2):
        check_joined(tmp_path, store, i, states[i], i - 1)
    assert 'partial' not in metadata(store, 3), 'a full backup after them is one'
    whole = tmp_path / 'whole'
    assert cli('--store', str(store), 'restore', '3', str(whole)).returncode == 0
    assert (whole / 'icon.png').exists() and (whole / 'data' / 'new1.txt').exists()

    # --no-incremental takes them as they are.
    store = tmp_path / 'store2'
    proc = cli('--store', str(store), 'import', str(zips[0]), str(zips[1]), '--no-incremental')
    assert proc.returncode == 0 and 'partial' not in metadata(store, 1), proc.stderr


def test_a_whole_world_that_lost_files_stays_one(tmp_path):
    """Chunks trimmed or a dimension reset: an unchanged region file shows a copy of it all."""
    states, _ = changed_world(tmp_path)
    (states[1] / 'region' / 'r.5.5.mca').unlink()
    (states[1] / 'icon.png').unlink()
    store = tmp_path / 'store'
    err = run_import(store, states[0], states[1])
    assert 'partial' not in metadata(store, 1) and 'changed' not in err, err
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '1', str(out)).returncode == 0
    assert not (out / 'region' / 'r.5.5.mca').exists() and not (out / 'icon.png').exists()

    # Most of it gone: still whole, but said, since it could be a mistake.
    for p in list(states[2].rglob('*.mca')):
        if p.name != 'r.5.5.mca':
            p.unlink()
    store = tmp_path / 'store2'
    err = run_import(store, states[0], states[2])
    assert 'partial' not in metadata(store, 1) and 'import it with --incremental' in err, err


def test_incremental_names_sources_and_a_first_one_stands_alone(tmp_path):
    states, changed = changed_world(tmp_path)
    a = zip_of(states[0], tmp_path / 'z' / 'one.zip')
    b = zip_of(states[1], tmp_path / 'z' / 'two.zip')  # holds everything: only the option says so
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'import', str(a), str(b), '--incremental', str(b))
    assert proc.returncode == 0 and '--incremental names it' in proc.stderr, proc.stderr
    assert metadata(store, 1)['partial']['reason'] == 'incremental backup'
    proc = cli('--store', str(tmp_path / 's'), 'import', str(a), '--incremental', str(b))
    assert proc.returncode != 0 and 'not imported' in proc.stderr, proc.stderr

    alone = zip_of(states[1], tmp_path / 'incremental' / 'backup_1-partial.zip', changed[0], prefix='')
    err = run_import(tmp_path / 'store2', alone)
    assert 'There is no snapshot before it' in err, err
    assert metadata(tmp_path / 'store2', 0)['partial']['listed_as_before_from'] is None
