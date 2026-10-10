"""Finding (and later removing or rewriting) data in a store: `find` searches every stored
chunk and file version, rebuilt through its diffs, for a text or a player's UUID in each
form it is written."""
import gzip
import json
import uuid as uuidlib

from conftest import CORPUS, cli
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


def backed_up(tmp_path, steps=2):
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    for step in range(steps):
        write_world(world, step)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    return world, store


def find(store, *args):
    proc = cli('--store', str(store), 'find', *map(str, args), '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return json.loads(proc.stdout)


def test_find_a_uuid_in_every_form_and_version(tmp_path):
    _, store = backed_up(tmp_path)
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
    _, store = backed_up(tmp_path, steps=1)
    matches = find(store, 'player alex', '--ignore-case')['matches']
    assert [(m['path'], m['where']) for m in matches] == [('logs/latest.log', ['(bytes)'])]
    assert find(store, 'player alex')['matches'] == [], 'case matters unless --ignore-case'
