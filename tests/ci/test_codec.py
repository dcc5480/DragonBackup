"""Palette decode/re-encode must reproduce Minecraft's packed arrays exactly."""
import random

import pytest
from conftest import corpus_chunks, ids

from dragonbackup.chunk_diff import (
    PADDED_PACKING_DATA_VERSION, _decode_palette_indices, _pack_palette_indices,
    canonicalize_chunk_level2, rebuild_chunk_raw, _reencode_blocks,
)
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.nbt import Int, LongArray, Short, parse_nbt


def reference_pack(indices, bits, padded):
    """Straightforward reimplementation of Minecraft's BitStorage packing."""
    longs, current, used = [], 0, 0
    per_long = 64 // bits
    for n, value in enumerate(indices):
        if padded:
            current |= value << (bits * (n % per_long))
            if n % per_long == per_long - 1:
                longs.append(current)
                current = 0
            continue
        current |= (value << used) & ((1 << 64) - 1)
        used += bits
        if used >= 64:
            longs.append(current)
            used -= 64
            current = value >> (bits - used) if used else 0
    if (padded and len(indices) % per_long) or (not padded and used):
        longs.append(current)
    return [v - (1 << 64) if v >= 1 << 63 else v for v in longs]


@pytest.mark.parametrize('padded', [False, True])
@pytest.mark.parametrize('bits', [1, 4, 5, 6, 7, 8, 9, 12, 15])
def test_pack_and_decode_match_reference(bits, padded):
    rng = random.Random(bits * 2 + padded)
    indices = [rng.randrange(1 << bits) for _ in range(4096)]
    packed = _pack_palette_indices(indices, bits, padded=padded)
    assert packed.data == reference_pack(indices, bits, padded)
    assert _decode_palette_indices(packed, bits, 4096, padded=padded) == indices


@pytest.mark.parametrize('path', corpus_chunks(), ids=ids(corpus_chunks()))
def test_canonicalize_and_reencode_is_exact(path):
    raw = decompress_chunk_blob(path.read_bytes())
    assert rebuild_chunk_raw(raw, []) == raw


def _legacy_section_chunk(data_version, padded):
    rng = random.Random(7)
    palette = [{'Name': f'minecraft:block_{i}'} for i in range(20)]  # 20 entries -> 5 bits
    indices = [rng.randrange(20) for _ in range(4096)]
    states = _pack_palette_indices(indices, 5, padded=padded)
    return {'DataVersion': Int(data_version), 'Level': {'Sections': [
        {'Y': 0, 'Palette': palette, 'BlockStates': LongArray(list(states.data))}]}}, states


@pytest.mark.parametrize('data_version,padded', [
    (PADDED_PACKING_DATA_VERSION - 1, False),   # 1.15: continuous packing
    (PADDED_PACKING_DATA_VERSION, True),        # 1.16+: padded packing (342 longs at 5 bits)
    (2730, True),                               # 1.17.1
])
def test_section_level_blockstates_use_data_version_packing(data_version, padded):
    chunk, states = _legacy_section_chunk(data_version, padded)
    out = _reencode_blocks(canonicalize_chunk_level2(chunk))
    assert out['Level']['Sections'][0]['BlockStates'].data == states.data
    assert len(states.data) == (342 if padded else 320)
