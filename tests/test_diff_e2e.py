#!/usr/bin/env python
"""End-to-end test of chunk diff backup and restore with recursive diffs."""

import sys
import shutil
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import create_snapshot, load_snapshot
from dragonbackup.restore import restore_snapshot
from dragonbackup.normalize import NormalizeProfile

def main():
    # Use existing test world versions (3 versions to test recursive diffs)
    world_v0 = Path("Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-0")
    world_v1 = Path("Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-1")
    world_v2 = Path("Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-2")
    
    if not world_v0.exists() or not world_v1.exists() or not world_v2.exists():
        print("Test worlds not found, skipping E2E test")
        return
    
    # Create temp directory for test
    with tempfile.TemporaryDirectory() as tmpdir:
        store_path = Path(tmpdir) / "store"
        store = BackupStore(store_path)
        
        print("=== Testing chunk diff system with recursive diffs ===\n")
        
        # Create first snapshot (baseline) - no diffs possible
        print("1. Creating baseline snapshot (v0)...")
        snapshot0 = create_snapshot(
            world_v0, store,
            name="v0 baseline",
            normalize=NormalizeProfile.AGGRESSIVE,
            enable_diffs=True,
            diff_normalize='aggressive',
            verbose=True
        )
        print(f"   Snapshot: {snapshot0}\n")
        
        # Create second snapshot - diffs against v0
        print("2. Creating snapshot v1 (diffs against v0)...")
        snapshot1 = create_snapshot(
            world_v1, store,
            name="v1 with diffs",
            normalize=NormalizeProfile.AGGRESSIVE,
            base_snapshot=snapshot0,
            enable_diffs=True,
            diff_normalize='aggressive',
            diff_threshold=0.5,
            verbose=True
        )
        print(f"   Snapshot: {snapshot1}\n")
        
        # Create third snapshot - this tests RECURSIVE diffs
        # v2 chunks should diff against v1 chunks, even though v1 chunks are stored as diffs
        print("3. Creating snapshot v2 (RECURSIVE diffs - should diff against v1's diff-based chunks)...")
        snapshot2 = create_snapshot(
            world_v2, store,
            name="v2 recursive diffs",
            normalize=NormalizeProfile.AGGRESSIVE,
            base_snapshot=snapshot1,
            enable_diffs=True,
            diff_normalize='aggressive',
            diff_threshold=0.5,
            verbose=True
        )
        print(f"   Snapshot: {snapshot2}\n")
        
        # Check stats
        stats = store.stats()
        print("4. Store stats:")
        print(f"   Chunks: {stats['chunks']}")
        print(f"   Diffs: {stats['diffs']}")
        print(f"   Chunks size: {stats['chunks_size'] / 1024:.1f} KB")
        print(f"   Diffs size: {stats['diffs_size'] / 1024:.1f} KB")
        print()
        
        # Load manifests to check for D: prefixed hashes
        manifest1 = load_snapshot(store, snapshot1)
        manifest2 = load_snapshot(store, snapshot2)
        
        diff_count_v1 = sum(1 for r in manifest1.get('regions', {}).values() 
                           if isinstance(r, dict) 
                           for h in r.values() 
                           if isinstance(h, str) and h.startswith('D:'))
        diff_count_v2 = sum(1 for r in manifest2.get('regions', {}).values() 
                           if isinstance(r, dict) 
                           for h in r.values() 
                           if isinstance(h, str) and h.startswith('D:'))
        
        print(f"5. Diff-based chunks:")
        print(f"   v1: {diff_count_v1} diffs")
        print(f"   v2: {diff_count_v2} diffs (should be similar if recursive works)")
        print()
        
        # Restore v2 and verify (this tests recursive diff restoration)
        restore_path = Path(tmpdir) / "restored_v2"
        print("6. Restoring v2 snapshot (tests recursive diff resolution)...")
        success = restore_snapshot(store, snapshot2, restore_path, verbose=True)
        
        if success:
            print("\n   SUCCESS: Restoration completed!")
            region_files = list(restore_path.rglob("*.mca"))
            other_files = [f for f in restore_path.rglob("*") if f.is_file() and not f.suffix == '.mca']
            print(f"   Region files: {len(region_files)}")
            print(f"   Other files: {len(other_files)}")
        else:
            print("\n   FAILED: Restoration failed")

if __name__ == "__main__":
    main()
