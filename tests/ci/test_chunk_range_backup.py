"""Chunk range backups: a snapshot that stores only a rectangle of chunks
and lists the rest of the world as in the snapshot before it. Also notes and who made a
backup, which list --json shows."""
import json
import os
import shutil
import struct


from compare_worlds import _chunks
from conftest import cli
from mcdata.region import RegionFileWriter
from test_chunk_restore import VERSION
from test_end_to_end import write_world


def copy_range(world, dest, x1, z1, x2, z2, folder='region'):
    """Copies only the chunks x1..x2, z1..z2 of a region folder, keeping their timestamps
    (what the mods copy while saving is paused)."""
    for rx in range(x1 >> 5, (x2 >> 5) + 1):
        for rz in range(z1 >> 5, (z2 >> 5) + 1):
            src = world / folder / f'r.{rx}.{rz}.mca'
            if not src.exists() or src.stat().st_size < 8192:
                continue
            data = src.read_bytes()
            header, stamps, body = bytearray(4096), bytearray(4096), bytearray()
            for lz in range(32):
                for lx in range(32):
                    x, z, i = rx * 32 + lx, rz * 32 + lz, lx + lz * 32
                    loc = struct.unpack_from('>I', data, i * 4)[0]
                    if not (x1 <= x <= x2 and z1 <= z <= z2) or loc >> 8 == 0:
                        continue
                    start = (loc >> 8) * 4096
                    length = struct.unpack_from('>I', data, start)[0]
                    chunk = data[start:start + 4 + length]
                    sectors = -(-len(chunk) // 4096)
                    struct.pack_into('>I', header, i * 4, ((2 + len(body) // 4096) << 8) | sectors)
                    stamps[i * 4:i * 4 + 4] = data[4096 + i * 4:4096 + i * 4 + 4]
                    body += chunk + bytes(sectors * 4096 - len(chunk))
            if body:
                (dest / folder).mkdir(parents=True, exist_ok=True)
                (dest / folder / src.name).write_bytes(bytes(header + stamps + body))


def listing(store):
    proc = cli('--store', str(store), 'list', '--json')
    assert proc.returncode == 0, proc.stderr
    return {s['version']: s for s in json.loads(proc.stdout)}


def in_range(coord, region):
    x = coord[0] + (32 if region == 'r.1.0.mca' else 0)
    return 30 <= x <= 35 and coord[1] <= 1


def test_chunk_range_backup(tmp_path):
    store, world, old = tmp_path / 'store', tmp_path / 'world', tmp_path / 'old'
    write_world(world, VERSION, 'a')
    write_world(old, VERSION, 'a')
    assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    shutil.rmtree(world)
    write_world(world, VERSION, 'b')

    # The range spans two region files; in world b, chunk 32,0 (r.1.0's first) is gone. The
    # mods back up a copy of only those chunks and validate the snapshot against it.
    chunks = tmp_path / 'chunks'
    copy_range(world, chunks, 30, 0, 35, 1)
    proc = cli('mod-backup', '--world-path', str(world), '--store-path', str(store), '--restore-path', str(chunks),
                    '--from=30,0', '--to=35,1', '--dimension', 'region', '--validate', '--note=portal area',
                    '--initiated-by=player', '--initiated-by-name=Alex')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    entry = listing(store)[1]
    assert entry['chunk_range'] == {'region_dir': 'region', 'from': [30, 0], 'to': [35, 1], 'base_snapshot': 0}
    assert entry['note'] == 'portal area' and entry['initiated_by'] == {'kind': 'player', 'name': 'Alex'}

    # Restored whole, it is snapshot 0 with the range's chunks from world b,
    # and validate checks that whole world.
    reference = tmp_path / 'reference'
    write_world(reference, VERSION, 'a')
    out = tmp_path / 'whole'
    proc = cli('--store', str(store), 'restore', '1', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        restored, new, a = (_chunks(w / 'region' / name) for w in (out, world, reference))
        for coord in set(restored) | set(new) | set(a):
            assert restored.get(coord) == (new if in_range(coord, name) else a).get(coord), (name, coord)
    assert cli('--store', str(store), 'validate', '1', str(out)).returncode == 0
    assert cli('--store', str(store), 'validate', '1', str(world)).returncode != 0, 'outside the range it is snapshot 0'

    # Its chunks go back into a world with restore-chunks; a request beyond it is warned about.
    proc = cli('--store', str(store), 'restore-chunks', '1', str(old), '--from', '30,0', '--to', '35,1')
    assert proc.returncode == 0, proc.stderr
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        restored, new, a = (_chunks(w / 'region' / name) for w in (old, world, reference))
        for coord in set(restored) | set(new) | set(a):
            assert restored.get(coord) == (new if in_range(coord, name) else a).get(coord), (name, coord)
    proc = cli('--store', str(store), 'restore-chunks', '1', str(old), '--from', '0,0', '--to', '35,1', '--dry-run')
    assert proc.returncode == 0 and 'chunk range backup' in proc.stderr

    # The next full backup is based on it and restores exactly.
    proc = cli('--store', str(store), 'backup', str(world), '--no-game-folder')
    assert proc.returncode == 0, proc.stderr
    assert cli('--store', str(store), 'validate', '2', str(world)).returncode == 0
    out = tmp_path / 'out'
    proc = cli('--store', str(store), 'restore', '2', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        assert _chunks(out / 'region' / name) == _chunks(world / 'region' / name)

    # The command line's backup makes chunk range backups too (block coordinates here).
    proc = cli('--store', str(store), 'backup', str(world), '--blocks', '--from', '0,0', '--to', '15,15')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert listing(store)[3]['chunk_range'] == {'region_dir': 'region', 'from': [0, 0], 'to': [0, 0], 'base_snapshot': 2}


def test_a_chunk_range_backup_does_not_count_earlier_private_files(tmp_path):
    """It names the private section of the snapshot before it, which added nothing now."""
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    (world / 'playerdata').mkdir()
    (world / 'playerdata' / 'player.dat').write_bytes(os.urandom(500_000))
    private = ('--no-game-folder', '--private', 'playerdata/')
    proc = cli('--store', str(store), 'backup', str(world), *private)
    assert proc.returncode == 0, proc.stderr
    chunks, notify = tmp_path / 'chunks', tmp_path / 'notify.json'
    copy_range(world, chunks, 0, 0, 0, 0)
    proc = cli('mod-backup', '--world-path', str(world), '--store-path', str(store), '--restore-path', str(chunks), '--from=0,0', '--to=0,0',
               '--dimension', 'region', '--validate', '--notify-failure-path', str(notify))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    first, second = (listing(store)[v] for v in (0, 1))
    assert first['private_new_size'] >= 500_000 and first['total_new_size'] > first['private_new_size']
    assert second['private_new_size'] == 0 and second['total_new_size'] < 100_000, second
    assert json.loads(notify.read_text())['snapshot_added_size'] == second['total_new_size']


def shifted_world(source, dest):
    """A third version of a world: each chunk of source holds its neighbour's data (x + 1),
    with newer timestamps, so it differs from both corpus versions almost everywhere."""
    shutil.copytree(source, dest)
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        chunks = _chunks(source / 'region' / name, exact=True)
        writer = RegionFileWriter(dest / 'region' / name)
        for (x, z) in chunks:
            if ((x + 1) % 32, z) in chunks:
                writer.add_chunk(x, z, chunks[((x + 1) % 32, z)], timestamp=1800000000 + x * 7 + z)
        writer.finalize()


def test_stacked_chunk_range_backups_restore_whole(tmp_path):
    """Range backups stack like full backups: restored whole, the second of two range backups
    on top of a full one has its own range from itself, the first's range (where they do not
    overlap) from the first, and everything else from the full backup."""
    store, world = tmp_path / 'store', tmp_path / 'world'
    versions = {side: tmp_path / side for side in 'ab'}
    for side, path in versions.items():
        write_world(path, VERSION, side)
    shifted_world(versions['b'], tmp_path / 'c')
    versions['c'] = tmp_path / 'c'

    def backup(side, *args):
        if world.exists():
            shutil.rmtree(world)
        shutil.copytree(versions[side], world)
        proc = cli('--store', str(store), 'backup', str(world), '--no-game-folder', *args)
        assert proc.returncode == 0, proc.stdout + proc.stderr

    # Chunks 26..35 from world b, then 31..40 from world c; both cross from r.0.0 into r.1.0,
    # and world b and c lack some chunks of r.1.0 the others have.
    backup('a')
    backup('b', '--from', '26,0', '--to', '35,1')
    backup('c', '--from', '31,0', '--to', '40,0')
    snapshots = listing(store)
    assert snapshots[1]['chunk_range']['base_snapshot'] == 0
    assert snapshots[2]['chunk_range'] == {'region_dir': 'region', 'from': [31, 0], 'to': [40, 0], 'base_snapshot': 1}

    def expected(name, coord, layers):
        x = coord[0] + (32 if name == 'r.1.0.mca' else 0)
        for side, (x1, z1, x2, z2) in layers:
            if x1 <= x <= x2 and z1 <= coord[1] <= z2:
                return side
        return 'a'

    second = [('c', (31, 0, 40, 0)), ('b', (26, 0, 35, 1))]
    cases = {1: second[1:], 2: second}
    reference = {side: {name: _chunks(path / 'region' / name) for name in ('r.0.0.mca', 'r.1.0.mca')}
                 for side, path in versions.items()}
    for version, layers in cases.items():
        out = tmp_path / f'restored-{version}'
        proc = cli('--store', str(store), 'restore', str(version), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        sides = set()
        for name in ('r.0.0.mca', 'r.1.0.mca'):
            restored = _chunks(out / 'region' / name)
            coords = set(restored).union(*(reference[side][name] for side in 'abc'))
            for coord in coords:
                side = expected(name, coord, layers)
                sides.add(side)
                assert restored.get(coord) == reference[side][name].get(coord), (version, name, coord, side)
        assert sides == {'a'} | {side for side, _ in layers}, (version, sides)
        assert cli('--store', str(store), 'validate', str(version), str(out)).returncode == 0

    # A full backup on top of them is the world itself again.
    backup('c')
    out = tmp_path / 'restored-3'
    assert cli('--store', str(store), 'restore', '3', str(out)).returncode == 0
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        assert _chunks(out / 'region' / name) == reference['c'][name]


def test_notes_can_be_changed(tmp_path):
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    assert listing(store)[0]['note'] is None
    assert cli('--store', str(store), 'note', 'latest', 'before', 'the', 'raid').returncode == 0
    assert listing(store)[0]['note'] == 'before the raid'
    assert cli('--store', str(store), 'note', '0', '--note=-- keep --').returncode == 0
    assert listing(store)[0]['note'] == '-- keep --'
    assert cli('--store', str(store), 'note', '0').returncode == 0
    assert listing(store)[0]['note'] is None


def test_prepared_chunk_restore_is_applied_to_the_closed_world(tmp_path):
    """The mods prepare a chunk restore while the world runs and record it as
    "prepared_chunks"; once the world is closed, complete-restore-swap puts the snapshot's
    chunks into the live world, keeping everything outside the range as saved."""
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    shutil.rmtree(world)
    write_world(world, VERSION, 'b')
    before = {name: _chunks(world / 'region' / name) for name in ('r.0.0.mca', 'r.1.0.mca')}
    state = tmp_path / 'restore-state.json'
    state.write_text(json.dumps({
        'status': 'prepared_chunks', 'live_world_path': str(world), 'chunk_restore_target': str(world),
        'store_path': str(store), 'rollback_world_path': str(tmp_path / 'rollback'), 'snapshot_version': 0,
        'chunks_from': [30, 0], 'chunks_to': [35, 1], 'dimension': 'overworld', 'force': False}))
    proc = cli('complete-restore-swap', '--state-file', str(state))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert json.loads(state.read_text())['status'] == 'swapped'
    reference = tmp_path / 'reference'
    write_world(reference, VERSION, 'a')
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        now, a = _chunks(world / 'region' / name), _chunks(reference / 'region' / name)
        for coord in set(now) | set(a) | set(before[name]):
            assert now.get(coord) == (a if in_range(coord, name) else before[name]).get(coord), (name, coord)
    assert (tmp_path / 'rollback' / 'region' / 'r.1.0.mca').exists(), 'the original region files are kept'

    # Cut short and run again at the next start: the copies of the originals stay the originals.
    original = (tmp_path / 'rollback' / 'region' / 'r.1.0.mca').read_bytes()
    data = json.loads(state.read_text())
    state.write_text(json.dumps(dict(data, status='swapping', swap_of='prepared_chunks', swap_entry=0, swap_step='preserve')))
    proc = cli('complete-restore-swap', '--state-file', str(state))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert json.loads(state.read_text())['status'] == 'swapped'
    assert (tmp_path / 'rollback' / 'region' / 'r.1.0.mca').read_bytes() == original
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        now, a = _chunks(world / 'region' / name), _chunks(reference / 'region' / name)
        for coord in set(now) | set(a) | set(before[name]):
            assert now.get(coord) == (a if in_range(coord, name) else before[name]).get(coord), (name, coord)
