"""Finding and removing data in a store: `find` searches every stored chunk and file
version, rebuilt through its diffs, for a text or a player's UUID in each form it is
written; `remove` takes files and region files out of snapshots and erases every stored
version no snapshot names, storing whole what was built on them."""
import gzip
import json
import os
import random
import shutil
import sqlite3
import sys
import tempfile
import time
import uuid as uuidlib
import zlib
from pathlib import Path

import pytest
from conftest import CORPUS, cli, manifest, payload, unhold

from compare_worlds import compare
from java_cli import run_with_engine
from mcdata.chunks import decompress_chunk_blob, engine_reproducible_chunk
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
    return engine_reproducible_chunk(serialize_nbt(name, root, compress=False), source[4])


def write_world(root, step, player=PLAYER, name='Alex'):
    region = RegionFileWriter(root / 'region' / 'r.0.0.mca')
    region.add_chunk(0, 0, chunk_with_owner(player, 100 + step), timestamp=1700000000 + step)
    region.add_chunk(1, 0, chunk_with_owner(OTHER, 100), timestamp=1700000000)
    region.finalize()
    most, least = longs(player)
    level = {'Data': {'LevelName': 'test', 'Time': Long(step), 'Player': {'UUIDMost': most, 'UUIDLeast': least}}}
    (root / 'level.dat').write_bytes(gzip.compress(serialize_nbt('', level, compress=False), mtime=0))
    (root / 'playerdata').mkdir(exist_ok=True)
    for old in (root / 'playerdata').glob('*.dat'):
        old.unlink()
    (root / 'playerdata' / f'{player}.dat').write_bytes(
        gzip.compress(serialize_nbt('', {'UUID': IntArray(ints(player)), 'XpLevel': Int(step)}, compress=False), mtime=0))
    (root / 'logs').mkdir(exist_ok=True)
    (root / 'logs' / 'latest.log').write_text(''.join(f'[12:00:0{i}] UUID of player {name} is {player}\n' for i in range(step + 1)))
    (root / 'logs' / '2026-10-01-1.log.gz').write_bytes(gzip.compress(f'[11:00:00] {name} joined ({player})\n'.encode(), mtime=0))
    (root / 'notes.txt').write_text('nothing here\n')


# The logs and the player's file stay in the store itself ("!?"), where these tests look;
# test_private_store checks that the editing commands reach the private section too.
PUBLIC = '!?*.log\n!?*.log.gz\n!?/playerdata/\n'


def backed_up(tmp_path, steps=2, write=None):
    """Backs up the world as each step writes it; returns the store and a copy of each step."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    rules = tmp_path / 'public.txt'
    rules.write_text(PUBLIC)
    copies = []
    for step in range(steps):
        (write or write_world)(world, step)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment', '--policy-file', str(rules))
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
    assert result['removed'] == {str(i): ['logs/2026-10-01-1.log.gz', 'logs/latest.log', player_file] for i in range(3)}
    assert result['file_versions_deleted'] == 7 and result['stored_whole'] == 0
    for index in range(3):
        files = payload(store, index)['other_files']
        assert player_file not in files and 'logs/latest.log' not in files and 'level.dat' in files
        assert manifest(store, index)['edits'][-1]['action'] == 'removed'
        edit = manifest(store, index)['edits'][-1]
        assert edit['paths_removed'] == 3 and edit['note'] == 'player asked'
    # Gone from the database, its write-ahead log and every payload, by name and content.
    assert player_file.encode() not in stored_bytes(store)
    assert not any(m['kind'] == 'file' and m['path'] != 'level.dat' for m in find(store, PLAYER)['matches'])
    assert find(store, 'UUID of player')['matches'] == []
    restores_as(store, tmp_path, copies, lambda i, rel: rel == player_file or rel.startswith('logs/'))


def test_removing_from_some_snapshots_keeps_what_the_others_name(tmp_path):
    """The log only grew, so versions 1 and 2 are append diffs of version 0: removing the
    first two leaves version 0 holding the third whole (which is then an empty diff of it),
    and version 1 an empty diff of version 0, so all keep their places."""
    store, copies = backed_up(tmp_path, steps=3)
    result = remove(store, '--path', 'logs/', '--snapshots', '0-1')
    assert sorted(result['removed']) == ['0', '1']
    assert result['file_versions_deleted'] == 0 and result['placeholders'] == 2 and result['stored_whole'] == 1, result
    assert 'logs/latest.log' in payload(store, 2)['other_files']
    restores_as(store, tmp_path, copies, lambda i, rel: i < 2 and rel.startswith('logs/'))
    matches = find(store, 'UUID of player')['matches']
    assert sorted((m['version'], m['snapshots']) for m in matches) == [(0, None), (1, None), (2, [2, 2])], \
        'all three hold what snapshot 2 names'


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
    assert result['chunk_versions_deleted'] == 0 and result['placeholders'] == 1 and result['stored_whole'] == 1, result
    assert 'DIM-1/region/r.0.0.mca' not in payload(store, 0)['regions']
    restores_as(store, tmp_path, copies, lambda i, rel: i == 0 and rel.startswith('DIM-1/'))

    result = remove(store, '--path', 'DIM-1/')
    assert result['chunk_versions_deleted'] == 2 and result['region_rows_deleted'] >= 1, result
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


def store_state(store):
    """The rows and the snapshot files (opening the store may checkpoint its log, changing
    store.db's bytes but not what it holds)."""
    conn = sqlite3.connect(store / 'store.db')
    rows = list(conn.iterdump())
    conn.close()
    files = {p: p.read_bytes() for p in (store / 'snapshots').rglob('*') if p.is_file()}
    return rows, files


def test_a_dry_run_changes_nothing(tmp_path):
    store, _ = backed_up(tmp_path)
    before = store_state(store)
    result = remove(store, '--path', 'logs/', '--dry-run')
    assert result['dry_run'] and result['file_versions_deleted'] == 3
    assert store_state(store) == before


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


# ---------------------------------------------------------------------------------------
# rewrite

NEW = uuidlib.UUID('12345678-aaaa-bbbb-cccc-1234567890ab')


def rewrite(store, *args, ok=True):
    proc = cli('--store', str(store), 'rewrite', *map(str, args), '--json')
    if ok:
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return json.loads(proc.stdout)
    return proc


def same_contents(expected, restored):
    """The worlds hold the same files with the same contents: chunks and gzip files compared
    uncompressed (the rewritten ones are compressed again)."""
    problems, summary = compare(expected, restored, skip=lambda p: p.suffix == '.dat')
    problems = [p for p in problems if not (p.startswith('extra: ') and p.endswith('.dat'))]
    assert not problems, f'{summary}: {problems[:3]}'
    names = sorted(p.relative_to(expected) for p in expected.rglob('*.dat'))
    assert names == sorted(p.relative_to(restored) for p in restored.rglob('*.dat'))
    for rel in names:
        assert gzip.decompress((expected / rel).read_bytes()) == gzip.decompress((restored / rel).read_bytes()), rel


def restore(store, tmp_path, index):
    out = Path(tempfile.mkdtemp(dir=tmp_path)) / 'restored'
    proc = cli('--store', str(store), 'restore', str(index), str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return out


def test_rewriting_a_players_uuid(tmp_path):
    store, copies = backed_up(tmp_path, steps=3)
    result = rewrite(store, PLAYER, NEW, '--note', 'player asked')
    assert result['replacement'] == str(NEW) and result['files_renamed'] == 1
    assert result['chunk_versions_rewritten'] == 3
    assert find(store, PLAYER)['matches'] == []
    found = {(m['kind'], m.get('path', m.get('region'))) for m in find(store, NEW)['matches']}
    assert found == {('chunk', 'region/r.0.0.mca'), ('file', 'level.dat'), ('file', f'playerdata/{NEW}.dat'),
                     ('file', 'logs/latest.log'), ('file', 'logs/2026-10-01-1.log.gz')}
    assert f'playerdata/{PLAYER}.dat'.encode() not in stored_bytes(store)
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index in range(3):
        expected = tmp_path / f'expected-{index}'
        expected.mkdir()
        write_world(expected, index, player=NEW)
        same_contents(expected, restore(store, tmp_path, index))
        edit = manifest(store, index)['edits'][-1]
        assert edit['action'] == 'rewritten' and edit['note'] == 'player asked'
        assert set(edit['files']) == {'level.dat', f'playerdata/{NEW}.dat', 'logs/latest.log', 'logs/2026-10-01-1.log.gz'}
        assert edit['chunks'] == {'region/r.0.0.mca': ['0,0']}
        assert str(PLAYER) not in json.dumps(manifest(store, index))
        # Validating against the world it came from leaves out what was rewritten.
        proc = cli('--store', str(store), 'validate', str(index), str(copies[index]))
        assert proc.returncode == 0, proc.stdout + proc.stderr

    # The world still has the player: the next backup stores it as it is.
    proc = cli('--store', str(store), 'backup', str(tmp_path / 'world'), '--no-environment',
               '--policy-file', str(tmp_path / 'public.txt'))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    problems, summary = compare(copies[2], restore(store, tmp_path, 3), exact=True)
    assert not problems, f'{summary}: {problems[:3]}'


def test_rewriting_a_text(tmp_path):
    store, _ = backed_up(tmp_path, steps=3)
    result = rewrite(store, 'Alex', 'Player One')
    assert result['file_versions_rewritten'] == 4 and result['stored_whole'] == 0, 'append diffs again'
    assert find(store, 'Alex')['matches'] == []
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index in range(3):
        expected = tmp_path / f'expected-{index}'
        expected.mkdir()
        write_world(expected, index, name='Player One')
        same_contents(expected, restore(store, tmp_path, index))


def test_rewriting_a_large_file_and_a_renamed_one_others_name(tmp_path):
    """A file over 64 MiB is rewritten as it streams (here with the UUID across a read
    boundary); a file renamed is renamed in the version that has its content."""
    filler = b'x' * ((1 << 20) - 10)
    big = filler + str(PLAYER).encode() + b'y' * (65 << 20)
    content = os.urandom(8192)

    def write(world, step):
        write_world(world, step)
        (world / 'big.log').write_bytes(big + b'more' * step)
        (world / 'maps').mkdir(exist_ok=True)
        (world / 'maps' / (f'{PLAYER}.bin' if step == 0 else 'copy.bin')).write_bytes(content)
        if step == 1:
            (world / 'maps' / f'{PLAYER}.bin').unlink()

    store, copies = backed_up(tmp_path, steps=2, write=write)
    result = rewrite(store, PLAYER, NEW)
    assert result['files_renamed'] == 2
    assert find(store, PLAYER)['matches'] == []
    conn = sqlite3.connect(store / 'store.db')
    parts = [zlib.decompress(d, -15) if e == 1 else d for d, e in conn.execute('SELECT data, encoding FROM file_parts')]
    conn.close()
    assert parts and not any(str(PLAYER).encode() in part for part in parts), 'the replaced parts are gone'
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index in range(2):
        out = restore(store, tmp_path, index)
        assert (out / 'big.log').read_bytes() == big.replace(str(PLAYER).encode(), str(NEW).encode()) + b'more' * index
        assert (out / 'maps' / (f'{NEW}.bin' if index == 0 else 'copy.bin')).read_bytes() == content


def test_rewrite_dry_run_and_bad_arguments(tmp_path):
    store, _ = backed_up(tmp_path)
    before = store_state(store)
    result = rewrite(store, PLAYER, 'random', '--dry-run')
    assert result['dry_run'] and result['files_renamed'] == 1 and result['chunk_versions_rewritten'] == 2
    assert store_state(store) == before
    assert rewrite(store, PLAYER, 'not-a-uuid', ok=False).returncode != 0
    assert rewrite(store, PLAYER, ok=False).returncode != 0


def test_rewrite_holds_only_the_rows_later_versions_need(tmp_path):
    """Twelve versions of a 6 MB log (append diffs) rewritten with a 96 MB heap: holding
    every version, old and new, would need over 140 MB. (It needs about 56 MB on macOS, and
    a little more than 64 on Linux CI.)"""
    lines = b''.join(b'[%06d] some long log line about nothing in particular, padding\n' % i for i in range(90000))

    def write(world, step):
        write_world(world, step)
        (world / 'logs' / 'big.log').write_bytes(str(PLAYER).encode() + b'\n' + lines + lines[:8000 * step])

    store, _ = backed_up(tmp_path, steps=12, write=write)
    proc = cli('--store', str(store), 'rewrite', str(PLAYER), str(NEW), jvm_args=('-Xmx96m',))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert find(store, PLAYER)['matches'] == []
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    out = restore(store, tmp_path, 11)
    assert (out / 'logs' / 'big.log').read_bytes() == str(NEW).encode() + b'\n' + lines + lines[:8000 * 11]


# ---------------------------------------------------------------------------------------
# placeholders, delete, compacting


def test_removing_a_version_others_are_built_on_leaves_a_placeholder(tmp_path):
    """Removing a log from snapshot 1 of 4: version 2 (an append diff of version 1) is
    computed again against a placeholder of version 1, not stored whole."""
    store, copies = backed_up(tmp_path, steps=4)
    result = remove(store, '--path', 'logs/latest.log', '--snapshots', '1')
    assert result['placeholders'] == 1 and result['recomputed'] == 1 and result['stored_whole'] == 0, result
    assert result['file_versions_deleted'] == 0
    restores_as(store, tmp_path, copies, lambda i, rel: i == 1 and rel == 'logs/latest.log')
    assert len(find(store, 'UUID of player')['matches']) == 4, 'three kept versions and the placeholder (as its base)'


def test_removing_a_chunk_version_others_are_built_on_leaves_a_placeholder(tmp_path):
    """Chunk 0,0 changes in each of 4 snapshots; version 3 is a diff of version 2. Removing
    the region file from snapshot 2 keeps version 2 as an empty diff of version 1."""
    store, copies = backed_up(tmp_path, steps=4)
    result = remove(store, '--path', 'region/', '--snapshots', '2')
    assert result['placeholders'] == 1 and result['recomputed'] == 1 and result['stored_whole'] == 0, result
    restores_as(store, tmp_path, copies, lambda i, rel: i == 2 and rel.startswith('region/'))


def test_deleting_snapshots(tmp_path):
    store, copies = backed_up(tmp_path, steps=5)
    before = find(store, PLAYER)['matches']
    result = json.loads(cli('--store', str(store), 'delete', '1-2', '--json').stdout)
    assert result['deleted'] == [1, 2] and result['stored_whole'] == 0, result
    assert sorted(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*_*.json')) == [0, 3, 4]
    assert not list((store / 'private' / 'snapshots').glob('*_1.json'))
    assert len(find(store, PLAYER)['matches']) < len(before)
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index in (0, 3, 4):
        problems, summary = compare(copies[index], restore(store, tmp_path, index), exact=True)
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'
    # The latest goes too; its number is not used again.
    assert cli('--store', str(store), 'delete', 'latest').returncode == 0
    assert cli('--store', str(store), 'backup', str(tmp_path / 'world'), '--no-environment',
               '--policy-file', str(tmp_path / 'public.txt')).returncode == 0
    assert sorted(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*_*.json')) == [0, 3, 5]
    assert cli('--store', str(store), 'delete', '9').returncode != 0, 'no such snapshot'


def row_counts(store):
    conn = sqlite3.connect(store / 'store.db')
    try:
        return {t: conn.execute(f'SELECT count(*) FROM {t}').fetchone()[0] for t in ('files', 'chunks', 'regions')}
    finally:
        conn.close()


def cut_short_remove(tmp_path, steps=3):
    """A store as a remove of the player's file leaves it when stopped after the manifests
    named their new payloads, before the old payloads and the rows went, with the record of
    the edit it leaves; and the store as the remove leaves it when it runs through."""
    store, copies = backed_up(tmp_path, steps=steps)
    player_file = f'playerdata/{PLAYER}.dat'
    done = tmp_path / 'done'
    shutil.copytree(store, done)
    remove(done, '--path', player_file)
    assert not (done / 'private' / 'unfinished-edit.json').exists(), 'gone once done'
    for part in ('snapshots', 'private/snapshots'):
        shutil.copytree(done / part, store / part, dirs_exist_ok=True)
    (store / 'private' / 'unfinished-edit.json').write_text(json.dumps(
        {'command': 'remove', 'snapshots': list(range(steps)), 'compact': True, 'paths': [player_file]}))
    assert player_file.encode() in stored_bytes(store), 'its rows and old payloads are still there'
    return store, copies, done, player_file


def payload_names(store):
    return sorted(p.name for p in (store / 'snapshots' / 'payloads').iterdir())


def named_payloads(store):
    names = set()
    for m in (store / 'snapshots').glob('*.json'):
        main = json.loads(m.read_text())
        names.update(Path(main[k]).name for k in ('payload_file', 'payload_delta_of', 'regions_file') if isinstance(main.get(k), str))
    return sorted(names)


def test_a_remove_cut_short_is_finished_by_removing_again(tmp_path):
    """Stopped after the manifests named their new payloads: no snapshot names the player's
    file, but its versions, and the old payloads naming it, are still in the store; removing
    again erases both."""
    store, copies, done, player_file = cut_short_remove(tmp_path)
    proc = cli('--store', str(store), 'list')
    assert proc.returncode == 0 and 'a remove of 1 pattern(s) from snapshot(s) [0, 1, 2] of this store was cut short' in proc.stderr, \
        proc.stderr
    result = remove(store, '--path', player_file)
    assert result['file_versions_deleted'] == 3, result
    assert player_file.encode() not in stored_bytes(store)
    assert payload_names(store) == payload_names(done)
    assert row_counts(store) == row_counts(done)
    assert not (store / 'private' / 'unfinished-edit.json').exists()
    assert 'cut short' not in cli('--store', str(store), 'list').stderr
    restores_as(store, tmp_path, copies, lambda i, rel: rel == player_file)


def test_an_edit_cut_short_is_finished_by_the_next_backup_or_edit(tmp_path):
    """Nobody need notice: the next backup finishes a remove cut short before it backs up,
    and says so; the next edit (here a remove of something else) finishes a delete cut short."""
    store, copies, done, player_file = cut_short_remove(tmp_path)
    proc = cli('--store', str(store), 'backup', str(tmp_path / 'world'), '--no-environment',
               '--policy-file', str(tmp_path / 'public.txt'))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'Finished a remove of 1 pattern(s) from snapshot(s) [0, 1, 2] first' in proc.stdout + proc.stderr, \
        proc.stdout + proc.stderr
    assert not (store / 'private' / 'unfinished-edit.json').exists()
    conn = sqlite3.connect(store / 'store.db')
    try:
        assert [r[0] for r in conn.execute('SELECT version FROM files WHERE path = ?', (player_file,))] == [3], \
            'only the new backup\'s version'
    finally:
        conn.close()
    assert set(payload_names(done)) < set(payload_names(store))

    # A delete of 2 cut short after its manifests went; finished by the next edit.
    whole = tmp_path / 'whole'
    shutil.copytree(store, whole)
    assert cli('--store', str(whole), 'delete', '2').returncode == 0
    unhold(store, 2)  # a delete lets its snapshots go before their manifests
    for p in [*(store / 'snapshots').glob('*_2.json'), *(store / 'private' / 'snapshots').glob('*_2.json')]:
        p.unlink()
    (store / 'private' / 'unfinished-edit.json').write_text(json.dumps(
        {'command': 'delete', 'snapshots': [2], 'compact': True, 'force': False}))
    result = remove(store, '--path', 'no/such/file')
    assert result['warnings'][0] == 'Finished a delete of snapshot(s) [2] first: it had been cut short', result
    assert row_counts(store) == row_counts(whole)
    # Snapshot 3's delta stays based on 2's payload (a delete that ran through gives it one of
    # its own); every payload left is one a manifest names.
    assert payload_names(store) == named_payloads(store)
    assert not (store / 'private' / 'unfinished-edit.json').exists()
    restores_as(store, tmp_path, copies[:2], lambda i, rel: rel == player_file)


def test_a_delete_cut_short_is_finished_by_deleting_again(tmp_path):
    """Stopped right after the manifests (and their private files) went: the snapshots are
    gone, what only they named is not. Deleting the same snapshots again erases it, and
    their payloads, as a delete that ran through; a number never used is still refused,
    and the next backup does not take the deleted numbers."""
    store, copies = backed_up(tmp_path, steps=5)
    whole = tmp_path / 'whole'
    shutil.copytree(store, whole)
    assert cli('--store', str(whole), 'delete', '3-4').returncode == 0
    # The cut: the next number recorded (the latest goes), then the manifests, nothing else.
    conn = sqlite3.connect(store / 'store.db')
    conn.execute("INSERT OR REPLACE INTO store_meta (key, value) VALUES ('next_version', '5')")
    conn.commit()
    conn.close()
    unhold(store, 3, 4)  # a delete lets its snapshots go before their manifests
    for p in [*(store / 'snapshots').glob('*_[34].json'), *(store / 'private' / 'snapshots').glob('*_[34].json')]:
        p.unlink()
    (store / 'private' / 'unfinished-edit.json').write_text(json.dumps(
        {'command': 'delete', 'snapshots': [3, 4], 'compact': True, 'force': False}))
    assert row_counts(store) != row_counts(whole)

    proc = cli('--store', str(store), 'delete', '3-4', '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    result = json.loads(proc.stdout)
    assert result['deleted'] == [] and result['already_deleted'] == [3, 4], result
    assert result['payloads_dropped'] == 2 and result['file_versions_deleted'] > 0, result
    assert row_counts(store) == row_counts(whole)
    assert sorted(p.name for p in (store / 'snapshots' / 'payloads').iterdir()) == \
        sorted(p.name for p in (whole / 'snapshots' / 'payloads').iterdir())
    if (whole / 'private' / 'store' / 'store.db').exists():
        assert row_counts(store / 'private' / 'store') == row_counts(whole / 'private' / 'store')
    assert not (store / 'private' / 'unfinished-edit.json').exists()
    restores_as(store, tmp_path, copies[:3], lambda i, rel: False)

    assert cli('--store', str(store), 'delete', '9').returncode != 0, 'never a snapshot'
    proc = cli('--store', str(store), 'delete', '4')
    assert proc.returncode == 0 and 'already deleted' in proc.stdout, proc.stdout + proc.stderr
    assert cli('--store', str(store), 'backup', str(tmp_path / 'world'), '--no-environment',
               '--policy-file', str(tmp_path / 'public.txt')).returncode == 0
    assert sorted(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*_*.json')) == [0, 1, 2, 5]


def killed_until_done(store, *args):
    """Runs the command, killing it (as a power cut would) a little later each time, until a
    run gets through; returns how many runs were killed with the edit under way."""
    import subprocess
    import time
    from java_cli import java_command, java_env
    record = store / 'private' / 'unfinished-edit.json'
    cut = 0
    delay = 0.2
    for _ in range(80):
        proc = subprocess.Popen([*java_command(), '-q', '--store', str(store), *args], stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, env=java_env())
        try:
            out, errs = proc.communicate(timeout=delay)
            assert proc.returncode == 0 or record.exists(), errs.decode()
            if proc.returncode == 0:
                return cut
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.communicate()
            cut += record.exists()
        delay += 0.05
        time.sleep(0.05)
    raise AssertionError('never got through')


def log_names(log):
    """The player names a write_world log gives."""
    return {line.split(' of player ')[1].split(' is ')[0] for line in log.splitlines() if ' of player ' in line}


@pytest.mark.parametrize('edit', ['delete', 'remove', 'rewrite', 'rewrite-random', 'move-private'])
def test_an_edit_killed_anywhere_is_finished_by_running_it_again(tmp_path, edit):
    """Killed at any point, an edit leaves a store whose snapshots all restore exactly; run
    again until it gets through, it leaves the rows a run that was not stopped leaves (the
    versions built on deleted ones computed again, once). A rewrite's rows are rewritten in
    one transaction, each snapshot is noted once, and a random replacement is the same in
    every snapshot (drawn from the seed the record keeps)."""
    store, copies = backed_up(tmp_path, steps=5)
    player_file = f'playerdata/{PLAYER}.dat'
    args = {'delete': ['delete', '1-2'], 'remove': ['remove', '--path', player_file], 'rewrite': ['rewrite', str(PLAYER), str(NEW)],
            'rewrite-random': ['rewrite', 'Alex', '--random'], 'move-private': ['move-private', '--path', '*.log']}[edit]
    clean = tmp_path / 'clean'
    shutil.copytree(store, clean)
    assert cli('--store', str(clean), *args).returncode == 0
    cut = killed_until_done(store, *args)
    assert cut > 0, 'no run was killed with the edit under way'
    assert not (store / 'private' / 'unfinished-edit.json').exists()
    assert row_counts(store) == row_counts(clean)
    if (clean / 'private' / 'store' / 'store.db').exists():
        assert row_counts(store / 'private' / 'store') == row_counts(clean / 'private' / 'store')
    assert payload_names(store) == named_payloads(store)
    if edit.startswith('rewrite'):
        assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
        names = set()
        for index in range(5):
            assert [e['action'] for e in manifest(store, index)['edits']].count('rewritten') == 1, 'noted once'
            out = restore(store, tmp_path, index)
            if edit == 'rewrite':
                expected = tmp_path / f'expected-{index}'
                expected.mkdir()
                write_world(expected, index, player=NEW)
                same_contents(expected, out)
            else:
                names |= log_names((out / 'logs' / 'latest.log').read_text())
                names.add(gzip.decompress((out / 'logs' / '2026-10-01-1.log.gz').read_bytes()).decode().split('] ')[1].split(' joined')[0])
        if edit == 'rewrite-random':
            assert len(names) == 1 and 'Alex' not in names and len(next(iter(names))) == 4, names
    elif edit == 'move-private':
        conn = sqlite3.connect(store / 'store.db')
        try:
            assert conn.execute("SELECT count(*) FROM files WHERE path = 'logs/latest.log'").fetchone()[0] == 0
        finally:
            conn.close()
        restores_as(store, tmp_path, copies, lambda i, rel: False)
    elif edit == 'delete':
        restores_as(store, tmp_path, [copies[0]], lambda i, rel: False)
        for index in (3, 4):
            out = Path(tempfile.mkdtemp(dir=tmp_path)) / 'restored'
            assert cli('--store', str(store), 'restore', str(index), str(out)).returncode == 0
            problems, summary = compare(copies[index], out, exact=True)
            assert not problems, f'snapshot {index}: {summary}'
    else:
        assert player_file.encode() not in stored_bytes(store)
        restores_as(store, tmp_path, copies, lambda i, rel: rel == player_file)


def seeded_like(seed, text):
    """The random text of text's shape a rewrite draws from seed (Replacement.randomLike):
    HMAC-SHA256(seed, "text\\0" + text, 0, block number); a byte at or past the last whole
    multiple of the range (234 for letters) is drawn again."""
    import hashlib
    import hmac
    label = b'text\0' + text.encode()
    stream = (b for n in range(64) for b in hmac.new(seed, label + bytes([0]) + n.to_bytes(4, 'big'), hashlib.sha256).digest())

    def below(k):
        limit = 256 - 256 % k
        return next(b for b in stream if b < limit) % k
    return ''.join(chr(ord('A' if c.isupper() else 'a') + below(26)) if c.isalpha() else chr(ord('0') + below(10)) if c.isdigit() else c
                   for c in text)


def test_a_refused_rewrite_leaves_nothing_to_finish(tmp_path):
    """A rewrite that stops before its rows are committed (here: a file it would rename to a
    name the store has) changed nothing: its record goes too, so later backups and edits are
    not held up finishing it."""
    def write(world, step):
        write_world(world, step)
        (world / 'data').mkdir(exist_ok=True)
        (world / 'data' / 'alpha.txt').write_text('alpha\n')
        (world / 'data' / 'beta.txt').write_text('beta\n')

    store, _ = backed_up(tmp_path, write=write)
    before = row_counts(store)
    proc = rewrite(store, 'alpha', 'beta', ok=False)
    assert proc.returncode != 0 and 'Cannot rename a file to data/beta.txt' in proc.stdout + proc.stderr, \
        proc.stdout + proc.stderr
    assert row_counts(store) == before
    assert not (store / 'private' / 'unfinished-edit.json').exists()
    proc = cli('--store', str(store), 'backup', str(tmp_path / 'world'), '--no-environment',
               '--policy-file', str(tmp_path / 'public.txt'))
    assert proc.returncode == 0 and 'cut short' not in proc.stdout + proc.stderr, proc.stdout + proc.stderr
    remove(store, '--path', 'data/alpha.txt')


def test_a_rewrite_cut_short_is_finished_by_the_next_backup_with_its_seed(tmp_path):
    """A random rewrite recorded but cut short before its rows were committed: the next
    backup finishes it, drawing the random name from the recorded seed (the same in every
    snapshot, whatever order it meets them in), and notes each snapshot once."""
    store, copies = backed_up(tmp_path, steps=3)
    seed = bytes(range(32))
    (store / 'private' / 'unfinished-edit.json').write_text(json.dumps(
        {'command': 'rewrite', 'from': 'Alex', 'to': None, 'regex': False, 'ignore_case': False, 'random': True,
         'compact': True, 'seed': seed.hex(), 'note_at': '2026-12-14T00:00:00Z'}))
    proc = cli('--store', str(store), 'list')
    assert 'a rewrite of this store was cut short' in proc.stderr, proc.stderr
    proc = cli('--store', str(store), 'backup', str(tmp_path / 'world'), '--no-environment',
               '--policy-file', str(tmp_path / 'public.txt'))
    assert proc.returncode == 0 and 'Finished a rewrite first' in proc.stdout + proc.stderr, proc.stdout + proc.stderr
    assert not (store / 'private' / 'unfinished-edit.json').exists()
    expected = seeded_like(seed, 'Alex')
    for index in range(3):
        out = restore(store, tmp_path, index)
        assert log_names((out / 'logs' / 'latest.log').read_text()) == {expected}, index
        edits = [e for e in manifest(store, index)['edits'] if e['action'] == 'rewritten']
        assert len(edits) == 1 and edits[0]['at'] == '2026-12-14T00:00:00Z', edits
    # The backup after it stores the world as it is.
    assert log_names((restore(store, tmp_path, 3) / 'logs' / 'latest.log').read_text()) == {'Alex'}


def test_deleting_an_environment_snapshot_a_world_snapshot_needs(tmp_path):
    world, env = tmp_path / 'world', tmp_path / 'server'
    world.mkdir()
    write_world(world, 0)
    env.mkdir()
    (env / 'server.properties').write_text('level-name=world\n')
    backups = tmp_path / 'dragon_backups'
    proc = cli('--store', str(backups / 'world'), 'backup', str(world), '--environment', str(env), '--environment-name', 'server')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    env_store = backups / '_environments' / 'server'
    proc = cli('--store', str(env_store), 'delete', '0')
    assert proc.returncode != 0 and 'world snapshot 0' in proc.stdout + proc.stderr
    assert cli('--store', str(backups / 'world'), 'delete', '0').returncode == 0
    assert cli('--store', str(env_store), 'delete', '0').returncode == 0


def test_compacting_needs_room_on_the_disk(tmp_path):
    """A store without incremental auto-vacuum (as older ones are) keeps freed pages until
    it is compacted, which needs room on its disk."""
    def write(world, step):
        write_world(world, step)
        (world / 'logs' / 'random.bin').write_bytes(os.urandom(2 << 20))

    store, _ = backed_up(tmp_path, steps=2, write=write)
    conn = sqlite3.connect(store / 'store.db')
    conn.execute('PRAGMA auto_vacuum = NONE')
    conn.execute('VACUUM')
    conn.close()

    def freelist():
        c = sqlite3.connect(store / 'store.db')
        n = c.execute('PRAGMA freelist_count').fetchone()[0]
        c.close()
        return n

    proc = cli('--store', str(store), 'remove', '--path', 'logs/', jvm_args=('-Ddragonbackup.freeSpace=1000',))
    assert proc.returncode == 0 and 'Did not compact the store' in proc.stderr, proc.stdout + proc.stderr
    assert freelist() > 0
    proc = cli('--store', str(store), 'remove', '--path', 'playerdata/')
    assert proc.returncode == 0 and 'Did not compact' not in proc.stderr, proc.stdout + proc.stderr
    assert freelist() == 0 and not (store / 'store.db.compacting').exists()
    conn = sqlite3.connect(store / 'store.db')
    assert conn.execute('PRAGMA journal_mode').fetchone() == ('wal',)
    conn.close()
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0


# ---------------------------------------------------------------------------------------
# patterns, random replacement, zip files


def write_paths(world, step):
    write_world(world, step)
    lines = ''.join(f'[12:00:0{i}] loaded /Users/alex/server/mods/m{i}.jar\n' for i in range(step + 1))
    (world / 'logs' / 'latest.log').write_text(lines + 'Players: Alex, ALEX\n')


def test_find_and_rewrite_an_expression(tmp_path):
    store, _ = backed_up(tmp_path, steps=2, write=write_paths)
    assert {m['path'] for m in find(store, '/Users/[^/]+/', '--regex')['matches']} == {'logs/latest.log'}
    result = rewrite(store, '(/Users/)[^/]+/', '$1someone/', '--regex')
    assert result['file_versions_rewritten'] == 2
    out = restore(store, tmp_path, 1)
    log = (out / 'logs' / 'latest.log').read_text()
    assert '/Users/alex/' not in log and log.count('/Users/someone/server/mods/') == 2


def test_random_replacement_is_one_per_match(tmp_path):
    store, _ = backed_up(tmp_path, steps=2, write=write_paths)
    rewrite(store, '/Users/[^/]+/', '--random', '--regex')
    rewrite(store, 'alex', '--random', '--ignore-case')
    logs = [(restore(store, tmp_path, i) / 'logs' / 'latest.log').read_text() for i in range(2)]
    assert all('alex' not in log.lower() for log in logs)
    homes = {line.split(' loaded ')[1].split('server/')[0] for log in logs for line in log.splitlines() if ' loaded ' in line}
    assert len(homes) == 1 and len(next(iter(homes))) == len('/Users/alex/'), 'the same random text everywhere, same shape'
    names = logs[1].splitlines()[-1]
    assert names.startswith('Players: ') and names[9:13].istitle() and names[15:].isupper(), 'case kept: ' + names
    assert find(store, '/Users/alex/')['matches'] == []


def test_find_and_rewrite_inside_a_zip(tmp_path):
    import io
    import zipfile

    def write(world, step):
        write_world(world, step)
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as z:
            z.writestr(f'playerdata/{PLAYER}.dat', b'binary')
            z.writestr('notes.txt', f'owner {PLAYER}\n')
            z.writestr('stored.txt', 'nothing', compress_type=zipfile.ZIP_STORED)
        (world / 'data' / 'archive.zip').parent.mkdir(exist_ok=True)
        (world / 'data' / 'archive.zip').write_bytes(buf.getvalue())

    store, _ = backed_up(tmp_path, steps=1, write=write)
    where = {m['path']: m['where'] for m in find(store, PLAYER)['matches'] if m['kind'] == 'file'}
    assert where['data/archive.zip'] == [f'zip:playerdata/{PLAYER}.dat (name)', 'zip:notes.txt (bytes)']
    rewrite(store, PLAYER, NEW)
    with zipfile.ZipFile(restore(store, tmp_path, 0) / 'data' / 'archive.zip') as z:
        assert z.namelist() == [f'playerdata/{NEW}.dat', 'notes.txt', 'stored.txt']
        assert z.read('notes.txt') == f'owner {NEW}\n'.encode() and z.read('stored.txt') == b'nothing'
        assert z.getinfo('stored.txt').compress_type == zipfile.ZIP_STORED


def test_find_and_rewrite_a_large_zipped_world(tmp_path):
    """A world zipped into the game folder (over 64 MiB, so read as it streams): the UUID in
    entry names, in a region file's chunks, in level.dat, and in an entry too large to hold."""
    import io
    import zipfile
    from mcdata.region import RegionFile

    def zipped_world():
        region_dir = tmp_path / 'zipsrc'
        region_dir.mkdir(exist_ok=True)
        writer = RegionFileWriter(region_dir / 'r.0.0.mca')
        writer.add_chunk(0, 0, chunk_with_owner(PLAYER, 5), timestamp=1700000000)
        writer.finalize()
        most, least = longs(PLAYER)
        level = gzip.compress(serialize_nbt('', {'Data': {'Player': {'UUIDMost': most, 'UUIDLeast': least}}}, compress=False), mtime=0)
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as z:
            z.writestr('world/level.dat', level)
            z.writestr('world/region/r.0.0.mca', (region_dir / 'r.0.0.mca').read_bytes())
            z.writestr(f'world/playerdata/{PLAYER}.dat', b'binary')
            z.writestr('world/huge.bin', str(PLAYER).encode() + os.urandom(65 << 20), compress_type=zipfile.ZIP_STORED)
        return buf.getvalue()

    data = zipped_world()

    def write(world, step):
        write_world(world, step)
        (world / 'old-world.zip').write_bytes(data)

    store, _ = backed_up(tmp_path, steps=1, write=write)
    where = {m['path']: m['where'] for m in find(store, PLAYER)['matches'] if m['kind'] == 'file'}
    assert set(where['old-world.zip']) == {'zip:world/level.dat Data.Player.UUIDMost/Least',
                                           'zip:world/region/r.0.0.mca chunk 0,0: dragonbackup_test_pet.Owner',
                                           f'zip:world/playerdata/{PLAYER}.dat (name)', 'zip:world/huge.bin (bytes)'}
    rewrite(store, PLAYER, NEW)
    assert find(store, PLAYER)['matches'] == []
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    out = restore(store, tmp_path, 0)
    with zipfile.ZipFile(out / 'old-world.zip') as z:
        assert f'world/playerdata/{NEW}.dat' in z.namelist()
        assert z.read('world/huge.bin')[:36] == str(NEW).encode()
        (tmp_path / 'r.0.0.mca').write_bytes(z.read('world/region/r.0.0.mca'))
        level = parse_nbt(gzip.decompress(z.read('world/level.dat')), compressed=False)[1]
    _, chunk = parse_nbt(decompress_chunk_blob(RegionFile(tmp_path / 'r.0.0.mca').get_chunk_raw(0, 0)[0]), compressed=False)
    assert chunk['dragonbackup_test_pet']['Owner'].data == ints(NEW)
    assert [level['Data']['Player'][k] for k in ('UUIDMost', 'UUIDLeast')] == longs(NEW)


def chunk_bases(store):
    """{version: base version} of chunk 0,0's diffs."""
    conn = sqlite3.connect(store / 'store.db')
    rows = conn.execute('SELECT version, data FROM chunks WHERE cx = 0 AND cz = 0 AND is_diff = 1 ORDER BY version').fetchall()
    conn.close()
    proc = run_with_engine(Path(__file__).parent / 'helpers' / 'ChunkDiffBases.java', *(bytes(d).hex() for _, d in rows))
    assert proc.returncode == 0, proc.stderr
    return dict(zip((v for v, _ in rows), map(int, proc.stdout.split())))


JUMP_TREE = {1: 0, 2: 0, 3: 2, 4: 0, 5: 4, 6: 4, 7: 6, 8: 0}


def test_a_placeholder_keeps_its_place_in_the_diff_tree(tmp_path):
    """Chunk 0,0 changes in each of 9 snapshots: versions 1-8 are diffs whose bases form a
    jump tree (k is built on k minus its lowest set bit: 4 on 0, 5 and 6 on 4, 7 on 6).
    Deleting snapshot 4 leaves version 4 as an empty diff of version 0, its nearest kept
    ancestor, not of version 3 (two diffs deep): no chain gets longer, and no row loses its
    place."""
    store, copies = backed_up(tmp_path, steps=9)

    def bases():
        return chunk_bases(store)

    tree = JUMP_TREE
    assert bases() == tree
    result = json.loads(cli('--store', str(store), 'delete', '4', '--json').stdout)
    assert result['placeholders'] >= 1 and result['stored_whole'] == 0, result
    assert bases() == tree
    # Versions 3 and 5, which nothing is built on, keep their places too (5 now on 4's
    # base): the next backups' versions go where they would have, 10 on 8 (not on 0, as
    # with two places lost).
    result = json.loads(cli('--store', str(store), 'delete', '3,5', '--json').stdout)
    assert result['stored_whole'] == 0, result
    assert bases() == {**tree, 5: 0}
    world = tmp_path / 'world'
    for step in (9, 10):
        write_world(world, step)
        copies.append(tmp_path / f'step-{step}')
        assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
        shutil.copytree(world, copies[-1])
    assert bases() == {**tree, 5: 0, 9: 8, 10: 8}
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index in (0, 6, 8, 9, 10):
        problems, summary = compare(copies[index], restore(store, tmp_path, index), exact=True)
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'


def test_a_deleted_full_version_keeps_its_place(tmp_path):
    """Deleting snapshot 0, where the chains of chunk 0,0 and of the files that change start:
    each version 0 stays a full version, now holding version 1 (then an empty diff of it),
    so every row keeps its place and base, and the next backup's versions go where they
    would have."""
    def write(world, step):
        write_world(world, step)
        # A longer log, so that each step's line is an append diff far below the size limit
        # (one line of two is close to it, where zlib builds can differ).
        log = world / 'logs' / 'latest.log'
        log.write_text(''.join(f'[11:59:{i % 60:02d}] Preparing spawn area: {i}%\n' for i in range(100)) + log.read_text())

    store, copies = backed_up(tmp_path, steps=9, write=write)

    def files():
        conn = sqlite3.connect(store / 'store.db')
        rows = set(conn.execute('SELECT path, version, is_diff FROM files'))
        conn.close()
        return rows

    before = files()
    assert chunk_bases(store) == JUMP_TREE
    plan = json.loads(cli('--store', str(store), 'delete', '0', '--dry-run', '--json').stdout)
    result = json.loads(cli('--store', str(store), 'delete', '0', '--json').stdout)
    counts = ('placeholders', 'recomputed', 'stored_whole', 'stored_whole_first', 'file_versions_deleted', 'chunk_versions_deleted')
    assert [plan[k] for k in counts] == [result[k] for k in counts], (plan, result)
    assert result['placeholders'] == result['stored_whole'] == result['stored_whole_first'] >= 2, result
    # A file that changed with every version full has nothing built on its version 0, which goes:
    # the player file (too small for diffs), and level.dat where the engine cannot recompress
    # it byte for byte (Python's gzip uses zlib-ng on Windows), so it stores no diffs of it.
    whole = {p for p, version, _ in before if version == 1} - {p for p, _, diff in before if diff}
    assert f'playerdata/{PLAYER}.dat' in whole
    assert files() == {f for f in before if not (f[0] in whole and f[1] == 0)}, sorted(files() ^ before)
    assert result['chunk_versions_deleted'] == 0 and result['file_versions_deleted'] == len(whole), result
    assert chunk_bases(store) == JUMP_TREE
    world = tmp_path / 'world'
    write(world, 9)
    copies.append(tmp_path / 'step-9')
    assert cli('--store', str(store), 'backup', str(world), '--no-environment',
               '--policy-file', str(tmp_path / 'public.txt')).returncode == 0
    shutil.copytree(world, copies[-1])
    assert chunk_bases(store) == {**JUMP_TREE, 9: 8}
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index in (1, 2, 5, 8, 9):
        problems, summary = compare(copies[index], restore(store, tmp_path, index), exact=True)
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'


def test_deleting_a_middle_snapshot_rewrites_only_what_changed_in_it(tmp_path):
    """Snapshot 2 of 5 goes. Of each chunk and file, only a version saved in snapshot 2 that
    no later snapshot names goes, and only what was built on it is computed again: the
    unchanged chunk and file are untouched. The store gets smaller."""
    def write(world, step):
        write_world(world, step)
        (world / 'data').mkdir(exist_ok=True)
        (world / 'data' / 'big.dat').write_bytes(os.urandom(1 << 20))  # changes every time

    store, copies = backed_up(tmp_path, steps=5, write=write)

    def rows():
        conn = sqlite3.connect(store / 'store.db')
        chunks = set(conn.execute('SELECT cx, cz, version, is_diff, length(data) FROM chunks'))
        files = set(conn.execute('SELECT path, version, is_diff, length(data) FROM files'))
        conn.close()
        return chunks, files

    chunks_before, files_before = rows()
    size = sum((store / n).stat().st_size for n in ('store.db', 'store.db-wal') if (store / n).exists())
    result = json.loads(cli('--store', str(store), 'delete', '2', '--json').stdout)
    assert result['stored_whole'] == 0 and result['placeholders'] >= 1, result
    chunks_after, files_after = rows()
    assert (1, 0, 0, 0) in {c[:4] for c in chunks_after}, "the other player's pet chunk never changed"
    assert {f for f in files_before if f[0] == 'notes.txt'} == {f for f in files_after if f[0] == 'notes.txt'}
    assert not any(f[0] == 'data/big.dat' and f[1] == 2 for f in files_after), 'only snapshot 2 had it'
    changed = {c[:3] for c in chunks_after} ^ {c[:3] for c in chunks_before} | {c[:3] for c in chunks_after - chunks_before}
    assert all(c[2] >= 2 for c in changed), f'only versions from snapshot 2 on change: {changed}'
    assert sum((store / n).stat().st_size for n in ('store.db', 'store.db-wal') if (store / n).exists()) < size
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index in (0, 1, 3, 4):
        problems, summary = compare(copies[index], restore(store, tmp_path, index), exact=True)
        assert not problems, f'snapshot {index}: {summary}: {problems[:3]}'


def _lines(seed, n):
    return ''.join('%032x\n' % random.Random(seed * 100000 + i).getrandbits(128) for i in range(n))


def _backup(store, world, *args):
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment', '--keep-free', '0', *args)
    assert proc.returncode == 0, proc.stdout + proc.stderr


def _deep_ok(store):
    proc = cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr


def test_deleting_keeps_files_built_on_another_files_deleted_version(tmp_path):
    """Two files that were the same once: one's later version is stored as a difference from
    a version of the other. Deleting the snapshot of that one must leave it whole."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    for step in range(2):
        for name, seed in (('a.txt', 2), ('b.txt', 3)):
            (world / name).write_text(_lines(1, 3000) + (_lines(seed, 200) if step else ''))
        _backup(store, world)
    proc = cli('--store', str(store), 'delete', '0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    _deep_ok(store)
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '1', str(out)).returncode == 0
    assert {p.name: p.read_text() for p in out.iterdir()} == {p.name: p.read_text() for p in world.iterdir()}


def test_removing_private_files_keeps_those_other_snapshots_share(tmp_path):
    """A chunk range backup shares the private section of the snapshot before it: removing from
    one of the two leaves the other's, whichever it is."""
    world = tmp_path / 'world'
    region = RegionFileWriter(world / 'region' / 'r.0.0.mca')
    region.add_chunk(0, 0, chunk_with_owner(PLAYER, 100), timestamp=1700000000)
    region.add_chunk(1, 0, chunk_with_owner(OTHER, 100), timestamp=1700000000)
    region.finalize()
    (world / 'secret').mkdir()
    (world / 'secret' / 'player.txt').write_text('player data\n' * 50)
    for chosen, other in ((0, 1), (1, 0)):
        store = tmp_path / f'store-{chosen}'
        _backup(store, world, '--private', 'secret/')
        _backup(store, world, '--from', '0,0', '--to', '1,1')
        proc = cli('--store', str(store), 'remove', '--path', 'secret/', '--snapshots', str(chosen))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        for version, there in ((chosen, False), (other, True)):
            out = tmp_path / f'out-{chosen}-{version}'
            assert cli('--store', str(store), 'restore', str(version), str(out)).returncode == 0
            assert (out / 'secret' / 'player.txt').exists() == there, (chosen, version)
        _deep_ok(store)


def test_what_is_deleted_is_erased_from_the_mirror_too(tmp_path):
    world, store, mirror = tmp_path / 'world', tmp_path / 'stores' / 'World', tmp_path / 'mirror'
    world.mkdir()
    secrets = [random.Random(n).randbytes(700_000) for n in range(12)]
    for n, data in enumerate(secrets):
        (world / f'{n}.bin').write_bytes(data)
    _backup(store, world)
    for n in range(12):
        (world / f'{n}.bin').write_bytes(random.Random(100 + n).randbytes(9000))
    _backup(store, world)
    _backup(store, world, '--mirror', str(mirror))
    proc = cli('--store', str(store), 'delete', '0', '--mirror', str(mirror))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    for db in (store / 'store.db', next(mirror.rglob('store.db'))):
        data = b''.join(p.read_bytes() for p in db.parent.glob(db.name + '*'))
        assert not [n for n, s in enumerate(secrets) if s[1000:1032] in data], db
        assert db.stat().st_size < 4_000_000, 'the space is given back'


@pytest.mark.skipif(os.name == 'nt', reason='holds the lock with fcntl')
def test_a_backup_that_waited_for_an_edit_writes_to_the_store_it_left(tmp_path):
    """An edit ends by putting a compacted database in the store's place. A backup that opened
    the store before that, and waited, must not write to the file replaced."""
    import fcntl
    import subprocess
    from java_cli import java_command, java_env
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    (world / 'a.txt').write_text('one')
    _backup(store, world)
    (world / 'a.txt').write_text('two')
    with open(store / 'write.lock', 'w') as lock:
        fcntl.lockf(lock, fcntl.LOCK_EX)
        proc = subprocess.Popen([*java_command(), '--store', str(store), 'backup', str(world), '--no-environment', '--keep-free', '0'],
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=java_env())
        time.sleep(4)  # it has the database open by now, and waits
        assert proc.poll() is None
        conn = sqlite3.connect(store / 'store.db')
        conn.execute('VACUUM INTO ?', (str(store / 'compacted.db'),))
        conn.close()
        for extra in store.glob('store.db-*'):
            extra.unlink()
        os.replace(store / 'compacted.db', store / 'store.db')
    out = proc.communicate(timeout=120)[0]
    assert proc.returncode == 0, out
    assert cli('--store', str(store), 'restore', '1', str(tmp_path / 'out')).returncode == 0
    assert (tmp_path / 'out' / 'a.txt').read_text() == 'two'
    _deep_ok(store)


@pytest.mark.skipif(os.name == 'nt', reason='holds the lock with fcntl')
def test_a_note_waits_for_no_one_and_changes_nothing_while_the_store_is_written(tmp_path):
    import fcntl
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    (world / 'a.txt').write_text('one')
    _backup(store, world)
    path = next((store / 'snapshots').glob('*.json'))
    before = path.read_bytes()
    with open(store / 'write.lock', 'w') as lock:
        fcntl.lockf(lock, fcntl.LOCK_EX)
        proc = cli('--store', str(store), 'note', '0', 'A note')
        assert proc.returncode == 1 and 'change the note once it is done' in proc.stderr, proc.stdout + proc.stderr
        assert path.read_bytes() == before
    assert cli('--store', str(store), 'note', '0', 'A note').returncode == 0
    assert b'A note' in path.read_bytes()


def test_a_damaged_version_is_reported_for_each_snapshot_that_has_it(tmp_path):
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    (world / 'same.txt').write_text(_lines(1, 100))
    for step in range(3):
        (world / 'step.txt').write_text(str(step))
        _backup(store, world)
    conn = sqlite3.connect(store / 'store.db')
    conn.execute("UPDATE files SET data = zeroblob(length(data)) WHERE path = 'same.txt'")
    conn.commit()
    conn.close()
    proc = cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode != 0
    for version in range(3):
        one = cli('--store', str(store), 'verify', str(version), '--deep')
        assert one.returncode != 0, version
        line = next(l for l in (proc.stdout + proc.stderr).splitlines() if f'#{version}' in l or f'napshot {version}' in l)
        assert 'OK' not in line, line


def test_a_damaged_newest_snapshot_file_stops_neither_backups_nor_its_deletion(tmp_path):
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    (world / 'a.txt').write_text('one')
    _backup(store, world)
    (world / 'a.txt').write_text('two')
    _backup(store, world)
    next((store / 'snapshots').glob('*_1.json')).write_text('{')
    (world / 'a.txt').write_text('three')
    _backup(store, world)
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '2', str(out)).returncode == 0
    assert (out / 'a.txt').read_text() == 'three'
    proc = cli('--store', str(store), 'delete', '1')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    _deep_ok(store)
