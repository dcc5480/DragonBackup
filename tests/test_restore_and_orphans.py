import json
import os
import tempfile
import unittest
from pathlib import Path

from dragonbackup.cli import (
    _ORPHAN_CATEGORY_TEMPCOPY,
    _ORPHAN_CATEGORY_SQLITE_ROW_REPORT,
    _ORPHAN_STATUS_QUEUED,
    _advance_tempcopy_queue,
    _apply_environment_restore_swap,
    _apply_world_restore_swap,
    _load_orphan_manifest,
    _prune_orphaned_artifacts,
    _record_sqlite_orphan_report,
    _resolve_orphan_manifest_path,
    _resolve_orphan_report_path,
    _scan_orphaned_sqlite_rows,
    _sweep_orphaned_artifacts,
    _write_mod_notification,
    _update_temp_copy_orphan_entry,
    cmd_complete_restore_swap,
    cmd_mod_backup,
    cmd_restore,
)
from dragonbackup.restore_v2 import restore_selected_files_v2
from dragonbackup.snapshot_v2 import create_snapshot_v2
from dragonbackup.store_v2 import BackupStoreV2


class RestoreAndOrphanTests(unittest.TestCase):
    def test_cmd_mod_backup_uses_staged_environment_scan_root(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            world_root = root / 'worlds' / 'source-world'
            restore_root = root / 'dragon_backups' / '.temp-copies' / 'dragonbackup_1234' / 'source-world'
            store_root = root / 'dragon_backups' / 'source-world'
            environment_root = root / 'environment'
            environment_store_root = root / 'dragon_backups' / '_environments' / 'environment'

            world_root.mkdir(parents=True)
            restore_root.mkdir(parents=True)
            store_root.mkdir(parents=True)
            environment_root.mkdir(parents=True)
            environment_store_root.mkdir(parents=True)

            (world_root / 'level.dat').write_bytes(b'live-world')
            (restore_root / 'level.dat').write_bytes(b'temp-world')
            (restore_root / 'region').mkdir()
            (restore_root / 'region' / 'r.0.0.mca').write_bytes(b'')
            (environment_root / 'config').mkdir()
            (environment_root / 'config' / 'settings.txt').write_text('settings', encoding='utf-8')

            class Args:
                world_path = world_root
                store_path = store_root
                restore_path = restore_root
                validate = False
                world_name = 'source-world'
                name = None
                notify_failure_path = None
                diff_chain = 'jump'
                diff_threshold = 0.5
                environment_path = environment_root
                environment_store_path = environment_store_root
                environment_restore_path = None
                environment_name = 'environment'
                policy_file = None
                environment_policy_file = None
                project_root = None
                mod_loader = None
                mod_version = None
                mod_minecraft_version = None
                progress_file = None
                verbose = False

            exit_code = cmd_mod_backup(Args())

            self.assertEqual(exit_code, 0)
            environment_store = BackupStoreV2(environment_store_root)
            try:
                self.assertEqual(environment_store.list_snapshot_versions(), [0])
            finally:
                environment_store.close()

    def test_cmd_restore_restores_snapshot_output(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            source_root = root / 'source'
            store_root = root / 'store'
            restore_root = root / 'restore'
            source_root.mkdir()
            store_root.mkdir()

            (source_root / 'level.dat').write_bytes(b'level')
            (source_root / 'region').mkdir()
            (source_root / 'region' / 'r.0.0.mca').write_bytes(b'')

            store = BackupStoreV2(store_root)
            try:
                version = create_snapshot_v2(source_root, store, snapshot_kind='world')
            finally:
                store.close()

            class Args:
                store = store_root
                snapshot = str(version)
                output = restore_root
                region = []
                quiet = True
                restore_environment = False
                environment_source = None
                environment_output = None

            exit_code = cmd_restore(Args())

            self.assertEqual(exit_code, 0)
            self.assertTrue((restore_root / 'level.dat').exists())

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

    @unittest.skipIf(os.name == 'nt', 'Windows has no POSIX permission bits')
    def test_restore_preserves_file_mode_bits(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            source_root = root / 'source'
            store_root = root / 'store'
            restore_root = root / 'restore'
            source_root.mkdir()
            store_root.mkdir()

            script_path = source_root / 'bin' / 'python'
            script_path.parent.mkdir(parents=True)
            script_path.write_text('#!/bin/sh\nexit 0\n', encoding='utf-8')
            os.chmod(script_path, 0o755)

            store = BackupStoreV2(store_root)
            try:
                version = create_snapshot_v2(source_root, store, snapshot_kind='environment')
                success = restore_selected_files_v2(
                    store,
                    version,
                    restore_root,
                    ['bin/python'],
                    verbose=False,
                )
            finally:
                store.close()

            self.assertTrue(success)
            restored_mode = (restore_root / 'bin' / 'python').stat().st_mode & 0o777
            self.assertEqual(restored_mode, 0o755)

    def test_tempcopy_orphans_are_tracked_and_prunable(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            temp_base = root / '.temp-copies'
            temp_base.mkdir()
            orphan_root = temp_base / 'dragonbackup_1234'
            (orphan_root / 'world').mkdir(parents=True)
            (orphan_root / 'world' / 'level.dat').write_bytes(b'level-data')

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
            self.assertEqual(Path(entries[0]['path']).resolve(), orphan_root.resolve())
            self.assertGreater(entries[0]['size_bytes'], 0)

            removed, failed, reclaimed_bytes = _prune_orphaned_artifacts(
                manifest_path,
                categories={_ORPHAN_CATEGORY_TEMPCOPY},
            )
            self.assertEqual((removed, failed), (1, 0))
            self.assertGreater(reclaimed_bytes, 0)
            self.assertFalse(orphan_root.exists())

            manifest_after = json.loads(manifest_path.read_text(encoding='utf-8'))
            self.assertEqual(manifest_after['entries'], [])

    def test_scan_orphaned_sqlite_rows_records_report(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            source_root = root / 'source'
            store_root = root / 'store'
            temp_base = root / '.temp-copies'
            source_root.mkdir()
            store_root.mkdir()
            temp_base.mkdir()

            (source_root / 'level.dat').write_bytes(b'level')

            store = BackupStoreV2(store_root)
            try:
                create_snapshot_v2(source_root, store, snapshot_kind='environment')
                store.files.put('orphan.txt', 99, b'orphan-data')
                store.chunks.put('region/r.0.0.mca', 0, 0, 42, b'chunk-data')
                store.flush_pending_writes()

                report = _scan_orphaned_sqlite_rows(store)
            finally:
                store.close()

            self.assertEqual(report['summary']['chunk_rows'], 1)
            self.assertEqual(report['summary']['file_rows'], 1)
            self.assertEqual(report['summary']['row_count'], 2)
            self.assertGreater(report['summary']['reclaimable_size_bytes'], 0)

            manifest_path = temp_base / 'orphaned-data.json'
            report_path = _resolve_orphan_report_path(store_root, 'sqlite-orphan-rows')
            _record_sqlite_orphan_report(
                manifest_path,
                store_path=store_root,
                report_path=report_path,
                report=report,
            )

            manifest = _load_orphan_manifest(manifest_path)
            sqlite_entries = [entry for entry in manifest['entries'] if entry['category'] == _ORPHAN_CATEGORY_SQLITE_ROW_REPORT]
            self.assertEqual(len(sqlite_entries), 1)
            self.assertEqual(sqlite_entries[0]['row_count'], 2)
            self.assertEqual(sqlite_entries[0]['size_bytes'], report['summary']['reclaimable_size_bytes'])
            self.assertTrue(report_path.exists())

    def test_apply_environment_restore_swap_preserves_world_and_environment_ignored_paths(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            live_env = root / 'game'
            restored_env = root / 'restore-session' / 'game'
            rollback_env = root / 'game__old'
            live_world = live_env / 'saves' / 'World1'
            live_other_world = live_env / 'saves' / 'World2'
            restored_world = restored_env / 'saves' / 'World1'
            rollback_world = rollback_env / 'saves' / 'World1'
            config_dir = live_env / 'config' / 'dragonbackup'
            restored_config_dir = restored_env / 'config' / 'dragonbackup'

            (live_world / 'backups').mkdir(parents=True)
            (live_world / 'backups' / 'world-backup.zip').write_bytes(b'world-old')
            live_other_world.mkdir(parents=True)
            (live_other_world / 'level.dat').write_bytes(b'other-world-old')
            (live_env / 'backups').mkdir(parents=True)
            (live_env / 'backups' / 'env-backup.zip').write_bytes(b'env-old')
            (live_env / 'cache').mkdir(parents=True)
            (live_env / 'cache' / 'session.bin').write_bytes(b'cache-old')
            config_dir.mkdir(parents=True)
            (config_dir / '.dragonbackupignore.environment.restore').write_text('[Cc]ache/\n', encoding='utf-8')

            restored_world.mkdir(parents=True)
            (restored_world / 'level.dat').write_bytes(b'world-new')
            restored_config_dir.mkdir(parents=True)
            (restored_env / 'options.txt').write_text('restored\n', encoding='utf-8')

            state = {
                'live_environment_path': str(live_env),
                'restored_environment_path': str(restored_env),
                'rollback_environment_path': str(rollback_env),
                'live_world_path': str(live_world),
                'rollback_world_path': str(rollback_world),
                'environment_preserve_exclude_relpaths': ['saves/World1'],
            }

            result = _apply_environment_restore_swap(state)

            self.assertEqual((live_world / 'level.dat').read_bytes(), b'world-new')
            self.assertEqual((live_world / 'backups' / 'world-backup.zip').read_bytes(), b'world-old')
            self.assertEqual((live_other_world / 'level.dat').read_bytes(), b'other-world-old')
            self.assertEqual((live_env / 'backups' / 'env-backup.zip').read_bytes(), b'env-old')
            self.assertFalse((live_env / 'cache').exists())
            self.assertTrue(rollback_env.exists())
            self.assertGreaterEqual(result['world_preserve']['paths_moved'], 1)
            self.assertGreaterEqual(result['environment_preserve']['paths_moved'], 1)

    def test_apply_environment_restore_swap_environment_only_preserves_all_worlds(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            live_env = root / 'game'
            restored_env = root / 'restore-session' / 'game'
            rollback_env = root / 'game__old'
            current_world = live_env / 'saves' / 'World1'
            other_world = live_env / 'saves' / 'World2'
            config_dir = live_env / 'config' / 'dragonbackup'
            restored_config_dir = restored_env / 'config' / 'dragonbackup'

            current_world.mkdir(parents=True)
            other_world.mkdir(parents=True)
            (current_world / 'level.dat').write_bytes(b'world-one')
            (other_world / 'level.dat').write_bytes(b'world-two')
            config_dir.mkdir(parents=True)
            restored_config_dir.mkdir(parents=True)
            (restored_env / 'options.txt').write_text('restored\n', encoding='utf-8')

            state = {
                'status': 'prepared_environment_swap',
                'environment_only_restore': True,
                'live_environment_path': str(live_env),
                'restored_environment_path': str(restored_env),
                'rollback_environment_path': str(rollback_env),
                'live_world_path': str(current_world),
                'rollback_world_path': str(rollback_env / 'saves' / 'World1'),
                'environment_preserve_exclude_relpaths': [],
            }

            result = _apply_environment_restore_swap(state)

            self.assertEqual((live_env / 'saves' / 'World1' / 'level.dat').read_bytes(), b'world-one')
            self.assertEqual((live_env / 'saves' / 'World2' / 'level.dat').read_bytes(), b'world-two')
            self.assertEqual(result['world_preserve']['paths_moved'], 0)
            self.assertGreaterEqual(result['environment_preserve']['paths_moved'], 1)

    def test_apply_world_restore_swap_moves_world_and_preserves_ignored_paths(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            live_world = root / 'saves' / 'World1'
            restored_world = root / 'restore-session' / 'World1'
            rollback_world = root / 'restore-session' / 'rollback' / 'World1__old'

            (live_world / 'backups').mkdir(parents=True)
            (live_world / 'backups' / 'world-backup.zip').write_bytes(b'world-old')
            (live_world / 'level.dat').write_bytes(b'world-old-live')
            restored_world.mkdir(parents=True)
            (restored_world / 'level.dat').write_bytes(b'world-new')

            state = {
                'live_world_path': str(live_world),
                'restored_world_path': str(restored_world),
                'rollback_world_path': str(rollback_world),
            }

            result = _apply_world_restore_swap(state)

            self.assertEqual((live_world / 'level.dat').read_bytes(), b'world-new')
            self.assertTrue(rollback_world.exists())
            self.assertIn('world_preserve', result)

    def test_apply_world_restore_swap_moves_multi_root_bundle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            live_world = root / 'saves' / 'World1'
            live_nether = root / 'saves' / 'World1_nether'
            restored_bundle = root / 'restore-session' / 'bundle'
            restored_world = restored_bundle / 'World1'
            restored_nether = restored_bundle / 'World1_nether'
            rollback_world = root / 'restore-session' / 'rollback' / 'World1__old'
            rollback_nether = rollback_world.parent / 'World1_nether'

            (live_world / 'backups').mkdir(parents=True)
            (live_nether / 'backups').mkdir(parents=True)
            (live_world / 'backups' / 'world-backup.zip').write_bytes(b'world-old')
            (live_nether / 'backups' / 'nether-backup.zip').write_bytes(b'nether-old')
            (live_world / 'level.dat').write_bytes(b'world-old-live')
            (live_nether / 'level.dat').write_bytes(b'nether-old-live')

            restored_world.mkdir(parents=True)
            restored_nether.mkdir(parents=True)
            (restored_world / 'level.dat').write_bytes(b'world-new')
            (restored_nether / 'level.dat').write_bytes(b'nether-new')

            state = {
                'live_world_path': str(live_world),
                'restored_world_path': str(restored_bundle),
                'rollback_world_path': str(rollback_world),
            }

            result = _apply_world_restore_swap(state)

            self.assertEqual((live_world / 'level.dat').read_bytes(), b'world-new')
            self.assertEqual((live_nether / 'level.dat').read_bytes(), b'nether-new')
            self.assertTrue(rollback_world.exists())
            self.assertTrue(rollback_nether.exists())
            self.assertEqual((live_world / 'backups' / 'world-backup.zip').read_bytes(), b'world-old')
            self.assertEqual((live_nether / 'backups' / 'nether-backup.zip').read_bytes(), b'nether-old')
            self.assertGreaterEqual(result['world_preserve']['paths_moved'], 2)

    def test_complete_restore_swap_supports_world_only_state(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            live_world = root / 'saves' / 'World1'
            restored_world = root / 'restore-session' / 'World1'
            rollback_world = root / 'restore-session' / 'rollback' / 'World1__old'
            state_path = root / 'restore-state.json'

            live_world.mkdir(parents=True)
            restored_world.mkdir(parents=True)
            (live_world / 'level.dat').write_bytes(b'old')
            (restored_world / 'level.dat').write_bytes(b'new')
            state_path.write_text(json.dumps({
                'status': 'prepared',
                'live_world_path': str(live_world),
                'restored_world_path': str(restored_world),
                'rollback_world_path': str(rollback_world),
            }), encoding='utf-8')

            class Args:
                wait_pid = None
                state_file = state_path
                json = False
                quiet = True

            exit_code = cmd_complete_restore_swap(Args())

            self.assertEqual(exit_code, 0)
            self.assertEqual((live_world / 'level.dat').read_bytes(), b'new')
            state = json.loads(state_path.read_text(encoding='utf-8'))
            self.assertEqual(state['status'], 'swapped')

    def test_store_log_paths_are_used_for_orphan_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            temp_root = root / '.temp-copies' / 'dragonbackup_1234'
            store_root = root / 'dragon_backups' / 'World1'

            manifest_path = _resolve_orphan_manifest_path(temp_root, store_root)
            report_path = _resolve_orphan_report_path(store_root, 'sqlite-orphan-rows')

            self.assertEqual(manifest_path, (root / 'dragon_backups' / 'orphaned-data.json').resolve())
            self.assertEqual(report_path.parent, (root / 'dragon_backups' / 'reports').resolve())
            self.assertTrue(report_path.name.startswith('sqlite-orphan-rows-'))

    def test_write_mod_notification_creates_parent_directory(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            notify_path = root / 'store' / 'logs' / 'notify' / 'dragonbackup_notify_1.json'

            _write_mod_notification(notify_path, {'status': 'ok'}, verbose=False)

            self.assertEqual(json.loads(notify_path.read_text(encoding='utf-8')), {'status': 'ok'})

    def test_advance_tempcopy_queue_deletes_queued_before_queueing_remaining(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir)
            temp_base = root / '.temp-copies'
            temp_base.mkdir()

            queued_root = temp_base / 'dragonbackup_old'
            queued_root.mkdir()
            (queued_root / 'world').mkdir()
            (queued_root / 'world' / 'level.dat').write_bytes(b'old-world')
            (queued_root / '__environment__' / 'env').mkdir(parents=True)
            (queued_root / '__environment__' / 'env' / 'mods.txt').write_text('env', encoding='utf-8')

            fresh_root = temp_base / 'dragonbackup_new'
            fresh_root.mkdir()
            (fresh_root / 'world').mkdir()
            (fresh_root / 'world' / 'level.dat').write_bytes(b'new-world')

            manifest_path = temp_base / 'orphaned-data.json'
            _update_temp_copy_orphan_entry(
                manifest_path,
                queued_root,
                status=_ORPHAN_STATUS_QUEUED,
                world_name='QueuedWorld',
                temp_environment_copy_path=queued_root / '__environment__',
            )
            _update_temp_copy_orphan_entry(
                manifest_path,
                fresh_root,
                status='orphaned',
                world_name='FreshWorld',
            )

            summary = _advance_tempcopy_queue(temp_base)

            self.assertEqual(summary['deleted_world'], 1)
            self.assertEqual(summary['deleted_environment'], 1)
            self.assertEqual(summary['queued_world'], 1)
            self.assertEqual(summary['queued_environment'], 0)
            self.assertFalse(queued_root.exists())
            self.assertTrue(fresh_root.exists())

            manifest = _load_orphan_manifest(manifest_path)
            temp_entries = [entry for entry in manifest['entries'] if entry['category'] == _ORPHAN_CATEGORY_TEMPCOPY]
            self.assertEqual(len(temp_entries), 1)
            self.assertEqual(Path(temp_entries[0]['path']).resolve(), fresh_root.resolve())
            self.assertEqual(temp_entries[0]['status'], _ORPHAN_STATUS_QUEUED)


if __name__ == '__main__':
    unittest.main()