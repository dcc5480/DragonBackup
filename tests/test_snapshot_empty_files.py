import tempfile
import unittest
from pathlib import Path
from unittest import mock

from dragonbackup.snapshot_v2 import create_snapshot_v2, load_snapshot_v2
from dragonbackup.snapshot_v2 import parse_file_manifest_ref
from dragonbackup.store_v2 import BackupStoreV2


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
                self.assertEqual(parse_file_manifest_ref(manifest0['other_files']['empty.txt'])[0], version0)

                version1 = create_snapshot_v2(world_root, store, snapshot_kind='environment')
                manifest1 = load_snapshot_v2(store, version1)
                self.assertEqual(parse_file_manifest_ref(manifest1['other_files']['empty.txt'])[0], version0)
            finally:
                store.close()

    def test_unchanged_region_reuses_previous_manifest_without_chunk_iteration(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            world_root = root / "world"
            region_root = world_root / "region"
            store_root = root / "store"
            region_root.mkdir(parents=True)
            store_root.mkdir()

            region_path = region_root / "r.0.0.mca"
            region_path.write_bytes(b"test-region-bytes".ljust(8192, b"\0"))

            iter_calls = []

            class FakeChunk:
                external = False  # not an oversized (.mcc) chunk
                def get_raw_blob(self) -> bytes:
                    return b"\x00\x00\x00\x01\x03"

            class FakeRegionFile:
                def __init__(self, path: Path) -> None:
                    self.path = path
                    self.is_empty = False

                def find_damage(self):
                    return None

                def iter_chunks(self):
                    iter_calls.append(self.path)
                    yield 0, 0, FakeChunk()

            store = BackupStoreV2(store_root)
            try:
                with mock.patch("dragonbackup.snapshot_v2.RegionFile", FakeRegionFile):
                    version0 = create_snapshot_v2(world_root, store)
                    manifest0 = load_snapshot_v2(store, version0)
                    region0 = manifest0["regions"]["region/r.0.0.mca"]
                    self.assertIn("_file_hash", region0)
                    self.assertEqual(region0["0,0"], version0)

                    version1 = create_snapshot_v2(world_root, store)
                    manifest1 = load_snapshot_v2(store, version1)

                region1 = manifest1["regions"]["region/r.0.0.mca"]
                self.assertEqual(len(iter_calls), 1)
                self.assertEqual(region1["0,0"], version0)
                self.assertEqual(region1["_file_hash"], region0["_file_hash"])
                self.assertEqual(region1["_file_size"], region0["_file_size"])
                self.assertEqual(manifest1["stats"]["unchanged_chunks"], 1)
            finally:
                store.close()


if __name__ == "__main__":
    unittest.main()