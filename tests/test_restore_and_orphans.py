import json
import tempfile
import unittest
from pathlib import Path

from mcbackup.cli import (
    _ORPHAN_CATEGORY_TEMPCOPY,
    _load_orphan_manifest,
    _prune_orphaned_artifacts,
    _resolve_orphan_manifest_path,
    _sweep_orphaned_artifacts,
    _update_temp_copy_orphan_entry,
)
from mcbackup.restore_v2 import restore_selected_files_v2
from mcbackup.snapshot_v2 import create_snapshot_v2
from mcbackup.store_v2 import BackupStoreV2


class RestoreAndOrphanTests(unittest.TestCase):
    def test_restore_selected_files_supports_exact_and_glob_patterns(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            source_root = root / 'source'
            store_root = root / 'store'
            restore_root = root / 'restore'
            source_root.mkdir()
            store_root.mkdir()

            (source_root / 'level.dat').write_bytes(b'level')
            (source_root / 'config').mkdir()
            (source_root / 'config' / 'settings.txt').write_text('settings', encoding='utf-8')
            (source_root / 'notes').mkdir()
            (source_root / 'notes' / 'todo.txt').write_text('todo', encoding='utf-8')

            store = BackupStoreV2(store_root)
            try:
                version = create_snapshot_v2(source_root, store, snapshot_kind='environment')
                success = restore_selected_files_v2(
                    store,
                    version,
                    restore_root,
                    ['config/*.txt', 'level.dat'],
                    verbose=False,
                )
            finally:
                store.close()

            self.assertTrue(success)
            self.assertEqual((restore_root / 'level.dat').read_bytes(), b'level')
            self.assertEqual((restore_root / 'config' / 'settings.txt').read_text(encoding='utf-8'), 'settings')
            self.assertFalse((restore_root / 'notes' / 'todo.txt').exists())

    def test_tempcopy_orphans_are_tracked_and_prunable(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            temp_base = root / '.temp-copies'
            temp_base.mkdir()
            orphan_root = temp_base / 'mcbackup_1234'
            (orphan_root / 'world').mkdir(parents=True)

            manifest_path = _resolve_orphan_manifest_path(orphan_root)
            self.assertIsNotNone(manifest_path)
            assert manifest_path is not None

            _update_temp_copy_orphan_entry(
                manifest_path,
                orphan_root,
                status='in-progress',
                reason='Backup started',
                world_name='TestWorld',
            )
            _sweep_orphaned_artifacts(
                manifest_path,
                temp_base_dir=temp_base,
                store_paths=[],
                active_temp_roots=set(),
            )

            manifest = _load_orphan_manifest(manifest_path)
            entries = manifest['entries']
            self.assertEqual(len(entries), 1)
            self.assertEqual(entries[0]['category'], _ORPHAN_CATEGORY_TEMPCOPY)
            self.assertEqual(entries[0]['status'], 'orphaned')
            self.assertEqual(entries[0]['path'], str(orphan_root))

            removed, failed = _prune_orphaned_artifacts(
                manifest_path,
                categories={_ORPHAN_CATEGORY_TEMPCOPY},
            )
            self.assertEqual((removed, failed), (1, 0))
            self.assertFalse(orphan_root.exists())

            manifest_after = json.loads(manifest_path.read_text(encoding='utf-8'))
            self.assertEqual(manifest_after['entries'], [])


if __name__ == '__main__':
    unittest.main()