#!/usr/bin/env python3
"""Debug block mismatches in Nether chunks."""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.region import RegionFile
from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import load_snapshot_v2, _get_chunk_blob_v2
from dragonbackup.hashing import decompress_chunk_blob, hash_chunk_canonical
from dragonbackup.nbt import parse_nbt
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2, 
    canonicalize_chunk_level2_for_hash,
    decode_block_states
)

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')
STORE_PATH = os.path.join(os.path.dirname(__file__), '..', 'tmp/test_list_matching_12')

# One of the failing chunks
REGION_KEY = 'DIM-1/region/r.-1.-1.mca'
CHUNK_X, CHUNK_Z = 22, 15


def get_blocks_from_section(section):
    """Extract block list from a section."""
    # Try block_hashes (Level 2 canonicalized)
    if 'block_hashes' in section:
        hash_to_block = section.get('_hash_to_block', {})
        hashes = section['block_hashes']
        if hasattr(hashes, 'data'):
            hashes = hashes.data
        return [hash_to_block.get(str(h), {'Name': 'minecraft:air'}) for h in hashes]
    
    # Try decoded_blocks (Level 2 for hash)
    if 'decoded_blocks' in section:
        return None  # Can't reverse hashes
    
    # Try block_states + palette
    palette = section.get('palette', section.get('Palette'))
    block_states = section.get('block_states', section.get('BlockStates'))
    
    if palette and block_states:
        try:
            return decode_block_states(palette, block_states)
        except Exception as e:
            print(f"  Error decoding: {e}")
            return None
    
    return None


def compare_chunk_blocks(orig_nbt, restored_nbt):
    """Compare blocks between original and restored chunk."""
    orig_level = orig_nbt.get('Level', orig_nbt)
    rest_level = restored_nbt.get('Level', restored_nbt)
    
    orig_sections = orig_level.get('Sections', orig_level.get('sections', []))
    rest_sections = rest_level.get('Sections', rest_level.get('sections', []))
    
    orig_by_y = {s.get('Y', s.get('y')): s for s in orig_sections}
    rest_by_y = {s.get('Y', s.get('y')): s for s in rest_sections}
    
    print(f"\nOriginal sections: Y = {sorted(orig_by_y.keys())}")
    print(f"Restored sections: Y = {sorted(rest_by_y.keys())}")
    
    for y in sorted(set(orig_by_y.keys()) | set(rest_by_y.keys())):
        orig_sec = orig_by_y.get(y)
        rest_sec = rest_by_y.get(y)
        
        if orig_sec is None:
            print(f"\nY={y}: Missing in original")
            continue
        if rest_sec is None:
            print(f"\nY={y}: Missing in restored")
            continue
        
        orig_blocks = get_blocks_from_section(orig_sec)
        rest_blocks = get_blocks_from_section(rest_sec)
        
        if orig_blocks is None or rest_blocks is None:
            print(f"\nY={y}: Could not extract blocks")
            continue
        
        mismatches = 0
        examples = []
        for i, (ob, rb) in enumerate(zip(orig_blocks, rest_blocks)):
            orig_name = ob.get('Name', 'unknown') if isinstance(ob, dict) else str(ob)
            rest_name = rb.get('Name', 'unknown') if isinstance(rb, dict) else str(rb)
            if orig_name != rest_name:
                mismatches += 1
                if len(examples) < 5:
                    examples.append(f"  [{i}]: {orig_name} -> {rest_name}")
        
        if mismatches > 0:
            print(f"\nY={y}: {mismatches} block mismatches")
            for ex in examples:
                print(ex)


def main():
    print("=" * 60)
    print(f"Investigating Nether chunk corruption")
    print(f"Region: {REGION_KEY}, Chunk: ({CHUNK_X}, {CHUNK_Z})")
    print("=" * 60)
    
    # Load original chunk
    orig_path = os.path.join(WORLD_1, REGION_KEY)
    if not os.path.exists(orig_path):
        print(f"Original region not found: {orig_path}")
        return
    
    rf = RegionFile(orig_path)
    orig_result = rf.get_chunk_raw(CHUNK_X, CHUNK_Z)
    if not orig_result:
        print(f"Chunk not found in original")
        return
    
    orig_blob, _ = orig_result
    print(f"\nOriginal blob size: {len(orig_blob)} bytes")
    
    # Get restored chunk from store
    store = BackupStoreV2(STORE_PATH)
    manifest = load_snapshot_v2(store, 1)  # Snapshot 1 = World 1
    
    # Find the chunk version
    region_data = manifest.get('regions', {}).get(REGION_KEY, {})
    coord_key = f"{CHUNK_X},{CHUNK_Z}"
    ver_info = region_data.get(coord_key)
    print(f"\nChunk version info: {ver_info}")
    
    if ver_info is None:
        print("Chunk not in manifest")
        store.close()
        return
    
    if isinstance(ver_info, int):
        chunk_version = ver_info
    elif isinstance(ver_info, str) and ver_info.startswith("D:"):
        chunk_version = int(ver_info[2:])
    else:
        print(f"Unknown version format: {ver_info}")
        store.close()
        return
    
    print(f"Chunk version: {chunk_version}")
    
    # Check if it's a diff
    is_diff = store.chunks.is_diff(REGION_KEY, CHUNK_X, CHUNK_Z, chunk_version)
    print(f"Is diff: {is_diff}")
    
    restored_blob = _get_chunk_blob_v2(store, REGION_KEY, CHUNK_X, CHUNK_Z, chunk_version)
    store.close()
    
    if not restored_blob:
        print("Could not restore chunk from store")
        return
    
    print(f"Restored blob size: {len(restored_blob)} bytes")
    
    # Compare hashes
    orig_hash = hash_chunk_canonical(orig_blob, 'aggressive', use_level2=True)
    rest_hash = hash_chunk_canonical(restored_blob, 'aggressive', use_level2=True)
    print(f"\nOriginal hash: {orig_hash[:16]}...")
    print(f"Restored hash: {rest_hash[:16]}...")
    print(f"Hashes match: {orig_hash == rest_hash}")
    
    # Parse and compare blocks
    orig_raw = decompress_chunk_blob(orig_blob)
    rest_raw = decompress_chunk_blob(restored_blob)
    
    _, orig_nbt = parse_nbt(orig_raw, compressed=False)
    _, rest_nbt = parse_nbt(rest_raw, compressed=False)
    
    # Canonicalize both for fair comparison
    orig_canon = canonicalize_chunk_level2(orig_nbt)
    rest_canon = canonicalize_chunk_level2(rest_nbt)
    
    compare_chunk_blocks(orig_canon, rest_canon)


if __name__ == '__main__':
    main()
