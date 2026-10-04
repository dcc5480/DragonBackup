import json
import tempfile
import unittest
from pathlib import Path

from dragonbackup.restore_v2 import restore_snapshot_v2
from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.validate import validate_snapshot_v2


def _write_manifest(store: BackupStoreV2, version: int, manifest: dict) -> None:
    manifest_path = store.create_snapshot_path(version)
    manifest_path.write_text(json.dumps(manifest, indent=2), encoding='utf-8')


class CrossPlatformStorePathTests(unittest.TestCase):
    def test_restore_handles_legacy_windows_file_keys(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            store_root = root / 'store'
            restore_root = root / 'restore'
            store = BackupStoreV2(store_root)
            try:
                store.files.put('config\\settings.txt', 0, b'settings')
                _write_manifest(
                    store,
                    0,
                    {
                        'version': 0,
                        'world_name': 'test',
                        'regions': {},
                        'other_files': {'config\\settings.txt': 0},
                    },
                )
                success = restore_snapshot_v2(store, 0, restore_root, verbose=False)
            finally:
                store.close()

            self.assertTrue(success)
            self.assertEqual((restore_root / 'config' / 'settings.txt').read_bytes(), b'settings')

    def test_restore_handles_legacy_windows_region_keys(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            store_root = root / 'store'
            restore_root = root / 'restore'
            store = BackupStoreV2(store_root)
            try:
                store.chunks.put('region\\r.0.0.mca', 0, 0, 0, b'\x00\x00\x00\x02\x03x')
                _write_manifest(
                    store,
                    0,
                    {
                        'version': 0,
                        'world_name': 'test',
                        'regions': {'region\\r.0.0.mca': {'0,0': 0}},
                        'other_files': {},
                    },
                )
                success = restore_snapshot_v2(store, 0, restore_root, verbose=False)
            finally:
                store.close()

            self.assertTrue(success)
            self.assertTrue((restore_root / 'region' / 'r.0.0.mca').exists())

    def test_validate_handles_legacy_windows_file_keys(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            world_root = root / 'world'
            store_root = root / 'store'
            (world_root / 'config').mkdir(parents=True)
            (world_root / 'config' / 'settings.txt').write_bytes(b'settings')

            store = BackupStoreV2(store_root)
            try:
                store.files.put('config\\settings.txt', 0, b'settings')
                _write_manifest(
                    store,
                    0,
                    {
                        'version': 0,
                        'world_name': 'test',
                        'regions': {},
                        'other_files': {'config\\settings.txt': 0},
                    },
                )
                result = validate_snapshot_v2(store, 0, world_root, verbose=False)
            finally:
                store.close()

            self.assertTrue(result['valid'])
            self.assertEqual(result['files_valid'], 1)


if __name__ == '__main__':
    unittest.main()
