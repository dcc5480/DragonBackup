#!/usr/bin/env python3
"""Debug the reencode process to find where blocks get corrupted."""
import os
import sys
import copy

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.nbt import parse_nbt, serialize_nbt, LongArray
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2,
    _reencode_blocks,
    decode_block_states,
    decode_block_states_hashed,
    encode_block_states,
    _hash_block_state
)
from dragonbackup.region import RegionFile

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')


def debug_single_section(region_path, chunk_x, chunk_z, section_y):
    """Debug reencode for a single section."""
    print(f"\n{'='*60}")
    print(f"Debug Section Y={section_y} in Chunk ({chunk_x}, {chunk_z})")
    print('='*60)
    
    rf = RegionFile(region_path)
    result = rf.get_chunk_raw(chunk_x, chunk_z)
    if not result:
        print("Chunk not found")
        return
    
    blob, _ = result
    raw = decompress_chunk_blob(blob)
    _, nbt = parse_nbt(raw, compressed=False)
    
    level = nbt.get('Level', nbt)
    sections = level.get('Sections', level.get('sections', []))
    
    target = None
    for sect in sections:
        if sect.get('Y', sect.get('y')) == section_y:
            target = sect
            break
    
    if not target:
        print("Section not found")
        return
    
    palette = target.get('Palette', target.get('palette', []))
    block_states = target.get('BlockStates')
    
    if not palette or not block_states:
        print("No palette or block states")
        return
    
    print(f"\nOriginal palette ({len(palette)} entries):")
    for i, entry in enumerate(palette[:5]):
        print(f"  [{i}] {entry.get('Name')}")
    if len(palette) > 5:
        print(f"  ... and {len(palette) - 5} more")
    
    # Step 1: Decode to dict-based blocks (original method)
    original_blocks = decode_block_states(palette, block_states)
    print(f"\nOriginal decoded blocks (first 20):")
    for i in range(min(20, len(original_blocks))):
        print(f"  [{i}] {original_blocks[i].get('Name')}")
    
    # Step 2: Decode to hashes
    hashed_blocks = decode_block_states_hashed(palette, block_states)
    hash_data = list(hashed_blocks.data if hasattr(hashed_blocks, 'data') else hashed_blocks)
    
    print(f"\nHashed blocks (first 20):")
    for i in range(min(20, len(hash_data))):
        print(f"  [{i}] hash={hash_data[i]}")
    
    # Step 3: Build hash_to_block mapping
    hash_to_block = {}
    for entry in palette:
        h = _hash_block_state(entry)
        h_str = str(h)
        if h_str not in hash_to_block:
            hash_to_block[h_str] = dict(entry)
    
    print(f"\nhash_to_block mapping ({len(hash_to_block)} entries):")
    for h_str, block in list(hash_to_block.items())[:5]:
        print(f"  {h_str}: {block.get('Name')}")
    
    # Step 4: Reconstruct blocks from hashes (like _reencode_blocks does)
    reconstructed_blocks = []
    missing_count = 0
    for h in hash_data:
        h_str = str(h)
        if h_str in hash_to_block:
            reconstructed_blocks.append(dict(hash_to_block[h_str]))
        else:
            reconstructed_blocks.append({'Name': 'minecraft:air'})
            missing_count += 1
    
    print(f"\nReconstructed blocks (first 20):")
    for i in range(min(20, len(reconstructed_blocks))):
        print(f"  [{i}] {reconstructed_blocks[i].get('Name')}")
    
    if missing_count > 0:
        print(f"\n*** WARNING: {missing_count} hashes not found in mapping! ***")
    
    # Step 5: Compare original vs reconstructed
    mismatches = 0
    for i, (orig, recon) in enumerate(zip(original_blocks, reconstructed_blocks)):
        if orig.get('Name') != recon.get('Name'):
            mismatches += 1
            if mismatches <= 5:
                print(f"\nMismatch at [{i}]: {orig.get('Name')} vs {recon.get('Name')}")
                print(f"  Hash at [{i}]: {hash_data[i]}")
                print(f"  Hash string: '{str(hash_data[i])}'")
                print(f"  In mapping: {str(hash_data[i]) in hash_to_block}")
    
    if mismatches == 0:
        print(f"\n*** Step 1-5 OK: {len(original_blocks)} blocks match! ***")
    else:
        print(f"\n*** CORRUPTION in decode/reconstruct: {mismatches} mismatches ***")
        return
    
    # Step 6: Encode reconstructed blocks back to palette format
    new_palette, new_block_states = encode_block_states(reconstructed_blocks)
    
    print(f"\nNew palette ({len(new_palette)} entries):")
    for i, entry in enumerate(new_palette[:5]):
        print(f"  [{i}] {entry.get('Name')}")
    
    # Step 7: Decode new format again
    final_blocks = decode_block_states(new_palette, new_block_states)
    
    print(f"\nFinal decoded blocks (first 20):")
    for i in range(min(20, len(final_blocks))):
        print(f"  [{i}] {final_blocks[i].get('Name')}")
    
    # Step 8: Compare original vs final
    final_mismatches = 0
    for i, (orig, final) in enumerate(zip(original_blocks, final_blocks)):
        if orig.get('Name') != final.get('Name'):
            final_mismatches += 1
            if final_mismatches <= 5:
                print(f"\nFinal mismatch at [{i}]: {orig.get('Name')} vs {final.get('Name')}")
    
    if final_mismatches == 0:
        print(f"\n*** SUCCESS: Full round-trip preserves all {len(original_blocks)} blocks! ***")
    else:
        print(f"\n*** CORRUPTION in encode/decode: {final_mismatches} mismatches ***")


def main():
    region_path = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    debug_single_section(region_path, 0, 0, 4)


if __name__ == '__main__':
    main()
