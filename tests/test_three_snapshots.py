import time
import tempfile
from pathlib import Path
from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import create_snapshot_v2
from dragonbackup.validate import validate_snapshot_v2

worlds = [
    'Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-0',
    'Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-1',
    'Sample Worlds/Tests/vanilla-1.14.1/Test-1_14_1-2',
]

with tempfile.TemporaryDirectory() as tmpdir:
    store = BackupStoreV2(Path(tmpdir))
    
    for i, world in enumerate(worlds):
        t0 = time.perf_counter()
        create_snapshot_v2(Path(world), store, name=f'v{i}')
        t1 = time.perf_counter()
        print(f'Snapshot {i}: {t1-t0:.2f}s')
    
    print('\nValidating snapshot 2...')
    t0 = time.perf_counter()
    result = validate_snapshot_v2(store, 2, Path(worlds[2]))
    t1 = time.perf_counter()
    print(f'Validation: {t1-t0:.2f}s')
    print(f'Valid: {result["valid"]}')
    print(f'Chunks: {result["chunks_valid"]}/{result["chunks_total"]}')
    if result['chunk_errors']:
        print(f'First 5 errors: {result["chunk_errors"][:5]}')
