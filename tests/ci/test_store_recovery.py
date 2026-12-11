"""Recovering a store whose database is damaged: `recover` rebuilds store.db from every row
SQLite can still read, keeps the damaged file beside it, and deep-verifies every snapshot to
say which are complete and what the others lack. A snapshot that lost nothing restores
exactly as before; so does every snapshot of a store rebuilt with nothing damaged."""
import gzip
import shutil
import sqlite3
import struct
import tempfile
from pathlib import Path

from conftest import cli

from mcdata.nbt import Long, serialize_nbt
from mcdata.region import RegionFileWriter
from test_private_store import bytes_tree
from test_store_editing import OTHER, chunk_with_owner

CHUNKS = 300


def write_world(world, step):
    """Each step writes a region of its own (and removes the last one), so each snapshot's
    chunks are rows of their own, stored one after another."""
    for old in (world / 'region').glob('*.mca'):
        old.unlink()
    region = RegionFileWriter(world / 'region' / f'r.{step}.0.mca')
    for i in range(CHUNKS):
        region.add_chunk(i % 32, i // 32, chunk_with_owner(OTHER, 1000 * step + i), timestamp=1700000000 + i)
    region.finalize()
    level = {'Data': {'LevelName': 'recovery', 'Time': Long(step)}}
    (world / 'level.dat').write_bytes(gzip.compress(serialize_nbt('', level, compress=False), mtime=0))


def backed_up(tmp_path, steps=2):
    world, store = tmp_path / 'world', tmp_path / 'store'
    (world / 'region').mkdir(parents=True)
    for step in range(steps):
        write_world(world, step)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    return store


def restored(store, tmp_path, index):
    target = Path(tempfile.mkdtemp(dir=tmp_path)) / 'world'
    proc = cli('--store', str(store), 'restore', str(index), str(target))
    return bytes_tree(target) if proc.returncode == 0 else None


def query(db, sql):
    conn = sqlite3.connect(db)
    try:
        return conn.execute(sql).fetchall()
    finally:
        conn.close()


def varint(data, at):
    value = 0
    for i in range(9):
        byte = data[at + i]
        if i == 8:
            return (value << 8) | byte, at + 9
        value = (value << 7) | (byte & 0x7F)
        if byte < 0x80:
            return value, at + i + 1


def table_pages(db, table):
    """A rowid table's b-tree as SQLite's file format lays it out: its interior pages, and
    each leaf page with the rowids of its rows."""
    (root,), = query(db, f"SELECT rootpage FROM sqlite_master WHERE name = '{table}'")
    (size,), = query(db, 'PRAGMA page_size')
    data = db.read_bytes()
    interior, leaves = [], {}
    todo = [root]
    while todo:
        page = todo.pop()
        start = (page - 1) * size
        header = start + (100 if page == 1 else 0)
        cells = struct.unpack('>H', data[header + 3:header + 5])[0]
        kind = data[header]
        pointers = header + (8 if kind == 0x0D else 12)
        offsets = [start + struct.unpack('>H', data[pointers + 2 * i:pointers + 2 * i + 2])[0] for i in range(cells)]
        if kind == 0x0D:
            leaves[page] = [varint(data, varint(data, at)[1])[0] for at in offsets]
        else:
            assert kind == 0x05, kind
            interior.append(page)
            todo += [struct.unpack('>I', data[at:at + 4])[0] for at in offsets]
            todo.append(struct.unpack('>I', data[header + 8:header + 12])[0])
    return interior, leaves, size


def damage(db, page, size):
    with open(db, 'r+b') as f:
        f.seek((page - 1) * size)
        f.write(b'\xa5' * size)


def recover(store, *args):
    return cli('--store', str(store), 'recover', *args)


def kept(store):
    """The damaged databases kept beside the store's (each with its -wal and -shm files, if any)."""
    return [p for p in store.glob('store.db.damaged-*') if not p.name.endswith(('-wal', '-shm'))]


def test_a_damaged_page_of_chunks_loses_only_its_rows(tmp_path):
    store = backed_up(tmp_path)
    db = store / 'store.db'
    before = {i: restored(store, tmp_path, i) for i in (0, 1)}
    interior, leaves, size = table_pages(db, 'chunks')
    assert interior, 'the chunks need more than one page for this test'
    (rows,), = query(db, 'SELECT count(*) FROM chunks')
    (last_of_first,), = query(db, 'SELECT max(rowid) FROM chunks WHERE version = 0')
    # A page in the middle of the first snapshot's chunks.
    first = sorted((ids for ids in leaves.items() if ids[1] and max(ids[1]) <= last_of_first), key=lambda kv: kv[1][0])
    page, lost = first[len(first) // 2]
    damage(db, page, size)

    proc = recover(store)
    assert proc.returncode == 1, proc.stdout + proc.stderr
    assert "The store's database is damaged" in proc.stdout, proc.stdout
    assert 'stretch of rows unreachable' in proc.stdout, proc.stdout
    assert len(kept(store)) == 1
    assert query(db, 'PRAGMA integrity_check') == [('ok',)]
    (left,), = query(db, 'SELECT count(*) FROM chunks')
    assert left == rows - len(lost)
    assert '1 of 2 snapshots are complete; incomplete: [0]' in proc.stdout, proc.stdout
    assert 'missing: region/r.0.0.mca' in proc.stderr, proc.stderr
    # The second snapshot lost nothing and restores exactly; the first's other files still restore.
    assert restored(store, tmp_path, 1) == before[1]
    target = tmp_path / 'level'
    proc = cli('--store', str(store), 'restore-files', '0', str(target), '--path', 'level.dat')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (target / 'level.dat').read_bytes() == before[0]['level.dat']
    # Backups go on in the rebuilt store.
    world = tmp_path / 'world'
    write_world(world, 2)
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert restored(store, tmp_path, 2) == bytes_tree(world)


def test_a_damaged_root_page_loses_the_whole_table_and_nothing_else(tmp_path):
    store = backed_up(tmp_path)
    db = store / 'store.db'
    level = restored(store, tmp_path, 1)['level.dat']
    (files,), = query(db, 'SELECT count(*) FROM files')
    interior, _, size = table_pages(db, 'chunks')
    damage(db, interior[0], size)   # the root

    proc = recover(store)
    assert proc.returncode == 1, proc.stdout + proc.stderr
    assert '  chunks: 0 rows copied, 1 stretch of rows unreachable' in proc.stdout, proc.stdout
    assert query(db, 'SELECT count(*) FROM files') == [(files,)]
    assert '0 of 2 snapshots are complete' in proc.stdout, proc.stdout
    target = tmp_path / 'level'
    proc = cli('--store', str(store), 'restore-files', '1', str(target), '--path', 'level.dat')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (target / 'level.dat').read_bytes() == level


def test_an_undamaged_store_is_left_alone_or_rebuilt_exactly(tmp_path):
    store = backed_up(tmp_path)
    before = {i: restored(store, tmp_path, i) for i in (0, 1)}
    proc = recover(store)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert "The store's database reads cleanly." in proc.stdout
    assert '2 of 2 snapshots are complete.' in proc.stdout
    assert not kept(store)

    shutil.copy(store / 'store.db', tmp_path / 'original.db')
    proc = recover(store, '--force')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'Nothing was lost.' in proc.stdout
    assert len(kept(store)) == 1
    assert not list(store.glob('store.db.recovering*')), 'the rebuilt copy left files under its old name'
    for table in ('regions', 'chunks', 'files', 'store_meta', 'sqlite_sequence'):
        # store_meta but its change mark, which a rebuild sets anew (rows are numbered anew: a mirror compares them all)
        sql = f"SELECT * FROM {table}" + (" WHERE key NOT IN ('change_mark', 'recovered_mark')" if table == 'store_meta' else '')
        assert query(store / 'store.db', sql) == query(tmp_path / 'original.db', sql), table
    mark = "SELECT value FROM store_meta WHERE key = 'change_mark'"
    assert query(store / 'store.db', mark) and query(store / 'store.db', mark) != query(tmp_path / 'original.db', mark)
    assert query(store / 'store.db', 'PRAGMA page_size') == query(tmp_path / 'original.db', 'PRAGMA page_size')
    assert {i: restored(store, tmp_path, i) for i in (0, 1)} == before
