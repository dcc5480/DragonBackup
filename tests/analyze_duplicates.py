#!/usr/bin/env python3
"""Analyze duplicate chunk hashes across snapshots in a backup store."""

import json
import sys
from pathlib import Path
from collections import Counter

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import load_snapshot_v2


def analyze_duplicates(store_path):
    """Analyze duplicate chunk hashes across all snapshots in a store."""
    snapshots_path = Path(store_path) / 'snapshots'
    
    if not snapshots_path.exists():
        print(f"Store not found: {store_path}")
        return
    
    store = BackupStoreV2(store_path)

    # Collect all chunk hashes from all snapshots
    all_hashes = []
    snapshot_hashes = {}
    
    for version in store.list_snapshot_versions():
        manifest = load_snapshot_v2(store, version)
        snapshot_id = str(version)
        hashes = []
        
        for region_key, chunks in manifest.get('regions', {}).items():
            if isinstance(chunks, dict):
                for coord, h in chunks.items():
                    if coord.startswith('_'):
                        continue
                    # Skip '=' references
                    if h == '=':
                        continue
                    if h.startswith('D:'):
                        h = h[2:]
                    hashes.append(h)
        
        snapshot_hashes[snapshot_id] = hashes
        all_hashes.extend(hashes)
    
    # Count duplicates
    hash_counts = Counter(all_hashes)
    unique = sum(1 for c in hash_counts.values() if c == 1)
    duplicated = sum(1 for c in hash_counts.values() if c > 1)
    total_refs = len(all_hashes)
    
    # Duplicates within single snapshot (same hash used multiple times)
    within_snapshot_dups = 0
    for sid, hashes in snapshot_hashes.items():
        snap_counts = Counter(hashes)
        within_snapshot_dups += sum(c - 1 for c in snap_counts.values() if c > 1)
    
    print(f'Store: {store_path}')
    print(f'  Snapshots: {len(snapshot_hashes)}')
    print(f'  Total chunk references: {total_refs}')
    print(f'  Unique hashes: {len(hash_counts)}')
    print(f'  Hashes appearing once: {unique}')
    print(f'  Hashes appearing 2+ times: {duplicated}')
    print(f'  Within-snapshot duplicates: {within_snapshot_dups}')
    print()

    store.close()
    
    # Show most duplicated
    most_common = hash_counts.most_common(5)
    print(f'  Most duplicated hashes:')
    for h, count in most_common:
        print(f'    {h[:16]}... appears {count} times')
    print()


if __name__ == '__main__':
    stores = sys.argv[1:] if len(sys.argv) > 1 else [
        'tmp/test_backups_sqlite',
        'tmp/test_backups_flat',
        'tmp/test_backups_flat_12111'
    ]
    
    for store in stores:
        analyze_duplicates(store)
