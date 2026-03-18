#!/usr/bin/env python3
"""Profile full backup and validation operations."""

import cProfile
import pstats
import io
import time
import sys
import os
import tempfile
import shutil

sys.path.insert(0, 'src')


def profile_backup_and_validation(world_base: str, name: str):
    """Profile full backup of two world versions and validation."""
    from mcbackup.cli import backup_world
    from mcbackup.validate import validate_snapshot_v2
    from mcbackup.storage import SnapshotStore
    
    # Find world versions
    subdirs = sorted([d for d in os.listdir(world_base) 
                      if os.path.isdir(os.path.join(world_base, d)) and not d.startswith('.')])
    
    if len(subdirs) < 2:
        print(f"Need at least 2 world versions in {world_base}")
        return
    
    world1 = os.path.join(world_base, subdirs[0])
    world2 = os.path.join(world_base, subdirs[1])
    
    print(f"\n{'='*60}")
    print(f"PROFILING: {name}")
    print(f"{'='*60}")
    print(f"World 1: {subdirs[0]}")
    print(f"World 2: {subdirs[1]}")
    
    # Create temp directory for backup
    with tempfile.TemporaryDirectory() as tmpdir:
        backup_dir = os.path.join(tmpdir, 'backup')
        os.makedirs(backup_dir)
        
        # Profile first backup (full snapshot)
        print(f"\n--- First backup (full snapshot) ---")
        t0 = time.perf_counter()
        
        pr1 = cProfile.Profile()
        pr1.enable()
        backup_world(world1, backup_dir, tag="v1")
        pr1.disable()
        
        backup1_time = time.perf_counter() - t0
        print(f"Time: {backup1_time:.2f}s")
        
        # Get top functions
        s1 = io.StringIO()
        ps1 = pstats.Stats(pr1, stream=s1).sort_stats('cumulative')
        ps1.print_stats(15)
        print("\nTop functions:")
        print(s1.getvalue())
        
        # Profile second backup (incremental with diffs)
        print(f"\n--- Second backup (incremental) ---")
        t0 = time.perf_counter()
        
        pr2 = cProfile.Profile()
        pr2.enable()
        backup_world(world2, backup_dir, tag="v2")
        pr2.disable()
        
        backup2_time = time.perf_counter() - t0
        print(f"Time: {backup2_time:.2f}s")
        
        # Get top functions
        s2 = io.StringIO()
        ps2 = pstats.Stats(pr2, stream=s2).sort_stats('cumulative')
        ps2.print_stats(20)
        print("\nTop functions:")
        print(s2.getvalue())
        
        # Profile validation
        print(f"\n--- Validation ---")
        store = SnapshotStore(backup_dir)
        
        # Find latest snapshot
        snapshots = store.list_snapshots()
        if not snapshots:
            print("No snapshots found")
            return
        
        latest = snapshots[-1]
        print(f"Validating snapshot: {latest.tag}")
        
        t0 = time.perf_counter()
        
        pr3 = cProfile.Profile()
        pr3.enable()
        result = validate_snapshot_v2(store, latest.version)
        pr3.disable()
        
        validate_time = time.perf_counter() - t0
        print(f"Time: {validate_time:.2f}s")
        print(f"Result: {result}")
        
        # Get top functions
        s3 = io.StringIO()
        ps3 = pstats.Stats(pr3, stream=s3).sort_stats('cumulative')
        ps3.print_stats(20)
        print("\nTop functions:")
        print(s3.getvalue())


def profile_specific_worlds(world1_path: str, world2_path: str, name: str):
    """Profile backup and validation of two specific world paths."""
    from mcbackup.snapshot_v2 import create_snapshot_v2
    from mcbackup.validate import validate_snapshot_v2
    from mcbackup.store_v2 import BackupStoreV2
    from mcbackup.normalize import NormalizeProfile
    
    if not os.path.exists(world1_path) or not os.path.exists(world2_path):
        print(f"Worlds not found: {world1_path} or {world2_path}")
        return
    
    print(f"\n{'='*60}")
    print(f"PROFILING: {name}")
    print(f"{'='*60}")
    print(f"World 1: {world1_path}")
    print(f"World 2: {world2_path}")
    
    # Create temp directory for backup
    with tempfile.TemporaryDirectory() as tmpdir:
        backup_dir = os.path.join(tmpdir, 'backup')
        os.makedirs(backup_dir)
        
        store = BackupStoreV2(backup_dir)
        normalize = NormalizeProfile.STRICT
        
        # Profile first backup (full snapshot)
        print(f"\n--- First backup (full snapshot) ---")
        t0 = time.perf_counter()
        
        pr1 = cProfile.Profile()
        pr1.enable()
        create_snapshot_v2(world1_path, store, name="v1", normalize=normalize)
        pr1.disable()
        
        backup1_time = time.perf_counter() - t0
        print(f"Time: {backup1_time:.2f}s")
        
        # Get top functions
        s1 = io.StringIO()
        ps1 = pstats.Stats(pr1, stream=s1).sort_stats('cumulative')
        ps1.print_stats(15)
        print("\nTop functions:")
        print(s1.getvalue())
        
        # Profile second backup (incremental with diffs)
        print(f"\n--- Second backup (incremental) ---")
        t0 = time.perf_counter()
        
        pr2 = cProfile.Profile()
        pr2.enable()
        create_snapshot_v2(world2_path, store, name="v2", normalize=normalize)
        pr2.disable()
        
        backup2_time = time.perf_counter() - t0
        print(f"Time: {backup2_time:.2f}s")
        
        # Get top functions
        s2 = io.StringIO()
        ps2 = pstats.Stats(pr2, stream=s2).sort_stats('cumulative')
        ps2.print_stats(20)
        print("\nTop functions:")
        print(s2.getvalue())
        
        # Profile validation
        print(f"\n--- Validation ---")
        
        # Find latest snapshot
        snapshots = store.list_snapshots()
        if not snapshots:
            print("No snapshots found")
            return
        
        latest = snapshots[-1]
        # Handle both tuple (version, name) and object formats
        latest_version = latest[0] if isinstance(latest, tuple) else latest.version
        latest_name = latest[1] if isinstance(latest, tuple) else getattr(latest, 'tag', str(latest_version))
        # Use 0-indexed snapshot number (second snapshot = 1)
        snapshot_index = len(snapshots) - 1
        print(f"Validating snapshot: {latest_name} (index {snapshot_index})")
        
        t0 = time.perf_counter()
        
        pr3 = cProfile.Profile()
        pr3.enable()
        from pathlib import Path
        result = validate_snapshot_v2(store, snapshot_index, Path(world2_path))
        pr3.disable()
        
        validate_time = time.perf_counter() - t0
        print(f"Time: {validate_time:.2f}s")
        print(f"Result: {result}")
        
        # Get top functions
        s3 = io.StringIO()
        ps3 = pstats.Stats(pr3, stream=s3).sort_stats('cumulative')
        ps3.print_stats(20)
        print("\nTop functions:")
        print(s3.getvalue())


if __name__ == '__main__':
    # Specific worlds as requested
    profile_specific_worlds(
        "Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-0",
        "Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-1",
        "MINECRAFT 1.14.1"
    )
    
    profile_specific_worlds(
        "Sample Worlds/Tests/the-1710-pack/world-monthly.21",
        "Sample Worlds/Tests/the-1710-pack/world-monthly.11",
        "MINECRAFT 1.7.10"
    )
