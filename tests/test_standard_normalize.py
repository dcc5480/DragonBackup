#!/usr/bin/env python
"""Test that --normalize standard still produces valid restores."""

import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import create_snapshot, load_snapshot
from dragonbackup.restore import restore_snapshot
from dragonbackup.region import RegionFile
from dragonbackup.normalize import NormalizeProfile

world_path = Path('Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1')

with tempfile.TemporaryDirectory() as tmpdir:
    tmpdir = Path(tmpdir)
    store = BackupStore(tmpdir / 'store')
    
    print('Testing --normalize standard...')
    snapshot_id = create_snapshot(
        world_path, store,
        name='standard-test',
        normalize=NormalizeProfile.STANDARD,
        base_snapshot=None,
        verbose=False
    )
    print(f'Snapshot created: {snapshot_id}')
    
    # Restore
    restore_path = tmpdir / 'restored'
    success = restore_snapshot(store, snapshot_id, restore_path, verbose=False)
    print(f'Restore success: {success}')
    
    # Compare chunks in one region
    original_region = RegionFile(world_path / 'region/r.0.0.mca')
    restored_region = RegionFile(restore_path / 'region/r.0.0.mca')
    
    matches = mismatches = 0
    for x in range(32):
        for z in range(32):
            orig = original_region.get_chunk(x, z)
            rest = restored_region.get_chunk(x, z)
            if orig is None and rest is None:
                continue
            if orig is None or rest is None:
                mismatches += 1
                continue
            if orig.get_raw_blob() == rest.get_raw_blob():
                matches += 1
            else:
                mismatches += 1
    
    print(f'r.0.0.mca: {matches} matches, {mismatches} mismatches')
    print('SUCCESS!' if mismatches == 0 else 'FAILED')
