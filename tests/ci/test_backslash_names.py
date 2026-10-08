"""File names that only some systems allow.

Some mods build paths with backslashes on Linux servers and so create folders such as
'world\\Mod statistics\\'. Backups, restores and validation must keep such names, in
both engines; only zips written by old Windows tools (no '/' in any name) use the
backslash as a separator. Names Windows cannot hold (a ':' in a name, for example) are
refused by name when a store made elsewhere is restored on Windows.
"""
import os
import shutil
import tarfile
import zipfile
from pathlib import Path

import pytest
from conftest import REPO, corpus_versions

from compare_worlds import compare
from test_chunk_hashes import _engines, _java_cli
from test_end_to_end import dragonbackup, write_world

WINDOWS = os.sep == '\\'
posix_only = pytest.mark.skipif(WINDOWS, reason='Windows file names cannot hold a backslash')

VERSION = corpus_versions()[-1]


def _world_with_backslash_names(root: Path):
    write_world(root, VERSION, 'a')
    stats = root / 'Mod statistics\\'
    stats.mkdir()
    (stats / 'player 1234.dat').write_bytes(b'stats')
    (root / 'notes\\today.txt').write_bytes(b'notes')
    (root / 'region' / 'old\\copy.txt').write_bytes(b'copy')


def _java_available():
    from java_parity import CLI_JAR
    return CLI_JAR.exists()


def _run(engine, *args):
    return dragonbackup(*args) if engine == 'python' else _java_cli(*args)


@posix_only
@pytest.mark.parametrize('engine', _engines())
def test_backslash_names_survive_backup_and_restore(tmp_path, engine):
    world, store = tmp_path / 'world', tmp_path / 'store'
    _world_with_backslash_names(world)
    proc = _run(engine, '--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    proc = _run(engine, '--store', str(store), 'validate', '0', str(world))
    assert proc.returncode == 0, proc.stdout + proc.stderr

    # Restored by both engines, whichever wrote the store.
    for reader in ('python', 'java'):
        if reader == 'java' and not _java_available():
            continue
        out = tmp_path / f'restored-{reader}'
        proc = _run(reader, '--store', str(store), 'restore', '0', str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(world, out, exact=True)
        assert not problems, f'{reader}: {summary}: {problems[:5]}'
        assert (out / 'Mod statistics\\' / 'player 1234.dat').read_bytes() == b'stats'
        assert not (out / 'Mod statistics').exists() and not (out / 'notes').exists()


@posix_only
@pytest.mark.skipif(not _java_available(), reason='Java CLI not built')
def test_import_zip_names(tmp_path):
    """A zip with '/' separators keeps backslashes in names; one written with backslash
    separators only (old Windows tools) is read as folders."""
    world = tmp_path / 'world'
    _world_with_backslash_names(world)
    unix_zip, windows_zip = tmp_path / 'unix.zip', tmp_path / 'windows.zip'
    files = sorted(p for p in world.rglob('*') if p.is_file())
    with zipfile.ZipFile(unix_zip, 'w') as z:
        for p in files:
            z.write(p, 'world/' + p.relative_to(world).as_posix())
    with zipfile.ZipFile(windows_zip, 'w') as z:
        for p in files:
            info = zipfile.ZipInfo('world\\' + p.relative_to(world).as_posix().replace('/', '\\'))
            z.writestr(info, p.read_bytes())

    for archive, store_name in ((unix_zip, 'unix'), (windows_zip, 'windows')):
        store = tmp_path / store_name
        proc = _java_cli('--store', str(store), 'import', str(archive))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        out = tmp_path / f'restored-{store_name}'
        proc = _java_cli('--store', str(store), 'restore', '0', str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        if store_name == 'unix':
            problems, summary = compare(world, out, exact=True)
            assert not problems, f'{summary}: {problems[:5]}'
        else:
            assert (out / 'Mod statistics' / 'player 1234.dat').read_bytes() == b'stats'
            assert (out / 'notes' / 'today.txt').read_bytes() == b'notes'
            assert (out / 'region' / 'old' / 'copy.txt').read_bytes() == b'copy'
        shutil.rmtree(out)


@pytest.mark.parametrize('name, problem', [
    ('config/a.cfg', None),
    ('Mod statistics\\/player 1234.dat', None),
    ('console.txt', None),
    ('data/minecraft:overworld.dat', 'the name "minecraft:overworld.dat" contains \':\', which Windows does not allow'),
    ('maps/what?.png', 'the name "what?.png" contains \'?\', which Windows does not allow'),
    ('notes/trailing.', 'the name "trailing." ends with a dot, which Windows does not allow'),
    ('notes/trailing ', 'the name "trailing " ends with a space, which Windows does not allow'),
    ('aux.txt', '"aux.txt" is a reserved device name on Windows'),
    ('stats/COM1', '"COM1" is a reserved device name on Windows'),
])
def test_windows_name_rules(name, problem):
    """The same cases and messages as PortableNamesTest (Java engine)."""
    from dragonbackup.store_v2 import windows_name_problem
    assert windows_name_problem(name) == problem



def test_windows_refusal_skips_entries_that_write_nothing(monkeypatch):
    """A file deleted in a later snapshot stays in its manifest as a removal marker; a
    restore writes nothing for it, so its name must not fail the restore on Windows."""
    from dragonbackup import restore_v2
    monkeypatch.setattr(restore_v2, 'windows_refusal', lambda key: 'refused')
    assert restore_v2._windows_refusal_for('a:b', 0, False) == 'refused'
    assert restore_v2._windows_refusal_for('a:b', 'R:0', False) is None
    assert restore_v2._windows_refusal_for('a:b', 'RD:1:0', False) is None
    assert restore_v2._windows_refusal_for('r/a:b.mca', {'_ts': 0, '0,0': 'R:0'}, True) is None
    assert restore_v2._windows_refusal_for('r/a:b.mca', {'0,0': 'R:0', '0,1': 1}, True) == 'refused'
    assert restore_v2._windows_refusal_for('r/a:b.mca', {'_empty': True, '0,0': 'R:0'}, True) == 'refused'

@pytest.mark.parametrize('engine', _engines())
def test_store_from_linux_keeps_working_on_this_system(tmp_path, engine):
    """A store made on Linux or macOS (tests/fixtures/posix-names-store.tar.gz), carried to
    this system. On Windows a backslash name becomes folders, as the mod that wrote it
    meant, and 'data/minecraft:overworld.dat' (which Windows cannot hold) is refused by
    name while the rest is restored; elsewhere every name is kept and the restore
    validates. Backups continue in the same store."""
    with tarfile.open(REPO / 'tests' / 'fixtures' / 'posix-names-store.tar.gz') as t:
        t.extractall(tmp_path)
    store, out = tmp_path / 'store', tmp_path / 'restored'
    proc = _run(engine, '--store', str(store), 'restore', '0', str(out))
    stats = out / 'Mod statistics' if WINDOWS else out / 'Mod statistics\\'
    notes = out / 'notes' / 'today.txt' if WINDOWS else out / 'notes\\today.txt'
    assert (stats / 'player 1234.dat').read_bytes() == b'stats'
    assert notes.read_bytes() == b'notes'
    assert (out / 'config' / 'a.cfg').read_bytes() == b'a=1\n'
    if WINDOWS:
        assert proc.returncode != 0, 'a file left out must fail the restore'
        assert 'data/minecraft:overworld.dat: not restored, the name "minecraft:overworld.dat" contains \':\'' \
            in proc.stderr, proc.stderr
        assert not (out / 'data').exists() or not any((out / 'data').iterdir())
    else:
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (out / 'data' / 'minecraft:overworld.dat').read_bytes() == b'dim'
        proc = _run(engine, '--store', str(store), 'validate', '0', str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr

    (out / 'config' / 'a.cfg').write_bytes(b'a=2\n')
    proc = _run(engine, '--store', str(store), 'backup', str(out), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    again = tmp_path / 'restored-again'
    proc = _run(engine, '--store', str(store), 'restore', '1', str(again))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    problems, summary = compare(out, again, exact=True)
    assert not problems, f'{summary}: {problems[:5]}'
