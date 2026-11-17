"""Store format 12: region files Minecraft 26.1 moved under dimensions/minecraft/<dimension>/
go on with the versions of their old path (the entry's "_rows"), so a world crossing 26.1 is
not stored again whole: its chunks diff against, or name, what the old path stored."""
import json
import shutil
import sqlite3
import tempfile
from pathlib import Path

from conftest import CORPUS, cli, manifest, payload

from compare_worlds import compare
from mcdata.region import RegionFileWriter
from test_end_to_end import write_world

# 26.1's moves (SnapshotCreator.movedFrom).
MOVES = {
    'region': 'dimensions/minecraft/overworld/region',
    'poi': 'dimensions/minecraft/overworld/poi',
    'entities': 'dimensions/minecraft/overworld/entities',
    'DIM-1/region': 'dimensions/minecraft/the_nether/region',
    'DIM1/region': 'dimensions/minecraft/the_end/region',
}


def write(root, side, moved):
    """write_world's world with a nether and entities, in the layout before 26.1 or after."""
    version = '1.21.11'  # the last before the move
    write_world(root, version, side)
    chunks = sorted((CORPUS / version / 'chunks').glob('*.bin'))
    for rel, take in (('DIM-1/region/r.0.0.mca', 3), ('entities/r.1.0.mca', 2), ('DIM1/region/r.-1.0.mca', 1)):
        writer = RegionFileWriter(root / rel)
        for i, path in enumerate(chunks[:take + (side == 'b')]):
            writer.add_chunk(i, 0, path.read_bytes(), timestamp=1700000000 + i)
        writer.finalize()
    if moved:
        for old, new in MOVES.items():
            if (root / old).exists():
                (root / new).parent.mkdir(parents=True, exist_ok=True)
                (root / old).rename(root / new)
        for empty in ('DIM-1', 'DIM1'):
            if (root / empty).exists() and not any((root / empty).iterdir()):
                (root / empty).rmdir()


def backup(store, world):
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr


def chunk_rows(store, region=None):
    conn = sqlite3.connect(store / 'store.db')
    if region is None:
        n, = conn.execute('SELECT count(*) FROM chunks').fetchone()
    else:
        n, = conn.execute('SELECT count(*) FROM chunks JOIN regions USING (region_id) WHERE path = ?', (region,)).fetchone()
    conn.close()
    return n


def restores_exactly(store, tmp_path, worlds, gone=lambda index, rel: False):
    proc = cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    for index, world in worlds.items():
        out = Path(tempfile.mkdtemp(dir=tmp_path)) / 'restored'
        proc = cli('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(world, out, exact=True,
                                    skip=lambda p, i=index, w=world: gone(i, p.relative_to(w).as_posix()))
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'


def series(tmp_path, steps):
    """A store of worlds (side, moved) in order, and a copy of each world."""
    store = tmp_path / 'store'
    worlds = {}
    for index, (side, moved) in enumerate(steps):
        world = tmp_path / f'world-{index}'
        write(world, side, moved)
        live = tmp_path / 'live'
        if live.exists():
            shutil.rmtree(live)
        shutil.copytree(world, live)
        backup(store, live)
        worlds[index] = world
    return store, worlds


def test_a_world_crossing_26_1_goes_on_from_its_old_paths(tmp_path):
    # Moved, then changed (a), then unchanged (not read again).
    moved, worlds = series(tmp_path / 'moved', [('a', False), ('b', True), ('a', True), ('a', True)])
    still, _ = series(tmp_path / 'still', [('a', False), ('b', False), ('a', False), ('a', False)])
    for v in (1, 2, 3):
        regions = payload(moved, v)['regions']
        for old, new in MOVES.items():
            for key in [k for k in regions if k.startswith(new + '/') and k.endswith('.mca')]:
                entry = regions[key]
                if isinstance(entry, dict) and any(not c.startswith('_') for c in entry):
                    assert entry['_rows'] == old + key[len(new):], (v, key)
    # The old paths' chunks are marked removed, naming the versions the new paths go on from.
    old_entry = payload(moved, 1)['regions']['region/r.0.0.mca']
    assert old_entry and all(str(v).startswith('R') for c, v in old_entry.items() if not c.startswith('_')), old_entry
    # The same chunks stored as for a world that never moved.
    for v in (1, 2, 3):
        got, want = manifest(moved, v)['stats'], manifest(still, v)['stats']
        for k in ('added_chunks', 'updated_chunks', 'diff_chunks', 'unchanged_chunks', 'total_chunks'):
            assert got.get(k) == want.get(k), (v, k, got.get(k), want.get(k))
    assert chunk_rows(moved) == chunk_rows(still)
    restores_exactly(moved, tmp_path, worlds)
    for v in (1, 2, 3):
        proc = cli('--store', str(moved), 'validate', str(v), str(worlds[v]))
        assert proc.returncode == 0, proc.stdout + proc.stderr
    # find names the snapshots after the move that hold a version, under its new path too.
    proc = cli('--store', str(moved), 'find', 'minecraft:air', '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    spans = [m['snapshots'] for m in json.loads(proc.stdout)['matches'] if m.get('region') == 'region/r.1.0.mca']
    assert [0, 3] in spans and [0, 1] not in spans and [0, 2] not in spans, spans


def test_moving_a_moved_region_file_to_the_private_part(tmp_path):
    store, worlds = series(tmp_path, [('a', False), ('b', True), ('a', True)])
    proc = cli('--store', str(store), 'move-private', '--path', 'dimensions/minecraft/the_nether/', '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    restores_exactly(store, tmp_path, worlds)
    assert 'dimensions/minecraft/the_nether/region/r.0.0.mca' not in payload(store, 2)['regions']


def test_deleting_and_removing_keep_what_moved_region_files_need(tmp_path):
    store, worlds = series(tmp_path, [('a', False), ('b', True), ('a', True)])
    # The snapshot before the move: its versions stay where later ones are built on them.
    assert cli('--store', str(store), 'delete', '0').returncode == 0
    del worlds[0]
    restores_exactly(store, tmp_path, worlds)

    store, worlds = series(tmp_path / 'again', [('a', False), ('b', True), ('a', True)])
    # The old paths out of every snapshot: the moved ones still restore.
    proc = cli('--store', str(store), 'remove', '--path', '/region/', '--path', '/DIM-1/', '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    restores_exactly(store, tmp_path, worlds,
                     lambda i, rel: i == 0 and (rel.startswith('region/') or rel.startswith('DIM-1/')))
    assert chunk_rows(store, 'region/r.0.0.mca') > 0
    # Then the new ones: nothing names those versions any more, and they go.
    proc = cli('--store', str(store), 'remove', '--path', 'dimensions/minecraft/overworld/region/', '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert chunk_rows(store, 'region/r.0.0.mca') == 0
    restores_exactly(store, tmp_path, worlds, lambda i, rel: rel.startswith('region/') or rel.startswith('DIM-1/')
                     or rel.startswith('dimensions/minecraft/overworld/region/'))


def test_removing_only_the_moved_path_keeps_the_old_snapshots(tmp_path):
    store, worlds = series(tmp_path, [('a', False), ('b', True)])
    before = chunk_rows(store, 'region/r.0.0.mca')
    result = json.loads(cli('--store', str(store), 'remove', '--path', 'dimensions/', '--json').stdout)
    assert result['removed'], result
    # Snapshot 0 still names the old path's versions: none of them go.
    assert chunk_rows(store, 'region/r.0.0.mca') <= before
    restores_exactly(store, tmp_path, worlds, lambda i, rel: rel.startswith('dimensions/'))


def test_an_old_path_back_beside_its_moved_copy_is_stored_apart(tmp_path):
    store = tmp_path / 'store'
    worlds = {}
    for index, (side, moved) in enumerate([('a', False), ('b', True), ('b', True)]):
        world = tmp_path / f'world-{index}'
        write(world, side, moved)
        if index == 2:
            # An older game opening the world again writes the old path anew.
            old = tmp_path / 'old'
            write(old, 'a', False)
            shutil.copytree(old / 'region', world / 'region')
        worlds[index] = world
        live = tmp_path / 'live'
        if live.exists():
            shutil.rmtree(live)
        shutil.copytree(world, live)
        backup(store, live)
    regions = payload(store, 2)['regions']
    assert regions['region/r.0.0.mca']['_rows'] == 'region/r.0.0.mca#2'
    assert regions['dimensions/minecraft/overworld/region/r.0.0.mca']['_rows'] == 'region/r.0.0.mca'
    restores_exactly(store, tmp_path, worlds)
