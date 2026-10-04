#!/usr/bin/env python
"""Analyze how palette/BlockStates change between chunk versions."""

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import load_snapshot, resolve_snapshot_hashes
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.nbt import parse_nbt

def decode_block_states(palette, block_states_long_array, blocks_per_section=4096):
    """Decode bit-packed BlockStates array using palette."""
    if not block_states_long_array or not palette:
        return None
    
    data = block_states_long_array.data if hasattr(block_states_long_array, 'data') else block_states_long_array
    if not data:
        return None
    
    # Calculate bits per block from palette size
    palette_size = len(palette)
    bits_per_block = max(4, (palette_size - 1).bit_length())
    
    # Decode blocks
    blocks = []
    bit_index = 0
    
    for _ in range(blocks_per_section):
        long_index = bit_index // 64
        if long_index >= len(data):
            break
        
        bit_offset = bit_index % 64
        
        # Handle crossing long boundary
        if bit_offset + bits_per_block <= 64:
            value = (data[long_index] >> bit_offset) & ((1 << bits_per_block) - 1)
        else:
            # Crosses boundary - need bits from two longs
            bits_in_first = 64 - bit_offset
            bits_in_second = bits_per_block - bits_in_first
            value = (data[long_index] >> bit_offset) & ((1 << bits_in_first) - 1)
            if long_index + 1 < len(data):
                value |= (data[long_index + 1] & ((1 << bits_in_second) - 1)) << bits_in_first
        
        blocks.append(value)
        bit_index += bits_per_block
    
    return blocks

def main():
    store = BackupStore(Path("src/test_backups_agg"))
    snapshots = sorted(store.list_snapshots())
    
    m1 = resolve_snapshot_hashes(store, load_snapshot(store, snapshots[0]))
    m2 = resolve_snapshot_hashes(store, load_snapshot(store, snapshots[1]))
    
    # Find a chunk that changed - preferably with actual block changes
    # Try Nether chunks which showed palette changes in earlier analysis
    region_key = 'DIM-1/region/r.-1.-1.mca'
    r1 = m1['regions'].get(region_key, {})
    r2 = m2['regions'].get(region_key, {})
    
    # Chunks that had Palette changes per earlier analysis
    for coord in ['15,23', '17,28', '24,30']:  # These had palette changes
        h1, h2 = r1.get(coord), r2.get(coord)
        if not h1 or not h2 or h1 == h2:
            continue
        
        print(f"=== Chunk {region_key} {coord} ===\n")
        
        blob1 = store.chunks.get(h1)
        blob2 = store.chunks.get(h2)
        raw1 = decompress_chunk_blob(blob1)
        raw2 = decompress_chunk_blob(blob2)
        _, nbt1 = parse_nbt(raw1, compressed=False)
        _, nbt2 = parse_nbt(raw2, compressed=False)
        
        level1 = nbt1.get('Level', nbt1)
        level2 = nbt2.get('Level', nbt2)
        
        sections1 = {s.get('Y'): s for s in level1.get('Sections', level1.get('sections', []))}
        sections2 = {s.get('Y'): s for s in level2.get('Sections', level2.get('sections', []))}
        
        # Compare sections
        all_ys = set(sections1.keys()) | set(sections2.keys())
        
        for y in sorted(all_ys):
            s1 = sections1.get(y)
            s2 = sections2.get(y)
            
            if s1 is None or s2 is None:
                print(f"Section Y={y}: {'added' if s2 else 'removed'}")
                continue
            
            p1 = s1.get('Palette', [])
            p2 = s2.get('Palette', [])
            bs1 = s1.get('BlockStates')
            bs2 = s2.get('BlockStates')
            
            # Extract palette block names
            names1 = [b.get('Name', str(b)) if isinstance(b, dict) else str(b) for b in p1]
            names2 = [b.get('Name', str(b)) if isinstance(b, dict) else str(b) for b in p2]
            
            if names1 == names2 and bs1 == bs2:
                continue
            
            print(f"Section Y={y}:")
            print(f"  Palette v1 ({len(p1)}): {names1[:5]}{'...' if len(names1) > 5 else ''}")
            print(f"  Palette v2 ({len(p2)}): {names2[:5]}{'...' if len(names2) > 5 else ''}")
            
            # Decode and compare block indices
            if bs1 and bs2:
                blocks1 = decode_block_states(p1, bs1)
                blocks2 = decode_block_states(p2, bs2)
                
                if blocks1 and blocks2:
                    # Count how many blocks changed
                    same = sum(1 for a, b in zip(blocks1, blocks2) if a == b)
                    diff = len(blocks1) - same
                    print(f"  BlockStates indices: {diff}/4096 indices changed")
                    
                    # Now compare actual block types
                    blocks1_names = [names1[i] if i < len(names1) else '?' for i in blocks1]
                    blocks2_names = [names2[i] if i < len(names2) else '?' for i in blocks2]
                    
                    type_same = sum(1 for a, b in zip(blocks1_names, blocks2_names) if a == b)
                    type_diff = len(blocks1_names) - type_same
                    print(f"  Actual block types: {type_diff}/4096 blocks changed")
                    
                    if type_diff > 0 and type_diff < 20:
                        # Show what changed
                        for i, (a, b) in enumerate(zip(blocks1_names, blocks2_names)):
                            if a != b:
                                print(f"    pos {i}: {a.split(':')[-1]} -> {b.split(':')[-1]}")
            print()
        
        print()
        break  # Just show one chunk for now

if __name__ == "__main__":
    main()
