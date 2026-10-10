from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import os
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
# example config/<mod>/world/) is part of the environment. These are the defaults; the
# world folders the game or server reports are left out too, whatever their names (see
# DEFAULT_ENVIRONMENT_RESTORE_PATTERNS).
DEFAULT_ENVIRONMENT_PATTERNS = DEFAULT_SHARED_BACKUP_PATTERNS + (
    "/saves/",
    "/world/",
    "/world_nether/",
    "/world_the_end/",
    "/launcher_accounts*.json",
    "/launcher_msa_credentials*.bin",
    "/launcher_profiles*.json",
)
# Restore rules: a restore leaves the paths a rule matches as they are (the current ones
# are kept, even where backups keep them too); a negated rule ("!cache/") makes the
# restore replace or remove them instead. Paths no rule matches are left as they are when
# backups leave them out, and otherwise come from the snapshot.
DEFAULT_SHARED_RESTORE_PATTERNS = (
    "!.temp-copies/",
    "!__pycache__/",
    "!.pytest_cache/",
    "![Cc]ache/",
    "dragonbackup-ops.json",
)
DEFAULT_WORLD_RESTORE_PATTERNS = DEFAULT_SHARED_RESTORE_PATTERNS
# Dragon Backup's own settings (the Bukkit plugin keeps them in plugins/DragonBackup/), and
# the usual world folders, which have their own backups: an environment snapshot that holds
# a world (made while a rule let it in) must not merge its old files into the current one.
# These names are only the defaults. Backups and restores also leave out the world folders
# the game or server reports, whatever they are called (a custom level-name, Bukkit's
# <level>_nether and plugin worlds, modded dimension folders): the mods pass them as
# exclude paths, which restores keep as they are (environment_preserve_exclude_relpaths).
DEFAULT_ENVIRONMENT_RESTORE_PATTERNS = DEFAULT_SHARED_RESTORE_PATTERNS + (
    "/config/dragonbackup/",
    "/plugins/DragonBackup/",
    "/saves/",
    "/world/",
    "/world_nether/",
    "/world_the_end/",
)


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
    """After a restore into dest_root, puts back from source_root (the world or game folder
    as it was) what the restore leaves as it is: paths the restore rules match, which
    replace the restored ones (or, missing from source_root, are removed from dest_root),
    and paths backups leave out, which are merged in, unless a negated restore rule
    matches them. keep and skip are exact relative paths ahead of the rules: kept as they
    are (world folders the server named, whatever their names), or neither kept nor carried
    over (a world restored together with the environment)."""
    compiled_backup_policy = backup_policy.compile(source_root)
    compiled_restore_policy = _RestoreRules(restore_policy.compile(source_root), keep, skip)

    candidates: list[Path] = []
    replaced: set[Path] = set()
    selected_relatives: set[Path] = set()

    for path in sorted(source_root.rglob('*')):
        if not path.exists():
            continue
        decision = compiled_restore_policy.decision(path)
        if not (compiled_backup_policy.should_exclude(path) if decision is None else decision):
            continue

        relative = path.relative_to(source_root)
        if any(parent in selected_relatives for parent in relative.parents if parent != Path('.')):
            continue

        candidates.append(path)
        selected_relatives.add(relative)
        if decision:
            replaced.add(path)

    stats = {
        'paths_selected': len(candidates),
        'paths_moved': 0,
        'files_moved': 0,
        'directories_moved': 0,
        'bytes_moved': 0,
        'conflicts_skipped': 0,
        'paths_removed': 0,
    }

    dest_root.mkdir(parents=True, exist_ok=True)
    # Kept paths the old folder did not have: the restore leaves them absent.
    compiled_dest_policy = _RestoreRules(restore_policy.compile(dest_root), keep, skip)
    removed: set[Path] = set()
    for path in sorted(dest_root.rglob('*')):
        relative = path.relative_to(dest_root)
        if any(parent in removed for parent in relative.parents):
            continue
        if compiled_dest_policy.decision(path) and not os.path.lexists(source_root / relative):
            removed.add(relative)
    for relative in sorted(removed):
        _remove_path(dest_root / relative)
        stats['paths_removed'] += 1

    for source_path in candidates:
        _merge_move_path(source_root, source_path, dest_root, compiled_restore_policy, stats,
                         replace=source_path in replaced)

    return stats


class _RestoreRules:
    def __init__(self, patterns: CompiledBackupScanPolicy, keep: tuple[str, ...], skip: tuple[str, ...]):
        self.patterns = patterns
        self.keep = tuple(k.strip('/') for k in keep if k.strip('/'))
        self.skip = tuple(k.strip('/') for k in skip if k.strip('/'))

    def decision(self, path: Path) -> bool | None:
        relative = self.patterns._relative_posix(path)
        if relative:
            if any(relative == root or relative.startswith(root + '/') for root in self.skip):
                return False
            if any(relative == root or relative.startswith(root + '/') for root in self.keep):
                return True
        return self.patterns.decision(path)


def _remove_path(path: Path) -> None:
    if path.is_dir() and not path.is_symlink():
        shutil.rmtree(path)
    else:
        path.unlink()


def _merge_move_path(
    source_root: Path,
    source_path: Path,
    dest_root: Path,
    restore_policy: _RestoreRules,
    stats: dict[str, int],
    replace: bool = False,
) -> None:
    if not source_path.exists():
        return

    relative = source_path.relative_to(source_root)
    dest_path = dest_root / relative

    if source_path.is_dir() and _has_unkept_descendant(source_path, restore_policy):
        for child in sorted(source_path.iterdir()):
            if restore_policy.decision(child) is False:
                continue
            _merge_move_path(source_root, child, dest_root, restore_policy, stats, replace)
        try:
            source_path.rmdir()
        except OSError:
            pass
        return

    if replace and os.path.lexists(dest_path):
        _remove_path(dest_path)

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
            if restore_policy.decision(child) is False:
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


def _has_unkept_descendant(path: Path, restore_policy: _RestoreRules) -> bool:
    if not path.is_dir():
        return False

    for child in path.rglob('*'):
        if restore_policy.decision(child) is False:
            return True
    return False
