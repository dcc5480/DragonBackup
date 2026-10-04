#!/usr/bin/env python3
"""Debug the roundtrip failure - find which blocks are being lost."""
import os
import sys
import copy

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.nbt import parse_nbt, LongArray
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2,
    _reencode_blocks,
    _hash_block_state,
    decode_block_states_hashed,
    encode_block_states
)
from dragonbackup.region import RegionFile

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')


def analyze_single_section(region_path: str, chunk_x: int, chunk_z: int, section_y: int):
    """Deeply analyze a single section's roundtrip."""
    rf = RegionFile(region_path)
    result = rf.get_chunk_raw(chunk_x, chunk_z)
    if not result:
        return
    
    blob, _ = result
    raw = decompress_chunk_blob(blob)
    _, nbt = parse_nbt(raw, compressed=False)
    
    level = nbt.get('Level', nbt)
    sections = level.get('Sections', level.get('sections', []))
    
    target_section = None
    for sect in sections:
        if sect.get('Y', sect.get('y')) == section_y:
            target_section = sect
            break
    
    if not target_section:
        print(f"Section Y={section_y} not found")
        return
    
    # Get original palette and data
    palette = target_section.get('Palette', target_section.get('palette', []))
    block_states = target_section.get('BlockStates')
    
    if not palette or not block_states:
        print("No palette or block states")
        return
    
    print(f"\n=== Section Y={section_y} ===")
    print(f"Original palette ({len(palette)} entries):")
    for i, entry in enumerate(palette):
        h = _hash_block_state(entry)
        print(f"  [{i}] {entry.get('Name')} -> hash {h}")
    
    # Decode to hashes
    hashed = decode_block_states_hashed(palette, block_states)
    hash_data = hashed.data if hasattr(hashed, 'data') else hashed
    
    # Count unique hashes in actual data
    unique_hashes = set(hash_data)
    print(f"\nUnique hashes in block data: {len(unique_hashes)}")
    
    # Build hash_to_block mapping (same as canonicalize_chunk_level2)
    hash_to_block = {}
    for entry in palette:
        h = _hash_block_state(entry)
        h_str = str(h)
        if h_str not in hash_to_block:
            hash_to_block[h_str] = dict(entry)
    
    print(f"\nhash_to_block mapping ({len(hash_to_block)} entries):")
    for h_str, block in hash_to_block.items():
        print(f"  {h_str}: {block.get('Name')}")
    
    # Check which hashes from data are NOT in mapping
    missing_hashes = []
    for h in unique_hashes:
        if str(h) not in hash_to_block:
            missing_hashes.append(h)
    
    if missing_hashes:
        print(f"\n*** MISSING HASHES: {missing_hashes} ***")
        print("These hashes appear in block data but have no mapping!")
    
    # Now simulate reencode
    blocks = []
    for h in hash_data:
        h_str = str(h)
        if h_str in hash_to_block:
            blocks.append(dict(hash_to_block[h_str]))
        else:
            blocks.append({'Name': 'minecraft:air'})
            print(f"  Substituting air for missing hash {h}")
    
    # Encode back
    new_palette, new_states = encode_block_states(blocks)
    
    print(f"\nReencoded palette ({len(new_palette)} entries):")
    for i, entry in enumerate(new_palette):
        print(f"  [{i}] {entry.get('Name')}")
    
    # Find the difference
    orig_names = set(e.get('Name') for e in palette)
    new_names = set(e.get('Name') for e in new_palette)
    
    missing = orig_names - new_names
    added = new_names - orig_names
    
    if missing:
        print(f"\n*** MISSING BLOCKS: {missing} ***")
    if added:
        print(f"\n*** ADDED BLOCKS: {added} ***")


def check_hash_collisions():
    """Check if any common blocks have hash collisions."""
    print("\n=== Hash Collision Check ===")
    common_blocks = [
        {'Name': 'minecraft:air'},
        {'Name': 'minecraft:stone'},
        {'Name': 'minecraft:dirt'},
        {'Name': 'minecraft:grass_block', 'Properties': {'snowy': 'false'}},
        {'Name': 'minecraft:grass_block', 'Properties': {'snowy': 'true'}},
        {'Name': 'minecraft:water', 'Properties': {'level': '0'}},
        {'Name': 'minecraft:bedrock'},
        {'Name': 'minecraft:cave_air'},
    ]
    
    hashes = {}
    for block in common_blocks:
        h = _hash_block_state(block)
        name = block.get('Name')
        if h in hashes:
            print(f"COLLISION: {name} and {hashes[h]} both hash to {h}")
        else:
            hashes[h] = name
        print(f"{name}: {h}")


def test_semantic_equivalence(region_path: str, chunk_x: int, chunk_z: int, section_y: int):
    """Test if blocks are semantically equivalent after roundtrip."""
    from dragonbackup.chunk_diff import decode_block_states
    
    rf = RegionFile(region_path)
    result = rf.get_chunk_raw(chunk_x, chunk_z)
    if not result:
        return
    
    blob, _ = result
    raw = decompress_chunk_blob(blob)
    _, nbt = parse_nbt(raw, compressed=False)
    
    level = nbt.get('Level', nbt)
    sections = level.get('Sections', level.get('sections', []))
    
    target_section = None
    for sect in sections:
        if sect.get('Y', sect.get('y')) == section_y:
            target_section = sect
            break
    
    if not target_section:
        print(f"Section Y={section_y} not found")
        return
    
    palette = target_section.get('Palette', target_section.get('palette', []))
    block_states = target_section.get('BlockStates')
    
    if not palette or not block_states:
        print("No palette or block states")
        return
    
    # ORIGINAL: Decode to actual block dicts
    original_blocks = decode_block_states(palette, block_states)
    
    # ROUNDTRIP: hash-based canonicalize -> reencode -> decode again
    hashed = decode_block_states_hashed(palette, block_states)
    hash_data = hashed.data if hasattr(hashed, 'data') else hashed
    
    hash_to_block = {}
    for entry in palette:
        h = _hash_block_state(entry)
        h_str = str(h)
        if h_str not in hash_to_block:
            hash_to_block[h_str] = dict(entry)
    
    # Reconstruct blocks from hashes
    reconstructed_blocks = []
    for h in hash_data:
        h_str = str(h)
        if h_str in hash_to_block:
            reconstructed_blocks.append(dict(hash_to_block[h_str]))
        else:
            reconstructed_blocks.append({'Name': 'minecraft:air'})
            print(f"WARNING: Missing hash {h}")
    
    # Compare block by block
    print(f"\n=== Semantic Equivalence Test Y={section_y} ===")
    print(f"Original blocks: {len(original_blocks)}")
    print(f"Reconstructed blocks: {len(reconstructed_blocks)}")
    
    mismatches = []
    for i, (orig, recon) in enumerate(zip(original_blocks, reconstructed_blocks)):
        if orig != recon:
            mismatches.append((i, orig, recon))
    
    if mismatches:
        print(f"MISMATCHES: {len(mismatches)}")
        for i, orig, recon in mismatches[:10]:
            print(f"  [{i}] Original: {orig.get('Name')} vs Reconstructed: {recon.get('Name')}")
    else:
        print("PERFECT MATCH - All blocks semantically equivalent!")


def main():
    region_path = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    
    check_hash_collisions()
    
    # Analyze section Y=0 of chunk (0,0)
    analyze_single_section(region_path, 0, 0, 0)
    
    # Test semantic equivalence
    test_semantic_equivalence(region_path, 0, 0, 0)
    test_semantic_equivalence(region_path, 0, 0, 1)


if __name__ == '__main__':
    main()
