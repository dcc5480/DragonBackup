"""File names that only some systems allow.

Some mods build paths with backslashes on Linux servers and so create folders such as
'world\\Mod statistics\\'. Backups, restores and validation must keep such names; only zips written by old Windows tools (no '/' in any name) use the
backslash as a separator. Names Windows cannot hold (a ':' in a name, for example) are
refused by name when a store made elsewhere is restored on Windows.
"""
import os
import shutil
import tarfile
import zipfile
from pathlib import Path

import pytest
from conftest import REPO, cli, corpus_versions

from compare_worlds import compare
from test_end_to_end import write_world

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


@posix_only
def test_backslash_names_survive_backup_and_restore(tmp_path):
    world, store = tmp_path / 'world', tmp_path / 'store'
    _world_with_backslash_names(world)
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    proc = cli('--store', str(store), 'validate', '0', str(world))
    assert proc.returncode == 0, proc.stdout + proc.stderr

    out = tmp_path / 'restored'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    problems, summary = compare(world, out, exact=True)
    assert not problems, f'{summary}: {problems[:5]}'
    assert (out / 'Mod statistics\\' / 'player 1234.dat').read_bytes() == b'stats'
    assert not (out / 'Mod statistics').exists() and not (out / 'notes').exists()


@posix_only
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
        proc = cli('--store', str(store), 'import', str(archive))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        out = tmp_path / f'restored-{store_name}'
        proc = cli('--store', str(store), 'restore', '0', str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        if store_name == 'unix':
            problems, summary = compare(world, out, exact=True)
            assert not problems, f'{summary}: {problems[:5]}'
        else:
            assert (out / 'Mod statistics' / 'player 1234.dat').read_bytes() == b'stats'
            assert (out / 'notes' / 'today.txt').read_bytes() == b'notes'
            assert (out / 'region' / 'old' / 'copy.txt').read_bytes() == b'copy'
        shutil.rmtree(out)


def test_store_from_linux_keeps_working_on_this_system(tmp_path):
    """A store made on Linux or macOS (tests/fixtures/posix-names-store.tar.gz), carried to
    this system. On Windows a backslash name becomes folders, as the mod that wrote it
    meant, and 'data/minecraft:overworld.dat' (which Windows cannot hold) is refused by
    name while the rest is restored; elsewhere every name is kept and the restore
    validates. Backups continue in the same store."""
    with tarfile.open(REPO / 'tests' / 'fixtures' / 'posix-names-store.tar.gz') as t:
        t.extractall(tmp_path)
    store, out = tmp_path / 'store', tmp_path / 'restored'
    proc = cli('--store', str(store), 'restore', '0', str(out))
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
        proc = cli('--store', str(store), 'validate', '0', str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr

    (out / 'config' / 'a.cfg').write_bytes(b'a=2\n')
    proc = cli('--store', str(store), 'backup', str(out), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    again = tmp_path / 'restored-again'
    proc = cli('--store', str(store), 'restore', '1', str(again))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    problems, summary = compare(out, again, exact=True)
    assert not problems, f'{summary}: {problems[:5]}'


def test_names_differing_only_in_case_are_never_written_over_each_other(tmp_path):
    """A store made on a disk that tells names apart by case (Linux, or a case-sensitive
    APFS image: tests/fixtures/case-names-store.tar.gz) holds config/Mod.cfg and
    config/mod.cfg, and files in Data/ and data/. Restored to a disk that does not (Windows,
    macOS by default), the second of the two files would replace the first without a word:
    it is refused by name instead and the restore fails, with everything else restored
    (Data/ and data/ become one folder, which loses nothing). Elsewhere both are restored."""
    with tarfile.open(REPO / 'tests' / 'fixtures' / 'case-names-store.tar.gz') as t:
        t.extractall(tmp_path)
    store, out = tmp_path / 'store', tmp_path / 'restored'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    folds = os.path.exists(str(tmp_path).swapcase()) and os.path.samefile(tmp_path, str(tmp_path).swapcase())
    assert (out / 'config' / 'Mod.cfg').read_text() == 'upper'
    assert (out / 'Data' / 'one.txt').read_text() == 'one' and (out / 'data' / 'two.txt').read_text() == 'two'
    assert (out / 'keep.txt').read_text() == 'keep'
    if folds:
        assert proc.returncode != 0, 'a file left out must fail the restore'
        assert 'file config/mod.cfg: not restored, its name differs from config/Mod.cfg only in case' in proc.stderr, \
            proc.stderr
        assert [p.name for p in (out / 'config').iterdir()] == ['Mod.cfg']
    else:
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (out / 'config' / 'mod.cfg').read_text() == 'lower'
        proc = cli('--store', str(store), 'validate', '0', str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr


def test_stores_from_early_windows_versions_restore_and_validate(tmp_path):
    """The earliest Windows versions kept backslashes as separators in store keys, and their
    manifests do not say "keys_exact": such keys are read as folders."""
    import gzip
    import json
    import sqlite3
    world, store = tmp_path / 'world', tmp_path / 'store'
    write_world(world, VERSION, 'a')
    (world / 'config').mkdir()
    (world / 'config' / 'settings.txt').write_bytes(b'settings')
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    conn = sqlite3.connect(store / 'store.db')
    conn.execute("UPDATE files SET path = replace(path, '/', '\\')")
    conn.execute("UPDATE regions SET path = replace(path, '/', '\\')")
    conn.commit()
    conn.close()
    main_path, = (store / 'snapshots').glob('*_0.json')
    main = json.loads(main_path.read_text())
    main.pop('keys_exact')
    main_path.write_text(json.dumps(main))
    payload_path = store / 'snapshots' / main['payload_file']
    data = json.loads(gzip.decompress(payload_path.read_bytes()))
    for section in ('regions', 'other_files'):
        data[section] = {k.replace('/', '\\'): v for k, v in data[section].items()}
    payload_path.write_bytes(gzip.compress(json.dumps(data).encode()))

    out = tmp_path / 'restored'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (out / 'config' / 'settings.txt').read_bytes() == b'settings'
    problems, summary = compare(world, out, exact=True)
    assert not problems, f'{summary}: {problems[:5]}'
    proc = cli('--store', str(store), 'validate', '0', str(world))
    assert proc.returncode == 0, proc.stdout + proc.stderr


def _as_early_windows_store(store):
    """Turns a store's keys into those of the earliest Windows versions (see above)."""
    import gzip
    import json
    import sqlite3
    conn = sqlite3.connect(store / 'store.db')
    conn.execute("UPDATE files SET path = replace(path, '/', '\\')")
    conn.execute("UPDATE regions SET path = replace(path, '/', '\\')")
    conn.commit()
    conn.close()
    for main_path in (store / 'snapshots').glob('*_*.json'):
        main = json.loads(main_path.read_text())
        main.pop('keys_exact')
        main_path.write_text(json.dumps(main))
    for payload_path in (store / 'snapshots' / 'payloads').glob('*.gz'):
        data = json.loads(gzip.decompress(payload_path.read_bytes()))
        for section in ('regions', 'other_files'):
            data[section] = {k.replace('/', '\\'): v for k, v in data[section].items()}
        payload_path.write_bytes(gzip.compress(json.dumps(data).encode()))


def _restores(store, tmp_path, index, world, gone=lambda rel: False):
    out = tmp_path / f'restored-{index}-{len(list(tmp_path.iterdir()))}'
    proc = cli('--store', str(store), 'restore', str(index), str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    problems, summary = compare(world, out, exact=True, skip=lambda p: gone(p.relative_to(world).as_posix()))
    assert not problems, f'snapshot {index}: {summary}: {problems[:5]}'


def test_removing_from_a_store_from_early_windows_versions(tmp_path):
    """Removing reads the backslash keys as folders, and keeps a version another snapshot
    still names under them."""
    import sqlite3
    world, store = tmp_path / 'world', tmp_path / 'store'
    write_world(world, VERSION, 'a')
    (world / 'config').mkdir()
    (world / 'config' / 'settings.txt').write_bytes(b'settings')
    for _ in range(2):
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    _as_early_windows_store(store)
    proc = cli('--store', str(store), 'remove', '--path', 'config/', '--snapshots', '0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    _restores(store, tmp_path, 0, world, lambda rel: rel.startswith('config/'))
    _restores(store, tmp_path, 1, world)
    proc = cli('--store', str(store), 'remove', '--path', 'config/', '--path', 'region/')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    conn = sqlite3.connect(store / 'store.db')
    assert conn.execute("SELECT count(*) FROM files WHERE path LIKE 'config%'").fetchone() == (0,)
    assert conn.execute("SELECT count(*) FROM regions WHERE path LIKE 'region%'").fetchone() == (0,)
    conn.close()
    for index in range(2):
        _restores(store, tmp_path, index, world, lambda rel: rel.startswith(('config/', 'region/')))


@posix_only
def test_removing_a_folder_keeps_a_name_with_a_backslash(tmp_path):
    world, store = tmp_path / 'world', tmp_path / 'store'
    _world_with_backslash_names(world)
    (world / 'notes').mkdir()
    (world / 'notes' / 'today.txt').write_bytes(b'folder')
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    proc = cli('--store', str(store), 'remove', '--path', 'notes/')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    _restores(store, tmp_path, 0, world, lambda rel: rel == 'notes/today.txt')
