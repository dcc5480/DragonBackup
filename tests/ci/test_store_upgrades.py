"""Stores written by older engines (tests/fixtures/stores/store-format-N.zip, made by
tools/make_store_fixture.py from our own test corpus): the current engine verifies them and
restores every snapshot exactly as it was; a backup into one upgrades it, and afterwards
every old snapshot still verifies and restores exactly, beside the new one. Stores created
before store format 9 are refused, unchanged."""
import hashlib
import json
import sqlite3
import zipfile
from pathlib import Path

import pytest
from conftest import REPO, cli

FIXTURES = sorted((REPO / 'tests' / 'fixtures' / 'stores').glob('store-format-*.zip'))


def _format(store: Path) -> int:
    with sqlite3.connect(f'file:{store / "store.db"}?mode=ro', uri=True) as db:
        return int(db.execute("SELECT value FROM store_meta WHERE key = 'format_version'").fetchone()[0])


def _hashes(root: Path) -> dict:
    return {p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(root.rglob('*')) if p.is_file()}


def _check_snapshots(tmp_path: Path, store: Path, expected: list, label: str) -> None:
    proc = cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    for version, files in enumerate(expected):
        out = tmp_path / f'{label}-{version}'
        proc = cli('--store', str(store), 'restore', str(version), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert _hashes(out) == files, f'snapshot {version} restored differently ({label})'


@pytest.mark.parametrize('fixture', FIXTURES, ids=[f.stem for f in FIXTURES])
def test_an_older_store_is_read_and_upgraded_without_loss(tmp_path, fixture):
    with zipfile.ZipFile(fixture) as z:
        z.extractall(tmp_path / 'unzipped')
        expected = json.loads(z.read('expected.json'))['snapshots']
    store = tmp_path / 'unzipped' / 'store'
    before = _format(store)

    _check_snapshots(tmp_path, store, expected, 'read')
    assert _format(store) == before, 'commands that only read a store never change it, not even its format'

    world = tmp_path / 'world'
    world.mkdir()
    (world / 'level.dat').write_bytes(b'a new world version')
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert _format(store) > before, 'the backup upgraded the store'

    _check_snapshots(tmp_path, store, expected, 'upgraded')
    out = tmp_path / 'new'
    assert cli('--store', str(store), 'restore', str(len(expected)), str(out)).returncode == 0
    assert _hashes(out) == _hashes(world)


def test_a_store_created_before_format_9_is_refused_unchanged(tmp_path):
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'level.dat').write_bytes(b'level')
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    with sqlite3.connect(store / 'store.db') as db:
        db.execute("UPDATE store_meta SET value = '8' WHERE key = 'created_format_version'")
        db.execute("UPDATE store_meta SET value = '8' WHERE key = 'format_version'")
    db.close()
    before = {p: p.read_bytes() for p in store.rglob('*') if p.is_file() and not p.name.startswith('store.db-') and 'logs' not in p.parts}
    for args in (['list'], ['verify', 'all'], ['restore', '0', str(tmp_path / 'out')], ['backup', str(world), '--no-environment']):
        proc = cli('--store', str(store), *args)
        assert proc.returncode != 0, args
        assert 'early pre-release' in proc.stdout + proc.stderr and 'store format 8' in proc.stdout + proc.stderr, (args, proc.stderr)
    after = {p: p.read_bytes() for p in store.rglob('*') if p.is_file() and not p.name.startswith('store.db-') and 'logs' not in p.parts}  # SQLite's own; a refused command is logged
    assert after == before
    wal = store / 'store.db-wal'
    assert not wal.exists() or wal.stat().st_size == 0, 'nothing written to the database either'


@pytest.mark.parametrize('made', ['nothing', 'store_meta'])
def test_a_private_section_a_killed_command_only_began_is_read_as_empty(tmp_path, made):
    """A command killed while it made the private section's database (its tables are made one by
    one, the format last) leaves one with no format and no rows: it is read as the empty store
    it is, not refused as one from before formats were recorded."""
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'level.dat').write_bytes(b'level')
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    private = store / 'private' / 'store'
    private.mkdir(parents=True, exist_ok=True)
    with sqlite3.connect(private / 'store.db') as db:
        if made == 'store_meta':
            db.execute('CREATE TABLE store_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)')
    db.close()
    for args in (['verify', 'all', '--deep'], ['list'], ['backup', str(world), '--no-environment']):
        proc = cli('--store', str(store), *args)
        assert proc.returncode == 0, (args, proc.stdout + proc.stderr)
