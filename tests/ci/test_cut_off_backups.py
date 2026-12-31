"""A backup cut off before its snapshot was written (a crash, a kill, a power cut) leaves rows
that no snapshot names. The next backup deletes them, or with --keep-cut-off (the mods'
keepCutOffBackups) keeps them as a partial snapshot: the snapshot before it, with what the
cut-off backup wrote."""
import json
import sqlite3
import tempfile
from pathlib import Path

from conftest import cli, manifest, payload, unhold

from compare_worlds import compare
from mcdata.region import RegionFile
from test_end_to_end import write_world

VERSION = '1.21.11'  # has chunks that change between its two sides


def backup(store, world, *extra):
    """Backs up, returning the store's log (where the backup says what it did with a cut-off one)."""
    proc = cli('--store', str(store), 'backup', str(world), '--no-game-folder', *extra)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return ''.join(p.read_text() for p in (store / 'private' / 'logs').glob('*.log'))


def cut_off(store, version, lose_region, lose_file):
    """What a backup cut off while writing snapshot version leaves: its rows (but those of
    lose_region and lose_file, not reached), no snapshot, and its record that it was writing."""
    main = next((store / 'snapshots').glob(f'*_{version}.json'))
    data = json.loads(main.read_text())
    (store / 'snapshots' / data['payload_file']).unlink()
    main.unlink()
    unhold(store, version)  # cut off before its manifest was written: never held
    conn = sqlite3.connect(store / 'store.db')
    assert json.loads(conn.execute("SELECT value FROM store_meta WHERE key = 'writing_snapshot'").fetchone()[0])['version'] == version
    conn.execute('DELETE FROM chunks WHERE version = ? AND region_id = (SELECT region_id FROM regions WHERE path = ?)',
                 (version, lose_region))
    conn.execute('DELETE FROM files WHERE version = ? AND path = ?', (version, lose_file))
    rows, = conn.execute('SELECT count(*) FROM chunks WHERE version = ?', (version,)).fetchone()
    conn.commit()
    conn.close()
    assert rows > 0
    return rows


def worlds(tmp_path):
    a, b = tmp_path / 'a', tmp_path / 'b'
    write_world(a, VERSION, 'a')
    write_world(b, VERSION, 'b')
    return a, b


def chunk(path, x, z):
    raw = RegionFile(path).get_chunk_raw(x, z)
    return raw[0] if raw else None


def test_a_cut_off_backup_is_kept_as_a_partial_snapshot(tmp_path):
    a, b = worlds(tmp_path)
    store = tmp_path / 'store'
    backup(store, a)
    backup(store, b)
    written = cut_off(store, 1, 'region/r.1.0.mca', 'icon.png')
    out = backup(store, b, '--keep-cut-off')
    assert 'kept as a partial snapshot' in out, out
    m = manifest(store, 1)
    assert m['name'] == 'Partial: cut-off backup'
    info = m['metadata']['partial']
    assert info['reason'] == 'cut-off backup' and info['chunks_written'] == written and info['listed_as_before_from'] == 0, info
    before, now = payload(store, 0), payload(store, 1)
    # What it did not reach: as in snapshot 0.
    chunks = lambda entry: {c: v for c, v in entry.items() if not c.startswith('_')}
    assert chunks(now['regions']['region/r.1.0.mca']) == chunks(before['regions']['region/r.1.0.mca'])
    assert now['regions']['region/r.1.0.mca']['_ts'] == 1  # its timestamp table, which the backup wrote
    assert now['other_files']['icon.png'] == before['other_files']['icon.png']
    assert manifest(store, 2)['name'] != 'Partial: cut-off backup'
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0

    out_dir = tmp_path / 'restored'
    proc = cli('--store', str(store), 'restore', '1', str(out_dir))
    assert proc.returncode == 1 and 'is partial' in proc.stderr
    assert cli('--store', str(store), 'restore', '1', str(out_dir), '--allow-partial').returncode == 0
    assert (out_dir / 'level.dat').read_bytes() == (b / 'level.dat').read_bytes()
    assert (out_dir / 'icon.png').read_bytes() == (a / 'icon.png').read_bytes()
    for i in range(1024):
        x, z = i & 31, i >> 5
        assert chunk(out_dir / 'region' / 'r.0.0.mca', x, z) == chunk(b / 'region' / 'r.0.0.mca', x, z), (x, z)
    # Snapshot 2, the backup after it, restores exactly.
    two = Path(tempfile.mkdtemp(dir=tmp_path)) / 'two'
    assert cli('--store', str(store), 'restore', '2', str(two)).returncode == 0
    problems, summary = compare(b, two, exact=True)
    assert not problems, f'{summary}: {problems[:3]}'


def test_a_cut_off_backup_is_deleted_by_default(tmp_path):
    a, b = worlds(tmp_path)
    store = tmp_path / 'store'
    backup(store, a)
    backup(store, b)
    cut_off(store, 1, 'region/r.1.0.mca', 'icon.png')
    # Rows the next backup does not write again (a world changed back) would stay otherwise.
    out = backup(store, a)
    assert 'row(s) it wrote deleted' in out, out
    conn = sqlite3.connect(store / 'store.db')
    leftover, = conn.execute('SELECT count(*) FROM chunks WHERE version = 1').fetchone()
    marker = conn.execute("SELECT value FROM store_meta WHERE key = 'writing_snapshot'").fetchone()
    conn.close()
    assert leftover == 0, leftover  # snapshot 1 is a's again: nothing changed, nothing written
    assert marker is None  # settled, and the backup after it wrote nothing (a world as in snapshot 0)
    assert manifest(store, 1)['name'] != 'Partial: cut-off backup'
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for v, world in ((0, a), (1, a)):
        out_dir = Path(tempfile.mkdtemp(dir=tmp_path)) / 'restored'
        assert cli('--store', str(store), 'restore', str(v), str(out_dir)).returncode == 0
        problems, summary = compare(world, out_dir, exact=True)
        assert not problems, f'{v}: {summary}: {problems[:3]}'
