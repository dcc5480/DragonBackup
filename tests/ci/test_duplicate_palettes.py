"""Palettes that name the same biome or block state twice (Minecraft's upgrade of pre-1.18
chunks writes them). Hashes cannot say which of the two
entries a cell used, so store format 4 keeps such sections' packed data: their diffs must
verify instead of falling back to full chunks, and restore exactly, in both engines."""
import json
import zlib

import pytest
from conftest import CORPUS

from compare_worlds import compare
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.nbt import LongArray, parse_nbt, serialize_nbt
from dragonbackup.restore_v2 import RegionFileWriter
from test_chunk_hashes import _cli, _engines

SOURCE = CORPUS / '1.21.11' / 'chunks' / 'region_r.0.0.mca_0_0.bin'


def _source_chunk():
    path = SOURCE if SOURCE.exists() else next((CORPUS / '1.21.11' / 'chunks').glob('region_*.bin'))
    return parse_nbt(decompress_chunk_blob(path.read_bytes()), compressed=False)


def _pack(indices, bits):
    per_long = 64 // bits
    longs = []
    for start in range(0, len(indices), per_long):
        word = 0
        for i, v in enumerate(indices[start:start + per_long]):
            word |= v << (i * bits)
        longs.append(word - (1 << 64) if word >= 1 << 63 else word)
    return LongArray(longs)


def _chunk_blob(name, root, last_update, pattern):
    """The chunk with its first section's biomes as [plains, forest, forest], cells using
    both forest entries in the given pattern."""
    section = root['sections'][0]
    indices = [pattern[i % len(pattern)] for i in range(64)]
    section['biomes'] = {'palette': ['minecraft:plains', 'minecraft:forest', 'minecraft:forest'],
                         'data': _pack(indices, 2)}
    root['LastUpdate'] = type(root['LastUpdate'])(last_update)
    raw = serialize_nbt(name, root, compress=False)
    data = zlib.compress(raw, 6)
    return (len(data) + 1).to_bytes(4, 'big') + b'\x02' + data


def _write_world(world, blob):
    writer = RegionFileWriter(world / 'region' / 'r.0.0.mca')
    writer.add_chunk(0, 0, blob, timestamp=1700000000)
    writer.finalize()


@pytest.mark.parametrize('engine', _engines())
def test_duplicate_palette_entries_diff_and_restore_exactly(tmp_path, engine):
    cli = _cli(engine)
    store = tmp_path / 'store'
    name, root = _source_chunk()
    versions = [(100, [0, 1, 2, 1]), (200, [0, 2, 1, 2]), (300, [1, 1, 2, 0])]
    worlds = []
    for index, (stamp, pattern) in enumerate(versions):
        world = tmp_path / f'world-{index}'
        _write_world(world, _chunk_blob(name, parse_nbt(serialize_nbt(name, root, compress=False), compressed=False)[1],
                                        stamp, pattern))
        worlds.append(world)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment', '--name', 'w')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    for index in (1, 2):
        manifest = json.loads(next((store / 'snapshots').glob(f'*_{index}.json')).read_text())
        assert manifest['stats']['diff_verify']['mismatch'] == 0, manifest['stats']['diff_verify']
        assert manifest['stats']['diff_chunks'] == 1, 'the changed chunk is stored as a diff'
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    for index, world in enumerate(worlds):
        out = tmp_path / f'restored-{index}'
        assert cli('--store', str(store), 'restore', str(index), str(out)).returncode == 0
        problems, summary = compare(world, out)
        assert not problems, f'snapshot {index}: {summary}: {problems}'
