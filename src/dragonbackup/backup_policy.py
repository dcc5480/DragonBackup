from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import shutil

import pathspec

from .store_v2 import normalize_store_key


DEFAULT_BACKUP_POLICY_FILE = ".dragonbackupignore"
DEFAULT_ENVIRONMENT_POLICY_FILE = DEFAULT_BACKUP_POLICY_FILE
DEFAULT_RESTORE_POLICY_FILE = ".dragonbackupignore.restore"
DEFAULT_ENVIRONMENT_RESTORE_POLICY_FILE = ".dragonbackupignore.environment.restore"
DEFAULT_SHARED_BACKUP_PATTERNS = (
    "dragon_backups/",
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
# World folders at the top of the environment only: a mod's own "world" folder (for
# example config/<mod>/world/) is part of the environment.
DEFAULT_ENVIRONMENT_PATTERNS = DEFAULT_SHARED_BACKUP_PATTERNS + (
    "/saves/",
    "/world/",
    "/world_nether/",
    "/world_the_end/",
)
DEFAULT_SHARED_RESTORE_PATTERNS = (
    ".temp-copies/",
    "__pycache__/",
    ".pytest_cache/",
    "[Cc]ache/",
)
DEFAULT_WORLD_RESTORE_PATTERNS = DEFAULT_SHARED_RESTORE_PATTERNS
DEFAULT_ENVIRONMENT_RESTORE_PATTERNS = DEFAULT_SHARED_RESTORE_PATTERNS


def _normalize_policy_path(path: str) -> str:
    normalized = normalize_store_key(path).strip()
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


def move_restore_preserved_paths(
    source_root: Path,
    dest_root: Path,
    *,
    backup_policy: BackupScanPolicy,
    restore_policy: BackupScanPolicy,
) -> dict[str, int]:
    compiled_backup_policy = backup_policy.compile(source_root)
    compiled_restore_policy = restore_policy.compile(source_root)

    candidates: list[Path] = []
    selected_relatives: set[Path] = set()

    for path in sorted(source_root.rglob('*')):
        if not path.exists():
            continue
        if not compiled_backup_policy.should_exclude(path):
            continue
        if compiled_restore_policy.should_exclude(path):
            continue

        relative = path.relative_to(source_root)
        if any(parent in selected_relatives for parent in relative.parents if parent != Path('.')):
            continue

        candidates.append(path)
        selected_relatives.add(relative)

    stats = {
        'paths_selected': len(candidates),
        'paths_moved': 0,
        'files_moved': 0,
        'directories_moved': 0,
        'bytes_moved': 0,
        'conflicts_skipped': 0,
    }

    dest_root.mkdir(parents=True, exist_ok=True)
    for source_path in candidates:
        _merge_move_path(source_root, source_path, dest_root, compiled_restore_policy, stats)

    return stats


def _merge_move_path(
    source_root: Path,
    source_path: Path,
    dest_root: Path,
    restore_policy: CompiledBackupScanPolicy,
    stats: dict[str, int],
) -> None:
    if not source_path.exists():
        return

    relative = source_path.relative_to(source_root)
    dest_path = dest_root / relative

    if source_path.is_dir() and _has_restore_excluded_descendant(source_path, restore_policy):
        for child in sorted(source_path.iterdir()):
            if restore_policy.should_exclude(child):
                continue
            _merge_move_path(source_root, child, dest_root, restore_policy, stats)
        try:
            source_path.rmdir()
        except OSError:
            pass
        return

    if not dest_path.exists():
        dest_path.parent.mkdir(parents=True, exist_ok=True)
        size_bytes = _path_size_bytes(source_path)
        shutil.move(str(source_path), str(dest_path))
        stats['paths_moved'] += 1
        if dest_path.is_dir():
            stats['directories_moved'] += 1
        else:
            stats['files_moved'] += 1
        stats['bytes_moved'] += size_bytes
        return

    if source_path.is_dir() and dest_path.is_dir():
        for child in sorted(source_path.iterdir()):
            if restore_policy.should_exclude(child):
                continue
            _merge_move_path(source_root, child, dest_root, restore_policy, stats)
        try:
            source_path.rmdir()
        except OSError:
            pass
        return

    stats['conflicts_skipped'] += 1


def _path_size_bytes(path: Path) -> int:
    try:
        if path.is_file():
            return path.stat().st_size
    except OSError:
        return 0

    total = 0
    if path.is_dir():
        for child in path.rglob('*'):
            try:
                if child.is_file():
                    total += child.stat().st_size
            except OSError:
                continue
    return total


def _has_restore_excluded_descendant(path: Path, restore_policy: CompiledBackupScanPolicy) -> bool:
    if not path.is_dir():
        return False

    for child in path.rglob('*'):
        if restore_policy.should_exclude(child):
            return True
    return False
