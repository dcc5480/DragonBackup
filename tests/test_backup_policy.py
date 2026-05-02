import tempfile
import unittest
from pathlib import Path

from mcbackup.backup_policy import BackupScanPolicy
from mcbackup.cli import _build_world_scan_policy, _estimate_snapshot_source_size
from mcbackup.snapshot_v2 import scan_snapshot_files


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

    def test_world_policy_loads_mcbackupignore_and_default_world_patterns(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            world_root = Path(tmp_dir) / "world"
            world_root.mkdir()
            store_root = Path(tmp_dir) / "store"
            store_root.mkdir()

            (world_root / ".mcbackupignore").write_text("keep.tmp\n", encoding="utf-8")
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

            (world_root / ".mcbackupignore").write_text("!cache/\n", encoding="utf-8")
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




if __name__ == "__main__":
    unittest.main()
