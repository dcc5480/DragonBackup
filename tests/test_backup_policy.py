import tempfile
import unittest
from pathlib import Path

from mcbackup.backup_policy import BackupScanPolicy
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


if __name__ == "__main__":
    unittest.main()
