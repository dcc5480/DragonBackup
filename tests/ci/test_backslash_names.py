"""A backslash in a file or folder name is part of the name, except on Windows.

Some mods build paths with backslashes on Linux servers and so create folders such as
'world\\Mod statistics\\'. Backups, restores and validation must keep such names, in
both engines; only zips written by old Windows tools (no '/' in any name) use the
backslash as a separator.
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


@pytest.mark.parametrize('engine', _engines())
def test_store_from_linux_keeps_working_on_this_system(tmp_path, engine):
    """A store made on Linux or macOS with backslash names (tests/fixtures), carried to this
    system: on Windows such a name becomes folders, as the mod that wrote it meant;
    elsewhere it is kept. The restore validates, and backups continue in the same store."""
    with tarfile.open(REPO / 'tests' / 'fixtures' / 'backslash-names-store.tar.gz') as t:
        t.extractall(tmp_path)
    store, out = tmp_path / 'store', tmp_path / 'restored'
    proc = _run(engine, '--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    stats = out / 'Mod statistics' if WINDOWS else out / 'Mod statistics\\'
    notes = out / 'notes' / 'today.txt' if WINDOWS else out / 'notes\\today.txt'
    assert (stats / 'player 1234.dat').read_bytes() == b'stats'
    assert notes.read_bytes() == b'notes'
    assert (out / 'config' / 'a.cfg').read_bytes() == b'a=1\n'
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
