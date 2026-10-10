from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import os
import shutil

import pathspec

from .store_v2 import normalize_store_key


DEFAULT_BACKUP_POLICY_FILE = ".dragonbackupignore"
DEFAULT_ENVIRONMENT_POLICY_FILE = ".dragonbackupignore.environment"
DEFAULT_RESTORE_POLICY_FILE = ".dragonbackupignore.restore"
DEFAULT_ENVIRONMENT_RESTORE_POLICY_FILE = ".dragonbackupignore.environment.restore"
# What backups leave out.
DEFAULT_SHARED_BACKUP_PATTERNS = (
    "dragon_backups/",
    ".temp-copies/",
    "_environments/",
    "__pycache__/",
    ".pytest_cache/",
    "[Cc]ache/",
    "[Bb]ackup/",
    "[Bb]ackups/",
    # Saved logins: folders and files whose name warns against sending them (such as an
    # account-switcher mod's), and the official launcher's account files (environment:
    # below; old launchers kept access tokens in launcher_profiles.json).
    "*DO_NOT_SEND*",
    "*DO_NOT_SHARE*",
    "*do_not_send*",
    "*do_not_share*",
)
DEFAULT_WORLD_PATTERNS = DEFAULT_SHARED_BACKUP_PATTERNS
# World folders at the top of the environment only: a mod's own "world" folder (for
# example config/<mod>/world/) is part of the environment. These names are only the
# defaults: the world folders the game or server reports are left out of environment
# backups (and kept through environment restores) whatever they are called, such as a
# custom level-name, Bukkit's <level>_nether and plugin worlds or modded dimension
# folders. The mods pass them as exclude paths (environment_preserve_exclude_relpaths).
DEFAULT_ENVIRONMENT_WORLD_FOLDERS = (
    "/saves/",
    "/world/",
    "/world_nether/",
    "/world_the_end/",
)
DEFAULT_ENVIRONMENT_PATTERNS = DEFAULT_SHARED_BACKUP_PATTERNS + DEFAULT_ENVIRONMENT_WORLD_FOLDERS + (
    "/launcher_accounts*.json",
    "/launcher_msa_credentials*.bin",
    "/launcher_profiles*.json",
)

# What a restore does with the folder it replaces. A restore is written to a new folder,
# swapped in when the game has closed, and then what persists is moved over from the old
# folder whole, replacing any copy the snapshot had (so nothing is ever merged):
# - everything backups leave out (including rules a user adds), except what is dropped;
# - what is kept: paths that persist even though backups keep them (the current ones
#   win), or that must persist even if a rule lets them into backups.
# Restore rule files use the same form: a pattern keeps, "!pattern" drops.
DEFAULT_SHARED_KEPT_ON_RESTORE = (
    "dragon_backups/",
    "_environments/",
    "[Bb]ackup/",
    "[Bb]ackups/",
    "*DO_NOT_SEND*",
    "*DO_NOT_SHARE*",
    "*do_not_send*",
    "*do_not_share*",
    "dragonbackup-ops.json",
)
DEFAULT_WORLD_KEPT_ON_RESTORE = DEFAULT_SHARED_KEPT_ON_RESTORE
# Also every world (worlds have their own backups, so an environment restore never changes
# one, even if a rule once let it into an environment snapshot) and Dragon Backup's own
# settings (the Bukkit plugin keeps them in plugins/DragonBackup/).
DEFAULT_ENVIRONMENT_KEPT_ON_RESTORE = DEFAULT_SHARED_KEPT_ON_RESTORE + DEFAULT_ENVIRONMENT_WORLD_FOLDERS + (
    "/launcher_accounts*.json",
    "/launcher_msa_credentials*.bin",
    "/launcher_profiles*.json",
    "/config/dragonbackup/",
    "/plugins/DragonBackup/",
)
# Left out of backups and not worth keeping through a restore: rebuilt as needed, and
# possibly wrong for the restored files. Dropped even inside what is kept.
DEFAULT_SHARED_DROPPED_ON_RESTORE = (
    ".temp-copies/",
    "__pycache__/",
    ".pytest_cache/",
    "[Cc]ache/",
)
DEFAULT_WORLD_RESTORE_PATTERNS = DEFAULT_WORLD_KEPT_ON_RESTORE + tuple(
    '!' + p for p in DEFAULT_SHARED_DROPPED_ON_RESTORE)
DEFAULT_ENVIRONMENT_RESTORE_PATTERNS = DEFAULT_ENVIRONMENT_KEPT_ON_RESTORE + tuple(
    '!' + p for p in DEFAULT_SHARED_DROPPED_ON_RESTORE)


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

    def decision(self, path: Path) -> bool | None:
        """True or False from the last rule that matches the path, None when none does."""
        relative = self._relative_posix(path)
        if not relative:
            return None
        candidate = relative + '/' if path.is_dir() else relative
        return self.spec.check_file(candidate).include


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
    keep: tuple[str, ...] = (),
    skip: tuple[str, ...] = (),
) -> dict[str, int]:
    """After a restore into dest_root, moves what persists from source_root (the folder as
    it was): what backups leave out unless a negated restore rule drops it, and what the
    restore rules keep. Each such path moves whole and replaces the restored copy, if the
    snapshot had one, and a restored copy of a path that persists but no longer exists is
    removed, so the old and new folders are never merged. keep and skip are exact relative
    paths ahead of the rules: kept (world folders the server named, whatever their names),
    or neither kept nor removed (a world restored together with the environment)."""
    source_rules = _RestoreRules(restore_policy.compile(source_root), backup_policy.compile(source_root), keep, skip)
    dest_rules = _RestoreRules(restore_policy.compile(dest_root), backup_policy.compile(dest_root), keep, skip)

    stats = {
        'paths_selected': 0,
        'paths_moved': 0,
        'files_moved': 0,
        'directories_moved': 0,
        'bytes_moved': 0,
        'conflicts_skipped': 0,
        'paths_removed': 0,
    }
    dest_root.mkdir(parents=True, exist_ok=True)

    # Restored copies of what persists but is gone from the old folder.
    removed: set[Path] = set()
    for path in sorted(dest_root.rglob('*')):
        relative = path.relative_to(dest_root)
        if any(parent in removed for parent in relative.parents):
            continue
        if dest_rules.persists(path) and not os.path.lexists(source_root / relative):
            removed.add(relative)
    for relative in sorted(removed):
        _remove_path(dest_root / relative)
        stats['paths_removed'] += 1

    candidates: list[Path] = []
    selected: set[Path] = set()
    for path in sorted(source_root.rglob('*')):
        if not os.path.lexists(path):
            continue
        relative = path.relative_to(source_root)
        if any(parent in selected for parent in relative.parents):
            continue
        if source_rules.persists(path):
            candidates.append(path)
            selected.add(relative)
    stats['paths_selected'] = len(candidates)

    for source_path in candidates:
        _move_replacing(source_root, source_path, dest_root, source_rules, stats)

    return stats


class _RestoreRules:
    def __init__(self, patterns: CompiledBackupScanPolicy, backup: CompiledBackupScanPolicy,
                 keep: tuple[str, ...], skip: tuple[str, ...]):
        self.patterns = patterns
        self.backup = backup
        self.keep = tuple(k.strip('/') for k in keep if k.strip('/'))
        self.skip = tuple(k.strip('/') for k in skip if k.strip('/'))

    def decision(self, path: Path) -> bool | None:
        """True: kept; False: dropped (or skipped); None: as backups decide."""
        relative = self.patterns._relative_posix(path)
        if relative:
            if any(relative == root or relative.startswith(root + '/') for root in self.skip):
                return False
            if any(relative == root or relative.startswith(root + '/') for root in self.keep):
                return True
        return self.patterns.decision(path)

    def persists(self, path: Path) -> bool:
        decision = self.decision(path)
        return self.backup.should_exclude(path) if decision is None else decision


def _remove_path(path: Path) -> None:
    if path.is_dir() and not path.is_symlink():
        shutil.rmtree(path)
    else:
        path.unlink()


def _move_replacing(
    source_root: Path,
    source_path: Path,
    dest_root: Path,
    rules: _RestoreRules,
    stats: dict[str, int],
) -> None:
    dest_path = dest_root / source_path.relative_to(source_root)
    if source_path.is_dir() and not source_path.is_symlink() and _has_dropped_descendant(source_path, rules):
        # Move it piece by piece, leaving what is dropped behind.
        dest_path.mkdir(parents=True, exist_ok=True)
        for child in sorted(source_path.iterdir()):
            if rules.decision(child) is not False:
                _move_replacing(source_root, child, dest_root, rules, stats)
        return

    if os.path.lexists(dest_path):
        _remove_path(dest_path)
    dest_path.parent.mkdir(parents=True, exist_ok=True)
    size_bytes = _path_size_bytes(source_path)
    is_dir = source_path.is_dir()
    shutil.move(str(source_path), str(dest_path))
    stats['paths_moved'] += 1
    stats['directories_moved' if is_dir else 'files_moved'] += 1
    stats['bytes_moved'] += size_bytes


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


def _has_dropped_descendant(path: Path, rules: _RestoreRules) -> bool:
    for child in path.rglob('*'):
        if rules.decision(child) is False:
            return True
    return False

    for child in path.rglob('*'):
        if restore_policy.decision(child) is False:
            return True
    return False
