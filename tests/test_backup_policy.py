import tempfile
import unittest
from pathlib import Path

from dragonbackup.backup_policy import (
    BackupScanPolicy,
    DEFAULT_ENVIRONMENT_PATTERNS,
    DEFAULT_ENVIRONMENT_RESTORE_PATTERNS,
    DEFAULT_WORLD_RESTORE_PATTERNS,
    move_restore_preserved_paths,
)
from dragonbackup.cli import _build_world_scan_policy, _estimate_snapshot_source_size
from dragonbackup.snapshot_v2 import scan_snapshot_files


class BackupPolicyTests(unittest.TestCase):
    def test_scan_snapshot_files_applies_environment_policy(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            env_root = Path(tmp_dir) / "env"
            env_root.mkdir()

            (env_root / "server.properties").write_text("level-name=test\n", encoding="utf-8")
            (env_root / "logs").mkdir()
            (env_root / "logs" / "latest.log").write_text("log\n", encoding="utf-8")
            (env_root / "crash-reports").mkdir()
            (env_root / "crash-reports" / "crash-1.txt").write_text("crash\n", encoding="utf-8")
            (env_root / "saves" / "world").mkdir(parents=True)
            (env_root / "saves" / "world" / "level.dat").write_bytes(b"not-nbt")
            (env_root / "env-store").mkdir()
            (env_root / "env-store" / "store.db").write_bytes(b"sqlite")

            policy = BackupScanPolicy(
                patterns=("logs/", "!crash-reports/", "saves/"),
                exclude_paths=(env_root / "env-store",),
            )

            scanned = scan_snapshot_files(env_root, classify_regions=False, policy=policy)
            other_files = {path.relative_to(env_root).as_posix() for path in scanned["other_files"]}
            excluded = {path.relative_to(env_root).as_posix() for path in scanned["excluded"]}

            self.assertIn("server.properties", other_files)
            self.assertIn("crash-reports/crash-1.txt", other_files)
            self.assertNotIn("logs/latest.log", other_files)
            self.assertNotIn("saves/world/level.dat", other_files)
            self.assertNotIn("env-store/store.db", other_files)
            self.assertIn("logs/latest.log", excluded)
            self.assertIn("saves/world/level.dat", excluded)
            self.assertIn("env-store/store.db", excluded)

    def test_world_policy_loads_dragonbackupignore_and_default_world_patterns(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            world_root = Path(tmp_dir) / "world"
            world_root.mkdir()
            store_root = Path(tmp_dir) / "store"
            store_root.mkdir()

            (world_root / ".dragonbackupignore").write_text("keep.tmp\n", encoding="utf-8")
            (world_root / "level.dat").write_bytes(b"nbt")
            (world_root / "cache").mkdir()
            (world_root / "cache" / "chunk-cache.bin").write_bytes(b"cache")
            (world_root / "backups").mkdir()
            (world_root / "backups" / "other-mod.zip").write_bytes(b"zip")
            (world_root / "keep.tmp").write_text("ignore me\n", encoding="utf-8")

            policy = _build_world_scan_policy(
                world_path=world_root,
                world_store_path=store_root,
            )
            scanned = scan_snapshot_files(world_root, classify_regions=False, policy=policy)

            other_files = {path.relative_to(world_root).as_posix() for path in scanned["other_files"]}
            excluded = {path.relative_to(world_root).as_posix() for path in scanned["excluded"]}

            self.assertIn("level.dat", other_files)
            self.assertNotIn("cache/chunk-cache.bin", other_files)
            self.assertNotIn("backups/other-mod.zip", other_files)
            self.assertNotIn("keep.tmp", other_files)
            self.assertIn("cache/chunk-cache.bin", excluded)
            self.assertIn("backups/other-mod.zip", excluded)
            self.assertIn("keep.tmp", excluded)

    def test_world_policy_can_override_defaults_with_gitignore_negation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            world_root = Path(tmp_dir) / "world"
            world_root.mkdir()
            store_root = Path(tmp_dir) / "store"
            store_root.mkdir()

            (world_root / ".dragonbackupignore").write_text("!cache/\n", encoding="utf-8")
            (world_root / "cache").mkdir()
            (world_root / "cache" / "chunk-cache.bin").write_bytes(b"keep me")

            policy = _build_world_scan_policy(
                world_path=world_root,
                world_store_path=store_root,
            )
            scanned = scan_snapshot_files(world_root, classify_regions=False, policy=policy)

            other_files = {path.relative_to(world_root).as_posix() for path in scanned["other_files"]}

            self.assertIn("cache/chunk-cache.bin", other_files)

    def test_estimated_size_respects_world_policy(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            world_root = Path(tmp_dir) / "world"
            world_root.mkdir()
            store_root = Path(tmp_dir) / "store"
            store_root.mkdir()

            (world_root / "level.dat").write_bytes(b"abc")
            (world_root / "cache").mkdir()
            (world_root / "cache" / "chunk-cache.bin").write_bytes(b"ignored-data")

            policy = _build_world_scan_policy(
                world_path=world_root,
                world_store_path=store_root,
            )

            self.assertEqual(_estimate_snapshot_source_size(world_root, policy), 3)

    def test_restore_preserve_moves_backup_ignored_paths_but_respects_restore_policy(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            source_root = Path(tmp_dir) / "old-world"
            dest_root = Path(tmp_dir) / "restored-world"
            source_root.mkdir()
            dest_root.mkdir()

            (source_root / "cache").mkdir()
            (source_root / "cache" / "session.bin").write_bytes(b"cache")
            (source_root / "backups").mkdir()
            (source_root / "backups" / "other-mod.zip").write_bytes(b"zip")
            (source_root / "notes.txt").write_text("keep out of restore helper\n", encoding="utf-8")

            backup_policy = BackupScanPolicy(base_patterns=("cache/", "backups/"))
            restore_policy = BackupScanPolicy(base_patterns=("!cache/",))

            result = move_restore_preserved_paths(
                source_root,
                dest_root,
                backup_policy=backup_policy,
                restore_policy=restore_policy,
            )

            self.assertEqual(result["paths_selected"], 1)
            self.assertTrue((dest_root / "backups" / "other-mod.zip").exists())
            self.assertFalse((source_root / "backups").exists())
            self.assertTrue((source_root / "cache" / "session.bin").exists())
            self.assertFalse((dest_root / "cache").exists())
            self.assertFalse((dest_root / "notes.txt").exists())

    def test_restore_preserve_merges_directories_without_overwriting_restore_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            source_root = Path(tmp_dir) / "old-world"
            dest_root = Path(tmp_dir) / "restored-world"
            source_root.mkdir()
            (source_root / "backups").mkdir()
            (source_root / "backups" / "existing.zip").write_bytes(b"old")
            (source_root / "backups" / "keep.zip").write_bytes(b"keep")

            dest_root.mkdir()
            (dest_root / "backups").mkdir()
            (dest_root / "backups" / "existing.zip").write_bytes(b"restored")

            result = move_restore_preserved_paths(
                source_root,
                dest_root,
                backup_policy=BackupScanPolicy(base_patterns=("backups/",)),
                restore_policy=BackupScanPolicy(),
            )

            self.assertEqual((dest_root / "backups" / "existing.zip").read_bytes(), b"restored")
            self.assertEqual((dest_root / "backups" / "keep.zip").read_bytes(), b"keep")
            self.assertEqual(result["conflicts_skipped"], 1)
            self.assertFalse((source_root / "backups" / "keep.zip").exists())

    def test_restore_preserve_skips_restore_excluded_descendants_inside_ignored_parent(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            source_root = Path(tmp_dir) / "old-env"
            dest_root = Path(tmp_dir) / "restored-env"
            (source_root / "dragon_backups" / ".temp-copies" / "old-temp").mkdir(parents=True)
            (source_root / "dragon_backups" / ".temp-copies" / "old-temp" / "stale.tmp").write_bytes(b"stale")
            (source_root / "dragon_backups" / "store.db").write_bytes(b"sqlite")
            dest_root.mkdir()

            result = move_restore_preserved_paths(
                source_root,
                dest_root,
                backup_policy=BackupScanPolicy(base_patterns=("dragon_backups/",)),
                restore_policy=BackupScanPolicy(base_patterns=("!.temp-copies/",)),
            )

            self.assertTrue((dest_root / "dragon_backups" / "store.db").exists())
            self.assertFalse((dest_root / "dragon_backups" / ".temp-copies").exists())
            self.assertTrue((source_root / "dragon_backups" / ".temp-copies" / "old-temp" / "stale.tmp").exists())
            self.assertGreaterEqual(result["paths_moved"], 1)

    def test_restore_keeps_what_restore_rules_match_even_when_backed_up(self) -> None:
        """Dragon Backup's own settings: backed up, but a restore keeps the current ones,
        and removes restored ones the folder no longer had."""
        with tempfile.TemporaryDirectory() as tmp_dir:
            source_root = Path(tmp_dir) / "old-env"
            dest_root = Path(tmp_dir) / "restored-env"
            (source_root / "config" / "dragonbackup").mkdir(parents=True)
            (source_root / "config" / "dragonbackup" / "dragonbackup.json").write_text("current")
            (source_root / "config" / "dragonbackup" / "new.txt").write_text("new")
            (source_root / "config" / "other.json").write_text("current other")
            (dest_root / "config" / "dragonbackup" / "cli").mkdir(parents=True)
            (dest_root / "config" / "dragonbackup" / "dragonbackup.json").write_text("old")
            (dest_root / "config" / "dragonbackup" / "cli" / "old.jar").write_text("old jar")
            (dest_root / "config" / "other.json").write_text("old other")
            (dest_root / "world" / "dragonbackup").mkdir(parents=True)
            (dest_root / "world" / "dragonbackup" / "dragonbackup-ops.json").write_text("[]")

            result = move_restore_preserved_paths(
                source_root,
                dest_root,
                backup_policy=BackupScanPolicy(base_patterns=DEFAULT_ENVIRONMENT_PATTERNS),
                restore_policy=BackupScanPolicy(base_patterns=DEFAULT_ENVIRONMENT_RESTORE_PATTERNS),
            )

            self.assertEqual((dest_root / "config" / "dragonbackup" / "dragonbackup.json").read_text(), "current")
            self.assertEqual((dest_root / "config" / "dragonbackup" / "new.txt").read_text(), "new")
            self.assertFalse((dest_root / "config" / "dragonbackup" / "cli").exists())
            self.assertEqual((dest_root / "config" / "other.json").read_text(), "old other")
            self.assertFalse((dest_root / "world" / "dragonbackup" / "dragonbackup-ops.json").exists())
            self.assertEqual(result["paths_removed"], 2)

    def test_saved_logins_are_left_out_of_environment_backups(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            env_root = Path(tmp_dir) / "env"
            for name in ("_SOMEMOD_ACCOUNTS_DO_NOT_SEND_TO_ANYONE/accounts.dat", "config/x/do_not_share.json",
                         "launcher_accounts.json", "launcher_accounts_microsoft_store.json",
                         "launcher_msa_credentials.bin", "launcher_profiles.json", "options.txt"):
                (env_root / name).parent.mkdir(parents=True, exist_ok=True)
                (env_root / name).write_text("x", encoding="utf-8")
            scanned = scan_snapshot_files(env_root, classify_regions=False,
                                          policy=BackupScanPolicy(base_patterns=DEFAULT_ENVIRONMENT_PATTERNS))
            kept = {path.relative_to(env_root).as_posix() for path in scanned["other_files"]}
            self.assertEqual(kept, {"launcher_profiles.json", "options.txt"})

    def test_default_restore_patterns_do_not_exclude_backup_stores_or_worlds(self) -> None:
        self.assertNotIn("dragon_backups/", DEFAULT_WORLD_RESTORE_PATTERNS)
        self.assertNotIn("_environments/", DEFAULT_WORLD_RESTORE_PATTERNS)
        self.assertNotIn("dragon_backups/", DEFAULT_ENVIRONMENT_RESTORE_PATTERNS)
        self.assertNotIn("_environments/", DEFAULT_ENVIRONMENT_RESTORE_PATTERNS)
        self.assertNotIn("saves/", DEFAULT_ENVIRONMENT_RESTORE_PATTERNS)
        self.assertNotIn("world/", DEFAULT_ENVIRONMENT_RESTORE_PATTERNS)
        self.assertNotIn("world_nether/", DEFAULT_ENVIRONMENT_RESTORE_PATTERNS)
        self.assertNotIn("world_the_end/", DEFAULT_ENVIRONMENT_RESTORE_PATTERNS)




if __name__ == "__main__":
    unittest.main()
