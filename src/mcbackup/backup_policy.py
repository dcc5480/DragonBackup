from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import shutil

import pathspec


DEFAULT_BACKUP_POLICY_FILE = ".mcbackupignore"
DEFAULT_ENVIRONMENT_POLICY_FILE = DEFAULT_BACKUP_POLICY_FILE
DEFAULT_SHARED_BACKUP_PATTERNS = (
    "mc_backups/",
    ".temp-copies/",
    "_environments/",
    "__pycache__/",
    ".pytest_cache/",
    "[Cc]ache/",
    "[Bb]ackup/",
    "[Bb]ackups/",
    "latest.log",
)
DEFAULT_WORLD_PATTERNS = DEFAULT_SHARED_BACKUP_PATTERNS
DEFAULT_ENVIRONMENT_PATTERNS = DEFAULT_SHARED_BACKUP_PATTERNS + (
    "saves/",
    "world/",
    "world_nether/",
    "world_the_end/",
)


def _normalize_policy_path(path: str) -> str:
    normalized = path.replace('\\', '/').strip()
    if normalized.startswith('./'):
        normalized = normalized[2:]
    return normalized.rstrip('/')


def _exclude_path_patterns(root_path: Path, exclude_path: Path) -> list[str]:
    try:
        relative = exclude_path.absolute().relative_to(root_path.absolute())
    except ValueError:
        return []

    rel_posix = _normalize_policy_path(relative.as_posix())
    if not rel_posix:
        return []

    return [
        f"/{rel_posix}",
        f"/{rel_posix}/**",
    ]


def _append_policy_pattern(patterns: list[str], pattern: str) -> None:
    patterns.append(pattern)

    stripped = pattern.strip()
    is_negated = stripped.startswith('!')
    body = stripped[1:] if is_negated else stripped
    if not body.endswith('/'):
        return

    descendant_pattern = body + '**'
    patterns.append(f"!{descendant_pattern}" if is_negated else descendant_pattern)


@dataclass(frozen=True)
class BackupScanPolicy:
    base_patterns: tuple[str, ...] = ()
    patterns: tuple[str, ...] = ()
    policy_files: tuple[Path, ...] = ()
    exclude_paths: tuple[Path, ...] = ()

    def compile(self, root_path: Path) -> "CompiledBackupScanPolicy":
        policy_patterns: list[str] = []
        for pattern in self.base_patterns:
            _append_policy_pattern(policy_patterns, pattern)
        for policy_file in self.policy_files:
            if not policy_file.exists():
                continue
            for line in policy_file.read_text(encoding='utf-8').splitlines():
                stripped = line.strip()
                if not stripped or stripped.startswith('#'):
                    continue
                _append_policy_pattern(policy_patterns, stripped)

        for pattern in self.patterns:
            _append_policy_pattern(policy_patterns, pattern)
        for exclude_path in self.exclude_paths:
            policy_patterns.extend(_exclude_path_patterns(root_path, exclude_path))

        spec = pathspec.PathSpec.from_lines('gitignore', policy_patterns)
        return CompiledBackupScanPolicy(root_path=root_path.absolute(), spec=spec)


@dataclass(frozen=True)
class CompiledBackupScanPolicy:
    root_path: Path
    spec: pathspec.PathSpec

    def _relative_posix(self, path: Path) -> str | None:
        try:
            return path.relative_to(self.root_path).as_posix()
        except ValueError:
            return None

    def should_exclude(self, path: Path) -> bool:
        relative = self._relative_posix(path)
        if not relative:
            return False
        candidate = relative + '/' if path.is_dir() else relative
        return self.spec.match_file(candidate)


def copy_filtered_tree(source_root: Path, dest_root: Path, policy: BackupScanPolicy) -> dict[str, int]:
    compiled_policy = policy.compile(source_root)
    files_copied = 0
    bytes_copied = 0

    dest_root.mkdir(parents=True, exist_ok=True)
    for path in source_root.rglob('*'):
        if compiled_policy.should_exclude(path):
            continue

        relative = path.relative_to(source_root)
        target = dest_root / relative
        if path.is_dir():
            target.mkdir(parents=True, exist_ok=True)
            continue
        if not path.is_file():
            continue

        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, target)
        files_copied += 1
        try:
            bytes_copied += path.stat().st_size
        except OSError:
            pass

    return {
        'files_copied': files_copied,
        'bytes_copied': bytes_copied,
    }
