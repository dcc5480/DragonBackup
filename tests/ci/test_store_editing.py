"""Finding and removing data in a store: `find` searches every stored chunk and file
version, rebuilt through its diffs, for a text or a player's UUID in each form it is
written; `remove` takes files and region files out of snapshots and erases every stored
version no snapshot names, storing whole what was built on them."""
import gzip
import json
import os
import shutil
import sqlite3
import sys
import tempfile
import uuid as uuidlib
from pathlib import Path

import pytest
from conftest import CORPUS, cli, manifest, payload

from compare_worlds import compare
from mcdata.chunks import compress_chunk_payload, decompress_chunk_blob
from mcdata.nbt import Int, IntArray, Long, parse_nbt, serialize_nbt
from mcdata.region import RegionFileWriter

PLAYER = uuidlib.UUID('0f3b9c2e-1111-2222-3333-444455556666')
OTHER = uuidlib.UUID('99999999-8888-7777-6666-555544443333')


def ints(u):
    v = u.int
    return [((v >> s) & 0xFFFFFFFF) - (1 << 32 if (v >> s) & 0x80000000 else 0) for s in (96, 64, 32, 0)]


def longs(u):
    return [Long(x - (1 << 64) if x >= 1 << 63 else x) for x in (u.int >> 64, u.int & ((1 << 64) - 1))]


def chunk_with_owner(owner, stamp):
    """A real 1.21.11 chunk with a compound naming owner as an int array (as a tamed animal
    does), saved at time stamp."""
    source = sorted((CORPUS / '1.21.11' / 'chunks').glob('region_*.bin'))[0].read_bytes()
    name, root = parse_nbt(decompress_chunk_blob(source), compressed=False)
    root['LastUpdate'] = Long(stamp)
    root['dragonbackup_test_pet'] = {'id': 'minecraft:wolf', 'Owner': IntArray(ints(owner)), 'Age': Int(stamp)}
    return compress_chunk_payload(serialize_nbt(name, root, compress=False), source[4])


def write_world(root, step):
    region = RegionFileWriter(root / 'region' / 'r.0.0.mca')
    region.add_chunk(0, 0, chunk_with_owner(PLAYER, 100 + step), timestamp=1700000000 + step)
    region.add_chunk(1, 0, chunk_with_owner(OTHER, 100), timestamp=1700000000)
    region.finalize()
    most, least = longs(PLAYER)
    level = {'Data': {'LevelName': 'test', 'Time': Long(step), 'Player': {'UUIDMost': most, 'UUIDLeast': least}}}
    (root / 'level.dat').write_bytes(gzip.compress(serialize_nbt('', level, compress=False)))
    (root / 'playerdata').mkdir(exist_ok=True)
    (root / 'playerdata' / f'{PLAYER}.dat').write_bytes(
        gzip.compress(serialize_nbt('', {'UUID': IntArray(ints(PLAYER)), 'XpLevel': Int(step)}, compress=False)))
    (root / 'logs').mkdir(exist_ok=True)
    (root / 'logs' / 'latest.log').write_text(''.join(f'[12:00:0{i}] UUID of player Alex is {PLAYER}\n' for i in range(step + 1)))
    (root / 'notes.txt').write_text('nothing here\n')


def backed_up(tmp_path, steps=2, write=None):
    """Backs up the world as each step writes it; returns the store and a copy of each step."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    copies = []
    for step in range(steps):
        (write or write_world)(world, step)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        copies.append(tmp_path / f'step-{step}')
        shutil.copytree(world, copies[-1])
    return store, copies


def find(store, *args):
    proc = cli('--store', str(store), 'find', *map(str, args), '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return json.loads(proc.stdout)


def test_find_a_uuid_in_every_form_and_version(tmp_path):
    store, _ = backed_up(tmp_path)
    result = find(store, PLAYER)
    found = {(m['kind'], m.get('region', m.get('path')), m.get('chunk'), m['version']): (m['where'], m['snapshots'])
             for m in result['matches']}
    # The chunk with the player's pet, in both versions (the second a diff that inherits it).
    assert found[('chunk', 'region/r.0.0.mca', '0,0', 0)] == (['dragonbackup_test_pet.Owner'], [0, 0])
    assert found[('chunk', 'region/r.0.0.mca', '0,0', 1)] == (['dragonbackup_test_pet.Owner'], [1, 1])
    assert ('chunk', 'region/r.0.0.mca', '1,0', 0) not in found, "another player's pet"
    assert found[('file', 'level.dat', None, 0)][0] == ['Data.Player.UUIDMost/Least']
    assert found[('file', f'playerdata/{PLAYER}.dat', None, 1)][0] == ['(name)', 'UUID']
    assert found[('file', 'logs/latest.log', None, 1)][0] == ['(bytes)']
    assert not any(k[1] == 'notes.txt' for k in found)
    # Without dashes and in capitals it is the same UUID.
    assert len(find(store, PLAYER.hex.upper())['matches']) == len(result['matches'])


def test_find_a_text(tmp_path):
    store, _ = backed_up(tmp_path, steps=1)
    matches = find(store, 'player alex', '--ignore-case')['matches']
    assert [(m['path'], m['where']) for m in matches] == [('logs/latest.log', ['(bytes)'])]
    assert find(store, 'player alex')['matches'] == [], 'case matters unless --ignore-case'


# ---------------------------------------------------------------------------------------
# remove


def remove(store, *args, ok=True):
    proc = cli('--store', str(store), 'remove', *map(str, args), '--json')
    if ok:
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return json.loads(proc.stdout)
    return proc


def restores_as(store, tmp_path, copies, gone):
    """Every snapshot restores exactly as its world was, without the paths gone(index, rel)."""
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, world in enumerate(copies):
        out = Path(tempfile.mkdtemp(dir=tmp_path)) / 'restored'
        proc = cli('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(world, out, exact=True,
                                    skip=lambda p, i=index, w=world: gone(i, p.relative_to(w).as_posix()))
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'


def stored_bytes(store):
    """Everything on disk a copy of the store holds, payloads decompressed (not private/)."""
    data = b''
    for p in sorted(store.rglob('*')):
        if p.is_file() and 'private' not in p.relative_to(store).parts:
            data += gzip.decompress(p.read_bytes()) if p.name.endswith('.gz') else p.read_bytes()
    return data


def test_removing_a_players_files_erases_them(tmp_path):
    store, copies = backed_up(tmp_path, steps=3)
    player_file = f'playerdata/{PLAYER}.dat'
    assert player_file.encode() in stored_bytes(store)
    result = remove(store, '--path', player_file, '--path', 'logs/', '--note', 'player asked')
    assert result['removed'] == {str(i): ['logs/latest.log', player_file] for i in range(3)}
    assert result['file_versions_deleted'] == 6 and result['stored_whole'] == 0
    for index in range(3):
        files = payload(store, index)['other_files']
        assert player_file not in files and 'logs/latest.log' not in files and 'level.dat' in files
        assert manifest(store, index)['edits'][-1]['action'] == 'removed'
        edit = manifest(store, index)['edits'][-1]
        assert edit['paths_removed'] == 2 and edit['note'] == 'player asked'
    # Gone from the database, its write-ahead log and every payload, by name and content.
    assert player_file.encode() not in stored_bytes(store)
    assert not any(m['kind'] == 'file' and m['path'] != 'level.dat' for m in find(store, PLAYER)['matches'])
    assert find(store, 'UUID of player')['matches'] == []
    restores_as(store, tmp_path, copies, lambda i, rel: rel == player_file or rel.startswith('logs/'))


def test_removing_from_some_snapshots_keeps_what_the_others_name(tmp_path):
    """The log only grew, so each version is an append diff of the one before: removing the
    first two stores the third whole."""
    store, copies = backed_up(tmp_path, steps=3)
    result = remove(store, '--path', 'logs/', '--snapshots', '0-1')
    assert sorted(result['removed']) == ['0', '1']
    assert result['file_versions_deleted'] == 2 and result['stored_whole'] == 1
    assert 'logs/latest.log' in payload(store, 2)['other_files']
    restores_as(store, tmp_path, copies, lambda i, rel: i < 2 and rel.startswith('logs/'))
    assert len(find(store, 'UUID of player')['matches']) == 1, 'the version snapshot 2 names'


def test_a_version_with_the_same_content_is_stored_whole(tmp_path):
    content = os.urandom(8192)

    def write(world, step):
        write_world(world, step)
        (world / 'maps').mkdir(exist_ok=True)
        (world / 'maps' / ('original.bin' if step == 0 else 'copy.bin')).write_bytes(content)
        if step == 1:
            (world / 'maps' / 'original.bin').unlink()

    store, copies = backed_up(tmp_path, steps=2, write=write)
    result = remove(store, '--path', 'maps/original.bin')
    assert result['file_versions_deleted'] == 1 and result['stored_whole'] == 1
    restores_as(store, tmp_path, copies, lambda i, rel: rel == 'maps/original.bin')


def test_a_renamed_log_built_on_a_removed_one_is_stored_whole(tmp_path):
    """A log renamed on a restart with lines added is an append diff of the other file."""
    lines = b''.join(b'[12:00:00] line %d of a long log\n' % i for i in range(40000))

    def write(world, step):
        write_world(world, step)
        if step == 0:
            (world / 'logs' / 'server.log').write_bytes(lines)
        else:
            (world / 'logs' / 'server.log').unlink()
            (world / 'logs' / 'server-1.log').write_bytes(lines + b'[12:00:01] stopping\n')

    store, copies = backed_up(tmp_path, steps=2, write=write)
    result = remove(store, '--path', 'logs/server.log')
    assert result['file_versions_deleted'] == 1 and result['stored_whole'] == 1
    restores_as(store, tmp_path, copies, lambda i, rel: rel == 'logs/server.log')


def _corpus_pair():
    a = sorted((CORPUS / '26.3' / 'pairs').glob('*.a.bin'))[0]
    return a.read_bytes(), a.with_name(a.name.replace('.a.bin', '.b.bin')).read_bytes()


def write_nether(world, step):
    write_world(world, step)
    region = RegionFileWriter(world / 'DIM-1' / 'region' / 'r.0.0.mca')
    region.add_chunk(0, 0, _corpus_pair()[min(step, 1)], timestamp=1700000000 + step)
    region.finalize()


def test_removing_region_files(tmp_path):
    store, copies = backed_up(tmp_path, steps=2, write=write_nether)
    assert payload(store, 1)['regions']['DIM-1/region/r.0.0.mca']['0,0'] == 'D:1:0', 'a diff of version 0'
    result = remove(store, '--path', 'DIM-1/', '--snapshots', '0')
    assert result['chunk_versions_deleted'] == 1 and result['stored_whole'] == 1
    assert 'DIM-1/region/r.0.0.mca' not in payload(store, 0)['regions']
    restores_as(store, tmp_path, copies, lambda i, rel: i == 0 and rel.startswith('DIM-1/'))

    result = remove(store, '--path', 'DIM-1/')
    assert result['chunk_versions_deleted'] == 1 and result['region_rows_deleted'] >= 1
    conn = sqlite3.connect(store / 'store.db')
    assert conn.execute("SELECT count(*) FROM regions WHERE path LIKE 'DIM-1/%'").fetchone() == (0,)
    conn.close()
    restores_as(store, tmp_path, copies, lambda i, rel: rel.startswith('DIM-1/'))


def test_a_large_file_built_on_a_removed_version_is_stored_in_parts(tmp_path):
    big = bytes(range(256)) * (65 * 4096)   # 65 MiB: stored in parts

    def write(world, step):
        write_world(world, step)
        (world / 'big.bin').write_bytes(big + b'more' * step)

    store, copies = backed_up(tmp_path, steps=2, write=write)
    result = remove(store, '--path', 'big.bin', '--snapshots', '0')
    assert result['file_versions_deleted'] == 1 and result['stored_whole'] == 1
    restores_as(store, tmp_path, copies, lambda i, rel: i == 0 and rel == 'big.bin')


def test_a_dry_run_changes_nothing(tmp_path):
    store, _ = backed_up(tmp_path)
    before = {p: p.read_bytes() for p in store.rglob('*') if p.is_file() and 'private' not in p.parts}
    result = remove(store, '--path', 'logs/', '--dry-run')
    assert result['dry_run'] and result['file_versions_deleted'] == 2
    assert {p: p.read_bytes() for p in store.rglob('*') if p.is_file() and 'private' not in p.parts} == before


def test_removing_nothing_and_bad_snapshots(tmp_path):
    store, copies = backed_up(tmp_path)
    assert remove(store, '--path', 'no-such-file')['removed'] == {}
    assert remove(store, '--path', 'logs/', '--snapshots', '7', ok=False).returncode != 0
    assert remove(store, ok=False).returncode != 0
    restores_as(store, tmp_path, copies, lambda i, rel: False)


@pytest.mark.skipif(sys.platform == 'win32', reason='POSIX record locks')
def test_remove_waits_for_no_backup(tmp_path):
    import fcntl
    store, _ = backed_up(tmp_path, steps=1)
    with open(store / 'write.lock', 'w') as lock:
        fcntl.lockf(lock, fcntl.LOCK_EX)
        proc = remove(store, '--path', 'logs/', ok=False)
    assert proc.returncode != 0 and 'backup is writing' in proc.stdout + proc.stderr
