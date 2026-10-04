"""Tests for block/biome canonicalization and re-encoding."""
import sys
sys.path.insert(0, 'src')

from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2, _reencode_blocks, _encode_biome_palette,
    _decode_biome_palette, decode_block_states, encode_block_states,
    _pack_block_indices, _pack_biome_indices
)
from dragonbackup.nbt import LongArray


def test_decode_block_states():
    """Test decoding palette-indexed blocks to block state list."""
    palette = [
        {'Name': 'minecraft:stone'},
        {'Name': 'minecraft:dirt'},
        {'Name': 'minecraft:oak_log', 'Properties': {'axis': 'y'}}
    ]
    # Simple block states array with indices 0, 1, 2, 0
    # 4 bits per block minimum, packed into longs
    # indices: 0, 1, 2, 0 = 0b0000_0010_0001_0000 = 0x0210
    block_states = LongArray([0x0210])
    
    blocks = decode_block_states(palette, block_states)
    assert len(blocks) >= 4
    assert blocks[0] == {'Name': 'minecraft:stone'}
    assert blocks[1] == {'Name': 'minecraft:dirt'}
    assert blocks[2] == {'Name': 'minecraft:oak_log', 'Properties': {'axis': 'y'}}
    assert blocks[3] == {'Name': 'minecraft:stone'}
    print('decode_block_states: OK')


def test_encode_block_states():
    """Test encoding block state list back to palette format."""
    blocks = [
        {'Name': 'minecraft:stone'},
        {'Name': 'minecraft:dirt'},
        {'Name': 'minecraft:stone'},
        {'Name': 'minecraft:oak_log', 'Properties': {'axis': 'y'}}
    ]
    
    palette, block_states = encode_block_states(blocks)
    
    assert len(palette) == 3  # 3 unique block states
    assert any(p['Name'] == 'minecraft:stone' for p in palette)
    assert any(p['Name'] == 'minecraft:dirt' for p in palette)
    assert any(p.get('Properties') == {'axis': 'y'} for p in palette)
    print('encode_block_states: OK')


def test_block_round_trip():
    """Test block encode/decode round-trip."""
    original_blocks = [
        {'Name': 'minecraft:stone'},
        {'Name': 'minecraft:dirt'},
        {'Name': 'minecraft:stone'},
        {'Name': 'minecraft:oak_log', 'Properties': {'axis': 'y'}}
    ]
    
    palette, block_states = encode_block_states(original_blocks)
    decoded = decode_block_states(palette, block_states)
    
    # First 4 should match
    for i in range(4):
        assert decoded[i] == original_blocks[i], f"Mismatch at {i}: {decoded[i]} != {original_blocks[i]}"
    print('block round-trip: OK')


def test_biome_round_trip():
    """Test biome encode/decode round-trip."""
    biomes = ['minecraft:plains', 'minecraft:forest', 'minecraft:plains', 'minecraft:desert']
    
    palette, data = _encode_biome_palette(biomes)
    decoded = _decode_biome_palette(palette, data)
    
    assert decoded[:4] == biomes, f"Mismatch: {decoded[:4]} != {biomes}"
    print('biome round-trip: OK')


def test_canonicalize_removes_originals():
    """Test that canonicalization removes original palette arrays."""
    section = {
        'Y': 0,
        'Palette': [{'Name': 'minecraft:stone'}],
        'BlockStates': LongArray([0] * 256)
    }
    chunk = {'Level': {'Sections': [section.copy()]}}
    
    canonical = canonicalize_chunk_level2(chunk)
    sect = canonical['Level']['Sections'][0]
    
    assert 'block_hashes' in sect, 'block_hashes missing (hybrid format)'
    assert '_hash_to_block' in sect, '_hash_to_block mapping missing'
    assert 'BlockStates' not in sect, 'BlockStates should be removed'
    assert 'Palette' not in sect, 'Palette should be removed'
    assert '_block_format' in sect, '_block_format should be set'
    print('canonicalize removes originals: OK')


def test_reencode_restores_format():
    """Test that re-encoding restores the original format."""
    section = {
        'Y': 0,
        'Palette': [{'Name': 'minecraft:stone'}],
        'BlockStates': LongArray([0] * 256)
    }
    chunk = {'Level': {'Sections': [section.copy()]}}
    
    canonical = canonicalize_chunk_level2(chunk)
    reencoded = _reencode_blocks(canonical)
    sect = reencoded['Level']['Sections'][0]
    
    assert 'Palette' in sect or 'block_states' in sect, 'Palette/block_states should be restored'
    assert 'block_hashes' not in sect, 'block_hashes should be removed'
    assert 'decoded_blocks' not in sect, 'decoded_blocks should be removed'
    print('reencode restores format: OK')


def test_canonicalize_biomes():
    """Test that biome canonicalization works."""
    biomes_compound = {
        'palette': ['minecraft:plains', 'minecraft:forest'],
        'data': LongArray([0b0001_0000])  # index 0, 1, 0, 0
    }
    section = {
        'Y': 0,
        'biomes': biomes_compound
    }
    chunk = {'sections': [section.copy()]}
    
    canonical = canonicalize_chunk_level2(chunk)
    sect = canonical['sections'][0]
    
    assert 'biome_hashes' in sect, 'biome_hashes missing (hybrid format)'
    assert '_hash_to_biome' in sect, '_hash_to_biome mapping missing'
    assert 'biomes' not in sect, 'biomes should be removed'
    print('canonicalize biomes: OK')


def test_modern_block_states_use_padded_packing():
    """Modern block_states sections should use padded PalettedContainer packing."""
    palette = [{'Name': f'minecraft:test_{i}'} for i in range(17)]
    indices = [(i % len(palette)) for i in range(4096)]
    packed = _pack_block_indices(indices, len(palette), padded=True)

    assert len(packed.data) == 342

    decoded = decode_block_states(palette, packed, padded=True)
    assert len(decoded) == 4096
    assert decoded[0] == palette[0]
    assert decoded[1] == palette[1]
    assert decoded[16] == palette[16]
    assert decoded[17] == palette[0]
    print('modern block padded packing: OK')


def test_modern_biomes_use_padded_packing():
    """Modern biome palettes should use padded PalettedContainer packing."""
    palette = [f'minecraft:test_biome_{i}' for i in range(17)]
    indices = [(i % len(palette)) for i in range(64)]
    packed = _pack_biome_indices(indices, len(palette), padded=True)

    assert len(packed.data) == 6

    decoded = _decode_biome_palette(palette, packed, padded=True)
    assert decoded[:17] == palette
    assert decoded[17] == palette[0]
    print('modern biome padded packing: OK')


if __name__ == '__main__':
    test_decode_block_states()
    test_encode_block_states()
    test_block_round_trip()
    test_biome_round_trip()
    test_canonicalize_removes_originals()
    test_reencode_restores_format()
    test_canonicalize_biomes()
    test_modern_block_states_use_padded_packing()
    test_modern_biomes_use_padded_packing()
    print('\nAll canonicalization tests passed!')
