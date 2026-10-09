"""Chunk range backups (Java engine): a snapshot that stores only a rectangle of chunks
and lists the rest of the world as in the snapshot before it. Also notes and who made a
backup, which list --json shows."""
import json
import shutil
import struct

import pytest

from compare_worlds import _chunks
from test_chunk_restore import VERSION, java_cli
from test_end_to_end import dragonbackup as python_cli, write_world


@pytest.fixture(autouse=True)
def _needs_java():
    from java_parity import CLI_JAR
    if not CLI_JAR.exists():
        pytest.skip('Java CLI not built')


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
    proc = java_cli('--store', str(store), 'list', '--json')
    assert proc.returncode == 0, proc.stderr
    return {s['version']: s for s in json.loads(proc.stdout)}


def in_range(coord, region):
    x = coord[0] + (32 if region == 'r.1.0.mca' else 0)
    return 30 <= x <= 35 and coord[1] <= 1


def test_chunk_range_backup(tmp_path):
    store, world, old = tmp_path / 'store', tmp_path / 'world', tmp_path / 'old'
    write_world(world, VERSION, 'a')
    write_world(old, VERSION, 'a')
    assert java_cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    shutil.rmtree(world)
    write_world(world, VERSION, 'b')

    # The range spans two region files; in world b, chunk 32,0 (r.1.0's first) is gone. The
    # mods back up a copy of only those chunks and validate the snapshot against it.
    chunks = tmp_path / 'chunks'
    copy_range(world, chunks, 30, 0, 35, 1)
    proc = java_cli('mod-backup', '--world-path', str(world), '--store-path', str(store), '--restore-path', str(chunks),
                    '--from=30,0', '--to=35,1', '--dimension', 'region', '--validate', '--note=portal area',
                    '--initiated-by=player', '--initiated-by-name=Alex')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    entry = listing(store)[1]
    assert entry['chunk_range'] == {'region_dir': 'region', 'from': [30, 0], 'to': [35, 1], 'base_snapshot': 0}
    assert entry['note'] == 'portal area' and entry['initiated_by'] == {'kind': 'player', 'name': 'Alex'}

    # Restored whole (either engine), it is snapshot 0 with the range's chunks from world b,
    # and validate checks that whole world.
    reference = tmp_path / 'reference'
    write_world(reference, VERSION, 'a')
    for cli in (java_cli, python_cli):
        out = tmp_path / f'whole-{cli.__name__}'
        proc = cli('--store', str(store), 'restore', '1', str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        for name in ('r.0.0.mca', 'r.1.0.mca'):
            restored, new, a = (_chunks(w / 'region' / name) for w in (out, world, reference))
            for coord in set(restored) | set(new) | set(a):
                assert restored.get(coord) == (new if in_range(coord, name) else a).get(coord), (cli, name, coord)
        assert java_cli('--store', str(store), 'validate', '1', str(out)).returncode == 0
    assert java_cli('--store', str(store), 'validate', '1', str(world)).returncode != 0, 'outside the range it is snapshot 0'

    # Its chunks go back into a world with restore-chunks; a request beyond it is warned about.
    proc = java_cli('--store', str(store), 'restore-chunks', '1', str(old), '--from', '30,0', '--to', '35,1')
    assert proc.returncode == 0, proc.stderr
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        restored, new, a = (_chunks(w / 'region' / name) for w in (old, world, reference))
        for coord in set(restored) | set(new) | set(a):
            assert restored.get(coord) == (new if in_range(coord, name) else a).get(coord), (name, coord)
    proc = java_cli('--store', str(store), 'restore-chunks', '1', str(old), '--from', '0,0', '--to', '35,1', '--dry-run')
    assert proc.returncode == 0 and 'chunk range backup' in proc.stderr

    # The next full backup is based on it and restores exactly.
    proc = java_cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stderr
    assert java_cli('--store', str(store), 'validate', '2', str(world)).returncode == 0
    out = tmp_path / 'out'
    proc = java_cli('--store', str(store), 'restore', '2', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        assert _chunks(out / 'region' / name) == _chunks(world / 'region' / name)

    # The command line's backup makes chunk range backups too (block coordinates here).
    proc = java_cli('--store', str(store), 'backup', str(world), '--blocks', '--from', '0,0', '--to', '15,15')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert listing(store)[3]['chunk_range'] == {'region_dir': 'region', 'from': [0, 0], 'to': [0, 0], 'base_snapshot': 2}


def test_notes_can_be_changed(tmp_path):
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    assert java_cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    assert listing(store)[0]['note'] is None
    assert java_cli('--store', str(store), 'note', 'latest', 'before', 'the', 'raid').returncode == 0
    assert listing(store)[0]['note'] == 'before the raid'
    assert java_cli('--store', str(store), 'note', '0', '--note=-- keep --').returncode == 0
    assert listing(store)[0]['note'] == '-- keep --'
    assert java_cli('--store', str(store), 'note', '0').returncode == 0
    assert listing(store)[0]['note'] is None


def test_prepared_chunk_restore_is_applied_to_the_closed_world(tmp_path):
    """The mods prepare a chunk restore while the world runs and record it as
    "prepared_chunks"; once the world is closed, complete-restore-swap puts the snapshot's
    chunks into the live world, keeping everything outside the range as saved."""
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    assert java_cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    shutil.rmtree(world)
    write_world(world, VERSION, 'b')
    before = {name: _chunks(world / 'region' / name) for name in ('r.0.0.mca', 'r.1.0.mca')}
    state = tmp_path / 'restore-state.json'
    state.write_text(json.dumps({
        'status': 'prepared_chunks', 'live_world_path': str(world), 'chunk_restore_target': str(world),
        'store_path': str(store), 'rollback_world_path': str(tmp_path / 'rollback'), 'snapshot_version': 0,
        'chunks_from': [30, 0], 'chunks_to': [35, 1], 'dimension': 'overworld', 'force': False}))
    proc = java_cli('complete-restore-swap', '--state-file', str(state))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert json.loads(state.read_text())['status'] == 'swapped'
    reference = tmp_path / 'reference'
    write_world(reference, VERSION, 'a')
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        now, a = _chunks(world / 'region' / name), _chunks(reference / 'region' / name)
        for coord in set(now) | set(a) | set(before[name]):
            assert now.get(coord) == (a if in_range(coord, name) else before[name]).get(coord), (name, coord)
    assert (tmp_path / 'rollback' / 'region' / 'r.1.0.mca').exists(), 'the original region files are kept'
