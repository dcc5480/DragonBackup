#!/usr/bin/env python3
"""Test the V2 version-based backup system."""

import sys
import shutil
from pathlib import Path

# Add src to path
sys.path.insert(0, str(Path(__file__).parent.parent / "src"))

from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import create_snapshot_v2, list_snapshots_v2
from dragonbackup.restore_v2 import restore_snapshot_v2, verify_snapshot_v2
from dragonbackup.normalize import NormalizeProfile


def main():
    # Test world paths - three versions of the same world
    base_path = Path("Sample Worlds/Tests/vanilla-1.14.1")
    world_versions = [
        base_path / "Test-1_14_1-0",
        base_path / "Test-1_14_1-1",
        base_path / "Test-1_14_1-2",
    ]
    
    for wp in world_versions:
        if not wp.exists():
            print(f"Test world not found: {wp}")
            return 1
    
    # Create test store
    store_path = Path("tmp/test_backups_v2")
    if store_path.exists():
        shutil.rmtree(store_path)
    
    store = BackupStoreV2(store_path)
    
    print("=" * 60)
    print("Testing V2 version-based backup system")
    print("=" * 60)
    
    # Create snapshots for each world version
    for i, world_path in enumerate(world_versions):
        print(f"\n--- Creating snapshot {i} from {world_path.name} ---")
        version = create_snapshot_v2(
            world_path,
            store,
            name=f"Backup {i}",
            normalize=NormalizeProfile.AGGRESSIVE,
            enable_diffs=True,
            verbose=True
        )
        print(f"Created version: {version}")
    
    # List snapshots
    print("\n--- Listing snapshots ---")
    snapshots = list_snapshots_v2(store)
    for s in snapshots:
        print(f"  Version {s['version']}: {s.get('name', 'unnamed')}, "
              f"{s['chunks']} chunks, {s['total_new_size']/1024:.1f} KB new")
    
    # Verify snapshots
    print("\n--- Verifying snapshots ---")
    for s in snapshots:
        result = verify_snapshot_v2(store, s['version'], verbose=True)
    
    # Show store stats
    print("\n--- Store statistics ---")
    stats = store.stats()
    for k, v in stats.items():
        if 'size' in k:
            print(f"  {k}: {v/1024:.1f} KB")
        else:
            print(f"  {k}: {v}")
    
    # Test restore (restore the latest version)
    print("\n--- Testing restore ---")
    restore_path = Path("tmp/test_restore_v2")
    if restore_path.exists():
        shutil.rmtree(restore_path)
    
    latest_version = store.list_snapshot_versions()[-1]
    success = restore_snapshot_v2(store, latest_version, restore_path, verbose=True)
    print(f"Restore success: {success}")
    
    # Show disk usage
    print("\n--- Disk usage ---")
    import subprocess
    result = subprocess.run(['du', '-sh', str(store_path)], capture_output=True, text=True)
    print(f"  Store: {result.stdout.strip()}")
    
    store.close()
    print("\nTest complete!")
    return 0


if __name__ == '__main__':
    sys.exit(main())
