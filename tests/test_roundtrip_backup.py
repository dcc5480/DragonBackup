#!/usr/bin/env python
"""Minimal test to verify backup/restore roundtrip."""

import sys
import tempfile
import shutil
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import create_snapshot, load_snapshot
from dragonbackup.restore import restore_snapshot
from dragonbackup.region import RegionFile
from dragonbackup.hashing import hash_bytes, hash_chunk_content
from dragonbackup.normalize import NormalizeProfile

def test_roundtrip(world_path: Path):
    """Test backup and restore roundtrip."""
    world_path = Path(world_path)
    
    # Create temp directories
    with tempfile.TemporaryDirectory() as tmpdir:
        tmpdir = Path(tmpdir)
        store_path = tmpdir / "store"
        restore_path = tmpdir / "restored"
        
        print(f"World: {world_path}")
        print(f"Store: {store_path}")
        print(f"Restore: {restore_path}")
        print()
        
        # Create backup
        store = BackupStore(store_path)
        print("Creating backup with --normalize strict --no-base...")
        snapshot_id = create_snapshot(
            world_path, store,
            name="test",
            normalize=NormalizeProfile.STRICT,
            base_snapshot=None,
            verbose=True
        )
        print(f"\nSnapshot ID: {snapshot_id}")
        print()
        
        # Verify some stored chunks
        print("Verifying stored chunks...")
        manifest = load_snapshot(store, snapshot_id)
        
        sample_count = 0
        for region_key, chunks in manifest.get("regions", {}).items():
            if not isinstance(chunks, dict):
                continue
            
            region_path = world_path / region_key
            if not region_path.exists():
                continue
            
            region = RegionFile(region_path)
            
            for coord, stored_hash in chunks.items():
                if sample_count >= 5:
                    break
                if coord.startswith('_'):
                    continue
                
                x, z = map(int, coord.split(','))
                chunk = region.get_chunk(x, z)
                if chunk is None:
                    continue
                
                original_blob = chunk.get_raw_blob()
                stored_blob = store.chunks.get(stored_hash)
                
                print(f"  {region_key} ({x},{z}):")
                print(f"    Original blob: {len(original_blob)} bytes")
                print(f"    Blob hash: {hash_bytes(original_blob)[:16]}...")
                print(f"    Content hash: {hash_chunk_content(original_blob)[:16]}...")
                print(f"    Manifest hash: {stored_hash[:16]}...")
                
                if stored_blob is None:
                    print(f"    ERROR: Stored blob NOT FOUND!")
                else:
                    print(f"    Stored blob: {len(stored_blob)} bytes")
                    if original_blob == stored_blob:
                        print(f"    Match: YES")
                    else:
                        print(f"    Match: NO - MISMATCH!")
                        print(f"    Stored blob hash: {hash_bytes(stored_blob)[:16]}...")
                
                sample_count += 1
            
            if sample_count >= 5:
                break
        
        print()
        
        # Restore
        print("Restoring backup...")
        success = restore_snapshot(store, snapshot_id, restore_path, verbose=True)
        print(f"\nRestore success: {success}")
        print()
        
        # Compare restored chunks to original
        print("Comparing restored to original...")
        
        mismatch_count = 0
        match_count = 0
        
        for region_key, chunks in manifest.get("regions", {}).items():
            if not isinstance(chunks, dict):
                continue
            
            original_region_path = world_path / region_key
            restored_region_path = restore_path / region_key
            
            if not original_region_path.exists():
                continue
            if not restored_region_path.exists():
                print(f"  ERROR: Restored region missing: {region_key}")
                mismatch_count += 1
                continue
            
            original_region = RegionFile(original_region_path)
            restored_region = RegionFile(restored_region_path)
            
            for coord in chunks:
                if coord.startswith('_'):
                    continue
                
                x, z = map(int, coord.split(','))
                
                original_chunk = original_region.get_chunk(x, z)
                restored_chunk = restored_region.get_chunk(x, z)
                
                if original_chunk is None and restored_chunk is None:
                    continue
                
                if original_chunk is None:
                    print(f"  {region_key} ({x},{z}): Original missing but restored exists!")
                    mismatch_count += 1
                    continue
                
                if restored_chunk is None:
                    print(f"  {region_key} ({x},{z}): Restored missing!")
                    mismatch_count += 1
                    continue
                
                original_blob = original_chunk.get_raw_blob()
                restored_blob = restored_chunk.get_raw_blob()
                
                if original_blob == restored_blob:
                    match_count += 1
                else:
                    print(f"  {region_key} ({x},{z}): MISMATCH!")
                    print(f"    Original: {len(original_blob)} bytes, compression={original_chunk.compression}")
                    print(f"    Restored: {len(restored_blob)} bytes, compression={restored_chunk.compression}")
                    mismatch_count += 1
                    
                    if mismatch_count >= 5:
                        break
            
            if mismatch_count >= 5:
                break
        
        print()
        print(f"Results: {match_count} matches, {mismatch_count} mismatches")
        
        return mismatch_count == 0


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument('world', type=Path, help='Path to Minecraft world')
    args = parser.parse_args()
    
    success = test_roundtrip(args.world)
    sys.exit(0 if success else 1)
