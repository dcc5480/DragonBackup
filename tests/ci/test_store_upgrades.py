"""Stores written by older engines (tests/fixtures/stores/store-format-N.zip, made by
tools/make_store_fixture.py from our own test corpus): the current engine verifies them and
restores every snapshot exactly as it was; a backup into one upgrades it, and afterwards
every old snapshot still verifies and restores exactly, beside the new one."""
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
