#!/usr/bin/env python
"""Compare region file structure between original and restored."""

import sys
import struct
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import create_snapshot, load_snapshot
from dragonbackup.restore import restore_snapshot
from dragonbackup.normalize import NormalizeProfile

def compare_region_files(original_path: Path, restored_path: Path):
    """Compare two region files byte by byte and structurally."""
    
    with open(original_path, 'rb') as f:
        original_data = f.read()
    with open(restored_path, 'rb') as f:
        restored_data = f.read()
    
    print(f"Original size: {len(original_data)} bytes")
    print(f"Restored size: {len(restored_data)} bytes")
    
    if original_data == restored_data:
        print("Files are IDENTICAL")
        return True
    
    print("Files DIFFER - analyzing...")
    
    # Compare location tables
    print("\nLocation table comparison:")
    for i in range(min(1024, len(original_data)//4, len(restored_data)//4)):
        orig_entry = struct.unpack('>I', original_data[i*4:(i+1)*4])[0]
        rest_entry = struct.unpack('>I', restored_data[i*4:(i+1)*4])[0]
        
        if orig_entry != rest_entry:
            orig_offset = orig_entry >> 8
            orig_sectors = orig_entry & 0xFF
            rest_offset = rest_entry >> 8
            rest_sectors = rest_entry & 0xFF
            
            x = i % 32
            z = i // 32
            print(f"  Chunk ({x},{z}): orig=({orig_offset}, {orig_sectors}) vs rest=({rest_offset}, {rest_sectors})")
    
    # Compare chunk at location
    print("\nComparing first few chunks in detail:")
    for i in range(min(5, 1024)):
        orig_entry = struct.unpack('>I', original_data[i*4:(i+1)*4])[0]
        rest_entry = struct.unpack('>I', restored_data[i*4:(i+1)*4])[0]
        
        orig_offset = orig_entry >> 8
        orig_sectors = orig_entry & 0xFF
        rest_offset = rest_entry >> 8
        rest_sectors = rest_entry & 0xFF
        
        if orig_offset == 0:
            continue
        
        x = i % 32
        z = i // 32
        
        # Read chunk data
        orig_chunk_start = orig_offset * 4096
        rest_chunk_start = rest_offset * 4096
        
        if orig_chunk_start + 5 <= len(original_data):
            orig_header = original_data[orig_chunk_start:orig_chunk_start+5]
            orig_length = struct.unpack('>I', orig_header[:4])[0]
            orig_compression = orig_header[4]
        else:
            orig_length = 0
            orig_compression = 0
        
        if rest_chunk_start + 5 <= len(restored_data):
            rest_header = restored_data[rest_chunk_start:rest_chunk_start+5]
            rest_length = struct.unpack('>I', rest_header[:4])[0]
            rest_compression = rest_header[4]
        else:
            rest_length = 0
            rest_compression = 0
        
        print(f"  Chunk ({x},{z}):")
        print(f"    Original: offset={orig_offset}, sectors={orig_sectors}, length={orig_length}, compression={orig_compression}")
        print(f"    Restored: offset={rest_offset}, sectors={rest_sectors}, length={rest_length}, compression={rest_compression}")
        
        # Compare actual chunk bytes
        if orig_length > 0 and rest_length > 0:
            orig_chunk = original_data[orig_chunk_start:orig_chunk_start + 4 + orig_length]
            rest_chunk = restored_data[rest_chunk_start:rest_chunk_start + 4 + rest_length]
            
            if orig_chunk == rest_chunk:
                print(f"    Chunk data: IDENTICAL")
            else:
                print(f"    Chunk data: DIFFERENT!")
                print(f"      Original bytes: {orig_chunk[:20].hex()}...")
                print(f"      Restored bytes: {rest_chunk[:20].hex()}...")
    
    return False


def main():
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument('world', type=Path, help='Path to Minecraft world')
    args = parser.parse_args()
    
    world_path = Path(args.world)
    
    with tempfile.TemporaryDirectory() as tmpdir:
        tmpdir = Path(tmpdir)
        store_path = tmpdir / "store"
        restore_path = tmpdir / "restored"
        
        # Create backup and restore
        store = BackupStore(store_path)
        snapshot_id = create_snapshot(
            world_path, store, name="test",
            normalize=NormalizeProfile.STRICT,
            compression=None, base_snapshot=None,
            verbose=False
        )
        
        restore_snapshot(store, snapshot_id, restore_path, verbose=False)
        
        # Compare first region file found
        region_files = list((world_path / "region").glob("*.mca"))
        if not region_files:
            print("No region files found")
            return
        
        original_region = region_files[0]
        restored_region = restore_path / "region" / original_region.name
        
        print(f"Comparing: {original_region.name}")
        print()
        
        compare_region_files(original_region, restored_region)


if __name__ == '__main__':
    main()
