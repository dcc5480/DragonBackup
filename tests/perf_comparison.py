#!/usr/bin/env python3
"""Performance comparison between V1 (hash-based) and V2 (version-based) storage systems."""

import sys
import shutil
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / "src"))

from dragonbackup.store import BackupStore
from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot import create_snapshot, get_latest_snapshot
from dragonbackup.snapshot_v2 import create_snapshot_v2
from dragonbackup.restore import restore_snapshot
from dragonbackup.restore_v2 import restore_snapshot_v2
from dragonbackup.normalize import NormalizeProfile


def time_operation(name, func):
    """Time an operation and return (result, elapsed_time)."""
    print(f"  {name}...", end="", flush=True)
    start = time.perf_counter()
    result = func()
    elapsed = time.perf_counter() - start
    print(f" {elapsed:.2f}s")
    return result, elapsed


def run_v1_test(world_versions, store_path, restore_path):
    """Run V1 backup and restore tests."""
    if store_path.exists():
        shutil.rmtree(store_path)
    if restore_path.exists():
        shutil.rmtree(restore_path)
    
    store = BackupStore(store_path)
    timings = {"backup": [], "restore": []}
    
    # Backup each world version
    for i, world_path in enumerate(world_versions):
        base = get_latest_snapshot(store) if i > 0 else None
        
        def do_backup():
            return create_snapshot(
                world_path,
                store,
                name=f"V1 Backup {i}",
                normalize=NormalizeProfile.AGGRESSIVE,
                base_snapshot=base,
                enable_diffs=True,
                diff_threshold=0.5,
                verbose=False
            )
        
        _, elapsed = time_operation(f"Backup {i} ({world_path.name})", do_backup)
        timings["backup"].append(elapsed)
    
    # Restore latest snapshot
    def do_restore():
        latest = get_latest_snapshot(store)
        return restore_snapshot(store, latest, restore_path, verbose=False)
    
    _, elapsed = time_operation("Restore latest", do_restore)
    timings["restore"].append(elapsed)
    
    return timings


def run_v2_test(world_versions, store_path, restore_path):
    """Run V2 backup and restore tests."""
    if store_path.exists():
        shutil.rmtree(store_path)
    if restore_path.exists():
        shutil.rmtree(restore_path)
    
    store = BackupStoreV2(store_path)
    timings = {"backup": [], "restore": []}
    
    # Backup each world version
    for i, world_path in enumerate(world_versions):
        def do_backup():
            return create_snapshot_v2(
                world_path,
                store,
                name=f"V2 Backup {i}",
                normalize=NormalizeProfile.AGGRESSIVE,
                enable_diffs=True,
                diff_threshold=0.5,
                verbose=False
            )
        
        _, elapsed = time_operation(f"Backup {i} ({world_path.name})", do_backup)
        timings["backup"].append(elapsed)
    
    # Restore latest snapshot
    def do_restore():
        latest = store.list_snapshot_versions()[-1]
        return restore_snapshot_v2(store, latest, restore_path, verbose=False)
    
    _, elapsed = time_operation("Restore latest", do_restore)
    timings["restore"].append(elapsed)
    
    store.close()
    return timings


def main():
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
    
    print("=" * 70)
    print("Performance Comparison: V1 (hash-based) vs V2 (version-based)")
    print("=" * 70)
    print(f"Test worlds: {[w.name for w in world_versions]}")
    print()
    
    # Run V1 tests
    print("--- V1 (Hash-based) ---")
    v1_timings = run_v1_test(
        world_versions,
        Path("tmp/perf_v1"),
        Path("tmp/perf_v1_restore")
    )
    
    print()
    
    # Run V2 tests
    print("--- V2 (Version-based) ---")
    v2_timings = run_v2_test(
        world_versions,
        Path("tmp/perf_v2"),
        Path("tmp/perf_v2_restore")
    )
    
    print()
    print("=" * 70)
    print("Results Summary")
    print("=" * 70)
    
    # Backup comparison
    print("\nBackup Times:")
    print(f"{'Snapshot':<20} {'V1 (s)':<12} {'V2 (s)':<12} {'Ratio':<10} {'Delta':<10}")
    print("-" * 64)
    
    for i in range(len(world_versions)):
        v1_time = v1_timings["backup"][i]
        v2_time = v2_timings["backup"][i]
        ratio = v2_time / v1_time if v1_time > 0 else 0
        delta = v2_time - v1_time
        label = "Initial" if i == 0 else f"Incremental {i}"
        print(f"{label:<20} {v1_time:<12.2f} {v2_time:<12.2f} {ratio:<10.2f}x {delta:+.2f}s")
    
    v1_total_backup = sum(v1_timings["backup"])
    v2_total_backup = sum(v2_timings["backup"])
    ratio = v2_total_backup / v1_total_backup if v1_total_backup > 0 else 0
    print("-" * 64)
    print(f"{'Total Backup':<20} {v1_total_backup:<12.2f} {v2_total_backup:<12.2f} {ratio:<10.2f}x {v2_total_backup - v1_total_backup:+.2f}s")
    
    # Restore comparison
    print("\nRestore Times:")
    v1_restore = v1_timings["restore"][0]
    v2_restore = v2_timings["restore"][0]
    ratio = v2_restore / v1_restore if v1_restore > 0 else 0
    print(f"{'Latest snapshot':<20} {v1_restore:<12.2f} {v2_restore:<12.2f} {ratio:<10.2f}x {v2_restore - v1_restore:+.2f}s")
    
    # Disk usage
    print("\nDisk Usage:")
    import subprocess
    for name, path in [("V1", "tmp/perf_v1"), ("V2", "tmp/perf_v2")]:
        result = subprocess.run(['du', '-sh', path], capture_output=True, text=True)
        print(f"  {name}: {result.stdout.strip().split()[0]}")
    
    # Analysis
    print("\n" + "=" * 70)
    print("Analysis")
    print("=" * 70)
    
    # Check if V2 is within 2x of V1
    if ratio <= 2.0:
        print(f"✓ V2 backup is within 2x of V1 ({ratio:.2f}x)")
    else:
        print(f"✗ V2 backup exceeds 2x of V1 ({ratio:.2f}x) - NEEDS INVESTIGATION")
        
        # Analyze where the extra time comes from
        print("\nPotential causes:")
        print("  - V2 loads and hashes previous chunks for change detection")
        print("  - SQLite operations may have overhead")
        print("  - Diff computation on changed chunks")
    
    return 0


if __name__ == '__main__':
    sys.exit(main())
