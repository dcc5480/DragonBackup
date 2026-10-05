import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from dragonbackup.snapshot_v2 import create_snapshot_v2
from dragonbackup.hashing import hash_file
from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.validate import validate_file, validate_snapshot_v2


def _write_manifest(store: BackupStoreV2, version: int, manifest: dict) -> None:
    manifest_path = store.create_snapshot_path(version)
    manifest_path.write_text(json.dumps(manifest, indent=2), encoding='utf-8')


class ValidationFastPathTests(unittest.TestCase):
    def test_identical_nbt_file_skips_semantic_parse(self) -> None:
        gzip_nbt = bytes.fromhex('1f8b0800000000000003e36260e00200009590d32606000000')

        with mock.patch('dragonbackup.validate._parse_nbt_file', side_effect=AssertionError('should not parse')):
            is_valid, issues = validate_file('level.dat', gzip_nbt, gzip_nbt)

        self.assertTrue(is_valid)
        self.assertEqual(issues, [])

    def test_validation_region_fast_path_skips_chunk_restore(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            world_root = root / 'world'
            region_root = world_root / 'region'
            store_root = root / 'store'
            region_root.mkdir(parents=True)
            store_root.mkdir()

            region_path = region_root / 'r.0.0.mca'
            region_path.write_bytes(b'test-region-bytes'.ljust(8192, b'\0'))
            region_hash = hash_file(region_path)

            store = BackupStoreV2(store_root)
            try:
                _write_manifest(
                    store,
                    0,
                    {
                        'version': 0,
                        'world_name': 'test',
                        'regions': {
                            'region/r.0.0.mca': {
                                '0,0': 0,
                                '1,1': 'R:0',
                                '_file_hash': region_hash,
                                '_file_size': len(b'test-region-bytes'.ljust(8192, b'\0')),
                            }
                        },
                        'other_files': {},
                    },
                )

                with mock.patch('dragonbackup.validate._get_chunk_blob_v2', side_effect=AssertionError('should not restore chunks')):
                    result = validate_snapshot_v2(store, 0, world_root, verbose=False)
            finally:
                store.close()

            self.assertTrue(result['valid'])
            self.assertEqual(result['chunks_manifest_total'], 2)
            self.assertEqual(result['chunks_removed'], 1)
            self.assertEqual(result['chunks_total'], 1)
            self.assertEqual(result['chunks_valid'], 1)

    def test_validation_region_fast_path_records_metadata_from_snapshot(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            world_root = root / 'world'
            region_root = world_root / 'region'
            store_root = root / 'store'
            region_root.mkdir(parents=True)
            store_root.mkdir()

            region_path = region_root / 'r.0.0.mca'
            region_path.write_bytes(b'test-region-bytes'.ljust(8192, b'\0'))

            class FakeChunk:
                external = False  # not an oversized (.mcc) chunk
                def get_raw_blob(self) -> bytes:
                    return b'\x00\x00\x00\x01\x03'

            class FakeRegionFile:
                def __init__(self, path: Path) -> None:
                    self.path = path
                    self.is_empty = False

                def find_damage(self):
                    return None

                def iter_chunks(self):
                    yield 0, 0, FakeChunk()

            store = BackupStoreV2(store_root)
            try:
                with mock.patch('dragonbackup.snapshot_v2.RegionFile', FakeRegionFile):
                    version = create_snapshot_v2(world_root, store)

                with mock.patch('dragonbackup.validate.RegionFile', side_effect=AssertionError('should not open region file parser')):
                    with mock.patch('dragonbackup.validate._get_chunk_blob_v2', side_effect=AssertionError('should not restore chunks')):
                        result = validate_snapshot_v2(store, version, world_root, verbose=False)
            finally:
                store.close()

            self.assertTrue(result['valid'])
            self.assertEqual(result['chunks_total'], 1)
            self.assertEqual(result['chunks_valid'], 1)


if __name__ == '__main__':
    unittest.main()