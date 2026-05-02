import tempfile
import unittest
from pathlib import Path

from mcbackup.snapshot_v2 import create_snapshot_v2, load_snapshot_v2
from mcbackup.store_v2 import BackupStoreV2


class SnapshotEmptyFileTests(unittest.TestCase):
    def test_unchanged_empty_file_reuses_previous_version(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            world_root = root / "world"
            store_root = root / "store"
            world_root.mkdir()
            store_root.mkdir()

            empty_file = world_root / "empty.txt"
            empty_file.write_bytes(b"")

            store = BackupStoreV2(store_root)
            try:
                version0 = create_snapshot_v2(world_root, store, snapshot_kind='environment')
                manifest0 = load_snapshot_v2(store, version0)
                self.assertEqual(manifest0['other_files']['empty.txt'], version0)

                version1 = create_snapshot_v2(world_root, store, snapshot_kind='environment')
                manifest1 = load_snapshot_v2(store, version1)
                self.assertEqual(manifest1['other_files']['empty.txt'], version0)
            finally:
                store.close()


if __name__ == "__main__":
    unittest.main()