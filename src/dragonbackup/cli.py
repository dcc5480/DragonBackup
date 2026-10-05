from __future__ import annotations

"""
Command-line interface for Minecraft world backup system.

Commands:
- backup: Create a snapshot of a world
- restore: Restore a world from a snapshot
- list: List all snapshots
- compare: Compare two snapshots
- verify: Verify snapshot integrity
- stats: Show store statistics
"""

import argparse
import json
import os
import stat
import subprocess
import sys
import shutil
import tempfile
import time
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path

try:
    import fcntl
except ImportError:
    fcntl = None

try:
    import msvcrt
except ImportError:
    msvcrt = None

from .backup_policy import (
    BackupScanPolicy,
    DEFAULT_BACKUP_POLICY_FILE,
    DEFAULT_ENVIRONMENT_POLICY_FILE,
    DEFAULT_ENVIRONMENT_RESTORE_POLICY_FILE,
    DEFAULT_ENVIRONMENT_RESTORE_PATTERNS,
    DEFAULT_ENVIRONMENT_PATTERNS,
    DEFAULT_RESTORE_POLICY_FILE,
    DEFAULT_WORLD_RESTORE_PATTERNS,
    DEFAULT_WORLD_PATTERNS,
    copy_filtered_tree,
    move_restore_preserved_paths,
)
from .store_v2 import BackupStoreV2
from .snapshot_v2 import build_snapshot_created_label, build_snapshot_stats_lines, create_snapshot_v2, list_snapshots_v2, load_snapshot_v2, parse_chunk_manifest_ref, parse_diff_ref, parse_file_manifest_ref, scan_snapshot_files
from .restore_v2 import restore_selected_files_v2, restore_snapshot_v2, verify_snapshot_v2
from .validate import validate_snapshot_v2
from .logging_config import setup_logging, log_info, log_error, log_warning, log_exception, log_command_start, log_command_end, get_log_file


_SPACE_WARNING_FRACTION = 0.25
_SPACE_WARNING_HEADROOM = 5 * 1024 * 1024 * 1024
_ORPHAN_MANIFEST_FILENAME = 'orphaned-data.json'
_ORPHAN_CATEGORY_TEMPCOPY = 'tempcopy'
_ORPHAN_CATEGORY_SNAPSHOT_TEMP = 'snapshot-temp-file'
_ORPHAN_CATEGORY_SQLITE_ROW_REPORT = 'sqlite-row-report'
_ORPHAN_STATUS_IN_PROGRESS = 'in-progress'
_ORPHAN_STATUS_ORPHANED = 'orphaned'
_ORPHAN_STATUS_QUEUED = 'queued'
_PROGRESS_WRITE_INTERVAL_SECONDS = 2.0
_PROGRESS_WRITE_UPDATE_GRANULARITY = 32


def _resolve_git_commit_hash(project_root: Path) -> str | None:
    git_dir = project_root / '.git'
    if not git_dir.exists():
        return None

    try:
        result = subprocess.run(
            ['git', '-C', str(project_root), 'rev-parse', 'HEAD'],
            capture_output=True,
            text=True,
            check=False,
            timeout=5,
        )
    except (OSError, subprocess.SubprocessError):
        return None

    if result.returncode != 0:
        return None

    commit_hash = result.stdout.strip()
    return commit_hash or None


def _build_mod_runtime_metadata(args) -> dict:
    metadata = {}

    project_root = getattr(args, 'project_root', None)
    if project_root is not None:
        metadata['dragonbackup_project_root'] = str(project_root)
        commit_hash = _resolve_git_commit_hash(project_root)
        if commit_hash is not None:
            metadata['dragonbackup_project_commit'] = commit_hash

    mod_loader = getattr(args, 'mod_loader', None)
    mod_version = getattr(args, 'mod_version', None)
    mod_minecraft_version = getattr(args, 'mod_minecraft_version', None)

    if mod_loader:
        metadata['dragonbackup_mod_loader'] = mod_loader
    if mod_version:
        metadata['dragonbackup_mod_version'] = mod_version
    if mod_minecraft_version:
        metadata['dragonbackup_mod_minecraft_version'] = mod_minecraft_version

    if mod_loader and mod_version and mod_minecraft_version:
        metadata['dragonbackup_mod_runtime'] = (
            f"dragonbackup-{mod_version}-mc.{mod_minecraft_version}-{mod_loader}"
        )

    return metadata


def _format_bytes(size_bytes: int) -> str:
    if size_bytes < 1024:
        return f"{size_bytes} B"
    if size_bytes < 1024 * 1024:
        return f"{size_bytes / 1024:.1f} KiB"
    if size_bytes < 1024 * 1024 * 1024:
        return f"{size_bytes / 1024 / 1024:.1f} MiB"
    return f"{size_bytes / 1024 / 1024 / 1024:.2f} GiB"


def _estimate_directory_size(root: Path) -> int:
    total = 0
    for path in root.rglob('*'):
        try:
            if path.is_file():
                total += path.stat().st_size
        except OSError:
            continue
    return total


def _estimate_snapshot_source_size(root: Path, policy: BackupScanPolicy | None = None) -> int:
    scanned = scan_snapshot_files(root, classify_regions=False, policy=policy)
    total = 0
    for path in scanned['other_files']:
        try:
            total += path.stat().st_size
        except OSError:
            continue
    return total


def _looks_like_world_root(path: Path) -> bool:
    return path.is_dir() and (
        (path / 'level.dat').exists()
        or (path / 'region').is_dir()
        or (path / 'DIM-1').is_dir()
        or (path / 'DIM1').is_dir()
    )


def _world_root_name(root: Path) -> str:
    name = root.name.strip()
    if not name:
        raise ValueError(f'World root must have a directory name: {root}')
    return name


def _normalize_world_roots(world_roots: list[Path]) -> list[Path]:
    normalized: list[Path] = []
    seen_paths: set[str] = set()
    seen_names: dict[str, Path] = {}

    for raw_root in world_roots:
        root = raw_root.resolve()
        if not root.exists() or not root.is_dir():
            raise ValueError(f'World root does not exist or is not a directory: {root}')

        root_key = str(root)
        if root_key in seen_paths:
            continue

        root_name = _world_root_name(root)
        previous = seen_names.get(root_name)
        if previous is not None and previous != root:
            raise ValueError(
                f'Multi-root backups require unique directory names, but both {previous} and {root} use {root_name!r}.'
            )

        seen_paths.add(root_key)
        seen_names[root_name] = root
        normalized.append(root)

    return normalized


def _world_root_metadata_updates(world_roots: list[Path]) -> dict[str, object]:
    if len(world_roots) <= 1:
        return {}
    return {
        'world_root_names': [_world_root_name(root) for root in world_roots],
        'primary_world_root_name': _world_root_name(world_roots[0]),
    }


def _manifest_world_root_names(manifest: dict) -> list[str]:
    metadata = manifest.get('metadata')
    if not isinstance(metadata, dict):
        return []

    raw_names = metadata.get('world_root_names')
    if isinstance(raw_names, list):
        names = [str(value).strip() for value in raw_names if isinstance(value, str) and value.strip()]
        if names:
            return names

    primary_name = metadata.get('primary_world_root_name')
    if isinstance(primary_name, str) and primary_name.strip():
        return [primary_name.strip()]

    return []


def _bundle_root_child_names(bundle_root: Path) -> list[str]:
    try:
        return sorted(child.name for child in bundle_root.iterdir() if child.is_dir())
    except OSError:
        return []


def _is_multi_root_bundle_root(bundle_root: Path, *, primary_root_name: str | None = None, expected_root_names: list[str] | None = None) -> bool:
    if not bundle_root.exists() or not bundle_root.is_dir() or _looks_like_world_root(bundle_root):
        return False

    child_names = _bundle_root_child_names(bundle_root)
    if not child_names:
        return False

    if primary_root_name is not None and primary_root_name not in child_names:
        return False

    if expected_root_names:
        return all((bundle_root / root_name).is_dir() for root_name in expected_root_names)

    return True


def _link_or_copy_filtered_tree(source_root: Path, dest_root: Path, policy: BackupScanPolicy) -> dict[str, int]:
    compiled_policy = policy.compile(source_root)
    files_copied = 0
    bytes_copied = 0

    dest_root.mkdir(parents=True, exist_ok=True)
    for path in sorted(source_root.rglob('*')):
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
        try:
            os.link(path, target)
        except OSError:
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


def _stage_multi_root_world_bundle(
    *,
    world_roots: list[Path],
    store_path: Path,
    world_exclude: list[str] | None = None,
    world_include: list[str] | None = None,
    world_policy_file: Path | None = None,
    verbose: bool = False,
) -> Path:
    stage_base = _shared_backup_root(store_path) / '.temp-multi-root'
    stage_base.mkdir(parents=True, exist_ok=True)
    bundle_root = Path(tempfile.mkdtemp(prefix='dragonbackup_world_bundle_', dir=stage_base))

    try:
        for world_root in world_roots:
            staged_root = bundle_root / _world_root_name(world_root)
            policy = _build_world_scan_policy(
                world_path=world_root,
                world_store_path=store_path,
                world_exclude=world_exclude,
                world_include=world_include,
                world_policy_file=world_policy_file,
            )
            copy_stats = _link_or_copy_filtered_tree(world_root, staged_root, policy)
            if verbose:
                print(
                    f"[dragonbackup] Staged world root {world_root} -> {staged_root} "
                    f"({copy_stats['files_copied']} files, {_format_bytes(copy_stats['bytes_copied'])})",
                    file=sys.stderr,
                )
        return bundle_root
    except Exception:
        shutil.rmtree(bundle_root, ignore_errors=True)
        raise


def _cleanup_temp_path(path: Path | None) -> None:
    if path is None:
        return
    _remove_path_with_retries(path)


def _rmtree_onerror(func, path, exc_info):
    try:
        os.chmod(path, stat.S_IWRITE | stat.S_IREAD | stat.S_IEXEC)
    except OSError:
        pass
    func(path)


def _remove_path_with_retries(path: Path | None, attempts: int = 10) -> None:
    """Deletes a file or tree, retrying. Other programs can briefly get in the way: on
    Windows antivirus, indexing or sync tools hold files open; on macOS Finder writes a new
    .DS_Store into a folder that is open in a window; network file systems keep .nfs* files
    while a deleted file is still open elsewhere."""
    if path is None:
        return

    last_error: Exception | None = None
    for attempt in range(attempts):
        try:
            if not path.exists():
                return
            if path.is_dir() and not path.is_symlink():
                shutil.rmtree(path, onerror=_rmtree_onerror)
            else:
                path.unlink()
            return
        except FileNotFoundError:
            return
        except Exception as exc:
            last_error = exc
            _best_effort_remove_contents(path)
            if attempt + 1 < attempts:
                time.sleep(0.1 * (attempt + 1))

    if last_error is not None:
        raise last_error


def _move_with_retries(source: Path, dest: Path, attempts: int = 10) -> None:
    """Renames a file or folder, retrying while another program holds a file in it open
    (Windows refuses such renames). Falls back to copying only across file systems."""
    import errno
    for attempt in range(attempts):
        try:
            os.rename(source, dest)
            return
        except (FileNotFoundError, FileExistsError):
            raise
        except OSError as exc:
            if exc.errno == errno.EXDEV:
                shutil.move(str(source), str(dest))
                return
            if attempt + 1 == attempts:
                raise
            time.sleep(0.1 * (attempt + 1))


def _best_effort_remove_contents(path: Path) -> None:
    if not path.exists() or path.is_symlink() or path.is_file():
        return

    try:
        entries = sorted(path.rglob('*'), key=lambda p: len(p.parts), reverse=True)
    except Exception:
        return

    for entry in entries:
        try:
            if entry.is_symlink() or entry.is_file():
                entry.unlink()
            elif entry.is_dir():
                entry.rmdir()
        except Exception:
            continue

    try:
        path.rmdir()
    except Exception:
        pass


def _resolve_validation_world_source(
    *,
    manifest: dict,
    primary_root: Path,
    extra_world_roots: list[Path],
    store_path: Path,
    quiet: bool,
) -> tuple[Path, Path | None]:
    if extra_world_roots:
        world_roots = _normalize_world_roots([primary_root] + extra_world_roots)
        bundle_root = _stage_multi_root_world_bundle(
            world_roots=world_roots,
            store_path=store_path,
            verbose=not quiet,
        )
        return bundle_root, bundle_root

    expected_root_names = _manifest_world_root_names(manifest)
    if len(expected_root_names) <= 1:
        return primary_root, None

    if _is_multi_root_bundle_root(primary_root, expected_root_names=expected_root_names):
        return primary_root, None

    sibling_roots = [primary_root.parent / root_name for root_name in expected_root_names]
    missing = [root for root in sibling_roots if not root.exists() or not root.is_dir()]
    if missing:
        raise ValueError(
            'Multi-root snapshot validation requires all world roots. Missing: ' + ', '.join(str(root) for root in missing)
        )

    bundle_root = _stage_multi_root_world_bundle(
        world_roots=_normalize_world_roots(sibling_roots),
        store_path=store_path,
        verbose=not quiet,
    )
    return bundle_root, bundle_root


def _existing_path_for_usage(path: Path) -> Path:
    candidate = path.resolve()
    while not candidate.exists() and candidate.parent != candidate:
        candidate = candidate.parent
    return candidate


def _same_filesystem(path_a: Path, path_b: Path) -> bool:
    try:
        return _existing_path_for_usage(path_a).stat().st_dev == _existing_path_for_usage(path_b).stat().st_dev
    except OSError:
        return False


def _should_warn_for_usage(required_bytes: int, free_bytes: int) -> bool:
    if required_bytes <= 0 or free_bytes <= 0:
        return False
    return required_bytes >= free_bytes * _SPACE_WARNING_FRACTION or (free_bytes - required_bytes) < _SPACE_WARNING_HEADROOM


def _build_backup_space_warnings(
    world_path: Path,
    store_path: Path,
    *,
    include_temp_copy: bool,
    first_backup: bool,
    estimated_source_size: int | None = None,
) -> list[str]:
    warnings = []
    world_size = estimated_source_size if estimated_source_size is not None else _estimate_directory_size(world_path)
    if world_size <= 0:
        return warnings

    temp_required = world_size if include_temp_copy else 0
    store_required = world_size if first_backup else 0

    if first_backup:
        total_required = temp_required + store_required
        if include_temp_copy:
            warnings.append(
                f"First backup estimate: temporary copy {_format_bytes(temp_required)} + backup storage up to {_format_bytes(store_required)}; worst-case total about {_format_bytes(total_required)}."
            )
        else:
            warnings.append(
                f"First backup estimate: backup storage may grow by up to {_format_bytes(store_required)}."
            )

    temp_path = world_path if not include_temp_copy else store_path / ".temp-copies"
    temp_free = shutil.disk_usage(_existing_path_for_usage(temp_path)).free
    store_free = shutil.disk_usage(_existing_path_for_usage(store_path)).free

    if include_temp_copy and _same_filesystem(temp_path, store_path):
        combined_required = temp_required + store_required
        if _should_warn_for_usage(combined_required, temp_free):
            warnings.append(
                f"Backup may use about {_format_bytes(combined_required)} on the same filesystem as the temp copy and backup store; available space is {_format_bytes(temp_free)}."
            )
    else:
        if include_temp_copy and _should_warn_for_usage(temp_required, temp_free):
            warnings.append(
                f"Temporary world copy may use about {_format_bytes(temp_required)}; available space on that filesystem is {_format_bytes(temp_free)}."
            )
        if store_required > 0 and _should_warn_for_usage(store_required, store_free):
            warnings.append(
                f"Backup store may need up to {_format_bytes(store_required)} for this first snapshot; available space is {_format_bytes(store_free)}."
            )
        elif not first_backup and store_free < _SPACE_WARNING_HEADROOM:
            warnings.append(
                f"Backup store filesystem has low free space remaining: {_format_bytes(store_free)}."
            )

    return warnings


def _emit_backup_space_warnings(warnings: list[str], *, quiet: bool) -> None:
    for warning in warnings:
        log_warning(warning)
        if not quiet:
            print(f"Warning: {warning}", file=sys.stderr)


def _sanitize_store_name(name: str) -> str:
    safe = ''.join(ch if ch.isalnum() or ch in ('-', '_', '.') else '_' for ch in name.strip())
    return safe or 'environment'


def _default_environment_store_path(world_store_path: Path, environment_path: Path, environment_name: str | None) -> Path:
    base_name = environment_name or environment_path.name or 'environment'
    return world_store_path.resolve().parent / '_environments' / _sanitize_store_name(base_name)


def _store_logs_dir(store_path: Path) -> Path:
    return store_path.resolve() / 'logs'


def _store_notify_dir(store_path: Path) -> Path:
    return _store_logs_dir(store_path) / 'notify'


def _shared_backup_root(store_path: Path) -> Path:
    resolved = store_path.resolve()
    if resolved.parent.name == '_environments' and resolved.parent.parent != resolved.parent:
        return resolved.parent.parent
    return resolved.parent


def _snapshot_total_new_size(manifest: dict) -> int:
    stats = manifest.get('stats', {})
    return (
        stats.get('added_chunks_size', 0)
        + stats.get('updated_chunks_size', 0)
        + stats.get('diff_chunks_size', 0)
        + stats.get('added_files_size', 0)
        + stats.get('updated_files_size', 0)
        + stats.get('new_files_size', 0)
        + stats.get('diff_files_size', 0)
        + stats.get('manifest_size', 0)
    )


def _store_total_size(store: BackupStoreV2) -> int:
    store.flush_pending_writes()
    stats = store.stats()
    manifest_total = sum(snapshot.get('manifest_size', 0) for snapshot in list_snapshots_v2(store))
    return stats['chunks_size'] + stats.get('files_size', 0) + manifest_total + _store_logs_size(store.store_path)


def _store_logs_size(store_path: Path) -> int:
    """Bytes of everything under <store>/logs (logs and the mod's notification files)."""
    total = 0
    for path in _store_logs_dir(Path(store_path)).rglob('*'):
        try:
            if path.is_file():
                total += path.stat().st_size
        except OSError:
            pass  # removed while counting
    return total


def _write_mod_notification(path: Path | None, payload: dict[str, object], *, verbose: bool) -> None:
    if path is None:
        return

    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, 'w', encoding='utf-8') as handle:
        json.dump(payload, handle, indent=2)

    if verbose:
        print(f"[mod-backup] Wrote notification to {path}", file=sys.stderr)


def _snapshot_manifest_path(store: BackupStoreV2, version: int) -> Path:
    return store.get_snapshot_path(version)


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def _write_json_atomic(path: Path, payload: dict[str, object]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temp_path = path.with_name(path.name + '.tmp')
    with open(temp_path, 'w', encoding='utf-8') as handle:
        json.dump(payload, handle, indent=2)
    os.replace(temp_path, path)


def _default_progress_state() -> dict[str, object]:
    return {
        'phase': None,
        'backup_non_region_total': -1,
        'backup_non_region_completed': 0,
        'backup_region_total': -1,
        'backup_region_completed': 0,
        'validation_non_region_total': -1,
        'validation_non_region_completed': 0,
        'validation_region_total': -1,
        'validation_region_completed': 0,
        'restore_non_region_total': -1,
        'restore_non_region_completed': 0,
        'restore_region_total': -1,
        'restore_region_completed': 0,
        'updated_at': _utc_now_iso(),
    }


def _load_progress_state(path: Path) -> dict[str, object]:
    if path.exists():
        try:
            with open(path, 'r', encoding='utf-8') as handle:
                data = json.load(handle)
            if isinstance(data, dict):
                state = _default_progress_state()
                state.update(data)
                return state
        except Exception:
            pass
    return _default_progress_state()


def _acquire_progress_lock(lock_handle) -> None:
    if msvcrt is not None:
        while True:
            try:
                lock_handle.seek(0)
                msvcrt.locking(lock_handle.fileno(), msvcrt.LK_LOCK, 1)
                return
            except OSError:
                time.sleep(0.05)
    elif fcntl is not None:
        fcntl.flock(lock_handle.fileno(), fcntl.LOCK_EX)


def _release_progress_lock(lock_handle) -> None:
    if msvcrt is not None:
        lock_handle.seek(0)
        msvcrt.locking(lock_handle.fileno(), msvcrt.LK_UNLCK, 1)
    elif fcntl is not None:
        fcntl.flock(lock_handle.fileno(), fcntl.LOCK_UN)


@contextmanager
def _locked_progress_state(path: Path):
    path.parent.mkdir(parents=True, exist_ok=True)
    lock_path = path.with_name(path.name + '.lock')
    with open(lock_path, 'a+', encoding='utf-8') as lock_handle:
        _acquire_progress_lock(lock_handle)
        try:
            yield _load_progress_state(path)
        finally:
            _release_progress_lock(lock_handle)


class _ModProgressReporter:
    def __init__(self, path: Path):
        self.path = path.resolve()
        self.pending_updates = 0
        self.last_write_monotonic = 0.0
        self.pending_completed = {
            'backup_non_region_completed': 0,
            'backup_region_completed': 0,
            'validation_non_region_completed': 0,
            'validation_region_completed': 0,
            'restore_non_region_completed': 0,
            'restore_region_completed': 0,
        }

    def _write_locked_state(self, state: dict[str, object]) -> None:
        state['updated_at'] = _utc_now_iso()
        _write_json_atomic(self.path, state)

    def set_phase(self, phase: str) -> None:
        with _locked_progress_state(self.path) as state:
            state['phase'] = phase
            self._write_locked_state(state)

    def add_backup_totals(self, *, non_region_total: int, region_total: int) -> None:
        with _locked_progress_state(self.path) as state:
            state['backup_non_region_total'] = max(0, int(state.get('backup_non_region_total', -1))) + max(0, int(non_region_total))
            state['backup_region_total'] = max(0, int(state.get('backup_region_total', -1))) + max(0, int(region_total))
            state['backup_non_region_completed'] = max(0, int(state.get('backup_non_region_completed', 0)))
            state['backup_region_completed'] = max(0, int(state.get('backup_region_completed', 0)))
            self._write_locked_state(state)

    def ensure_restore_totals(self, *, non_region_total: int, region_total: int) -> None:
        with _locked_progress_state(self.path) as state:
            if int(state.get('restore_non_region_total', -1)) >= 0 and int(state.get('restore_region_total', -1)) >= 0:
                return
            state['restore_non_region_total'] = max(0, int(non_region_total))
            state['restore_non_region_completed'] = 0
            state['restore_region_total'] = max(0, int(region_total))
            state['restore_region_completed'] = 0
            self._write_locked_state(state)

    def add_validation_totals(self, *, non_region_total: int, region_total: int) -> None:
        with _locked_progress_state(self.path) as state:
            state['validation_non_region_total'] = max(0, int(state.get('validation_non_region_total', -1))) + max(0, int(non_region_total))
            state['validation_region_total'] = max(0, int(state.get('validation_region_total', -1))) + max(0, int(region_total))
            state['validation_non_region_completed'] = max(0, int(state.get('validation_non_region_completed', 0)))
            state['validation_region_completed'] = max(0, int(state.get('validation_region_completed', 0)))
            self._write_locked_state(state)

    def advance_backup_non_region(self) -> None:
        self._increment('backup_non_region_completed')

    def advance_backup_region(self) -> None:
        self._increment('backup_region_completed')

    def advance_restore_non_region(self) -> None:
        self._increment('restore_non_region_completed')

    def advance_restore_region(self) -> None:
        self._increment('restore_region_completed')

    def advance_validation_non_region(self) -> None:
        self._increment('validation_non_region_completed')

    def advance_validation_region(self) -> None:
        self._increment('validation_region_completed')

    def _increment(self, key: str) -> None:
        self.pending_completed[key] = int(self.pending_completed.get(key, 0)) + 1
        self.pending_updates += 1
        self.flush(force=False)

    def flush(self, *, force: bool) -> None:
        now = time.monotonic()
        if not force:
            if self.pending_updates < _PROGRESS_WRITE_UPDATE_GRANULARITY and (now - self.last_write_monotonic) < _PROGRESS_WRITE_INTERVAL_SECONDS:
                return
        pending = {key: value for key, value in self.pending_completed.items() if value}
        if pending:
            with _locked_progress_state(self.path) as state:
                for key, value in pending.items():
                    state[key] = max(0, int(state.get(key, 0))) + value
                self._write_locked_state(state)
            for key in pending:
                self.pending_completed[key] = 0
        self.pending_updates = 0
        self.last_write_monotonic = now


def _snapshot_file_counts(manifest: dict[str, object]) -> dict[str, int | str]:
    regions = manifest.get('regions', {})
    other_files = manifest.get('other_files', {})

    region_file_count = 0
    if isinstance(regions, dict):
        region_file_count = sum(
            1 for entry in regions.values()
            if not (isinstance(entry, dict) and '_error' in entry)
        )

    other_file_count = 0
    if isinstance(other_files, dict):
        other_file_count = sum(
            1 for entry in other_files.values()
            if not (isinstance(entry, dict) and '_error' in entry)
        )

    return {
        'snapshot_kind': str(manifest.get('snapshot_kind', 'world')),
        'region_file_count': region_file_count,
        'other_file_count': other_file_count,
    }


def _load_orphan_manifest(path: Path) -> dict[str, object]:
    if not path.exists():
        return {
            'version': 1,
            'updated_at': _utc_now_iso(),
            'entries': [],
        }

    with open(path, 'r', encoding='utf-8') as handle:
        data = json.load(handle)

    entries = data.get('entries')
    if not isinstance(entries, list):
        entries = []

    return {
        'version': 1,
        'updated_at': data.get('updated_at', _utc_now_iso()),
        'entries': [entry for entry in entries if isinstance(entry, dict)],
    }


def _save_orphan_manifest(path: Path, manifest: dict[str, object]) -> None:
    manifest['updated_at'] = _utc_now_iso()
    _write_json_atomic(path, manifest)


def _resolve_orphan_manifest_path(temp_copy_root: Path | None, store_path: Path | None = None) -> Path | None:
    if store_path is not None:
        return _shared_backup_root(store_path) / _ORPHAN_MANIFEST_FILENAME
    if temp_copy_root is None:
        return None
    return temp_copy_root.parent / _ORPHAN_MANIFEST_FILENAME


def _calculate_artifact_size(path: Path) -> int:
    try:
        if path.is_file():
            return path.stat().st_size
        if path.is_dir():
            total = 0
            for child in path.rglob('*'):
                if child.is_file():
                    total += child.stat().st_size
            return total
    except OSError:
        return 0
    return 0


def _resolve_orphan_report_path(store_path: Path, report_name: str) -> Path:
    safe_store_name = _sanitize_store_name(str(store_path.resolve()))
    return _shared_backup_root(store_path) / 'reports' / f'{report_name}-{safe_store_name}.json'


def _upsert_orphan_entry(path: Path, entry: dict[str, object]) -> None:
    manifest = _load_orphan_manifest(path)
    entries = manifest['entries']
    assert isinstance(entries, list)

    entry = dict(entry)
    entry_path = entry.get('path')
    if 'size_bytes' not in entry and isinstance(entry_path, str):
        normalized_path = Path(entry_path).resolve()
        entry['path'] = str(normalized_path)
        artifact_size = _calculate_artifact_size(normalized_path)
        entry['size_bytes'] = artifact_size
        entry_path = entry['path']
    entry['last_seen_at'] = _utc_now_iso()
    existing_index = None
    for index, existing in enumerate(entries):
        if existing.get('category') != entry.get('category'):
            continue
        existing_path = existing.get('path')
        if not isinstance(existing_path, str) or not isinstance(entry_path, str):
            if existing_path == entry_path:
                existing_index = index
                break
            continue
        if Path(existing_path).resolve() == Path(entry_path).resolve():
            existing_index = index
            break

    if existing_index is not None:
        existing = dict(entries[existing_index])
        if 'first_seen_at' not in entry and existing.get('first_seen_at') is not None:
            entry['first_seen_at'] = existing['first_seen_at']
        existing.update(entry)
        entries[existing_index] = existing
    else:
        entry.setdefault('first_seen_at', entry['last_seen_at'])
        entries.append(entry)

    _save_orphan_manifest(path, manifest)


def _remove_orphan_entry(path: Path | None, *, category: str, artifact_path: Path) -> None:
    if path is None or not path.exists():
        return

    manifest = _load_orphan_manifest(path)
    entries = manifest['entries']
    assert isinstance(entries, list)
    artifact_resolved = artifact_path.resolve()
    manifest['entries'] = [
        entry for entry in entries
        if not (
            entry.get('category') == category
            and isinstance(entry.get('path'), str)
            and Path(str(entry.get('path'))).resolve() == artifact_resolved
        )
    ]
    _save_orphan_manifest(path, manifest)


def _update_temp_copy_orphan_entry(
    manifest_path: Path | None,
    temp_copy_root: Path | None,
    *,
    status: str,
    reason: str | None = None,
    world_name: str | None = None,
    store_path: Path | None = None,
    environment_store_path: Path | None = None,
    snapshot_version: int | None = None,
    environment_snapshot_version: int | None = None,
    temp_environment_copy_path: Path | None = None,
) -> None:
    if manifest_path is None or temp_copy_root is None:
        return

    entry: dict[str, object] = {
        'category': _ORPHAN_CATEGORY_TEMPCOPY,
        'path': str(temp_copy_root.resolve()),
        'status': status,
    }
    if reason is not None:
        entry['reason'] = reason
    if world_name is not None:
        entry['world_name'] = world_name
    if store_path is not None:
        entry['store_path'] = str(store_path.resolve())
    if environment_store_path is not None:
        entry['environment_store_path'] = str(environment_store_path.resolve())
    if snapshot_version is not None:
        entry['snapshot_version'] = snapshot_version
    if environment_snapshot_version is not None:
        entry['environment_snapshot_version'] = environment_snapshot_version
    if temp_environment_copy_path is not None:
        entry['temp_environment_copy_path'] = str(temp_environment_copy_path.resolve())

    _upsert_orphan_entry(manifest_path, entry)


def _sweep_orphaned_artifacts(
    manifest_path: Path | None,
    *,
    temp_base_dir: Path | None,
    store_paths: list[Path],
    active_temp_roots: set[Path] | None = None,
) -> None:
    if manifest_path is None:
        return

    active_temp_roots = {path.resolve() for path in (active_temp_roots or set())}
    manifest = _load_orphan_manifest(manifest_path)
    entries = manifest['entries']
    assert isinstance(entries, list)
    tracked_tempcopy_paths = {
        Path(str(entry.get('path'))).resolve()
        for entry in entries
        if entry.get('category') == _ORPHAN_CATEGORY_TEMPCOPY
        and entry.get('status') == _ORPHAN_STATUS_QUEUED
        and isinstance(entry.get('path'), str)
    }
    tracked_snapshot_temp_paths = {
        Path(str(entry.get('path'))).resolve()
        for entry in entries
        if entry.get('category') == _ORPHAN_CATEGORY_SNAPSHOT_TEMP and isinstance(entry.get('path'), str)
    }

    if temp_base_dir is not None and temp_base_dir.exists():
        for child in temp_base_dir.iterdir():
            if not child.is_dir() or not child.name.startswith('dragonbackup_'):
                continue
            if child.resolve() in active_temp_roots:
                continue
            if child.resolve() in tracked_tempcopy_paths:
                continue
            _upsert_orphan_entry(
                manifest_path,
                {
                    'category': _ORPHAN_CATEGORY_TEMPCOPY,
                    'path': str(child),
                    'status': _ORPHAN_STATUS_ORPHANED,
                    'reason': 'Detected at backup start',
                },
            )

    for store_path in store_paths:
        snapshots_root = store_path / 'snapshots'
        if not snapshots_root.exists():
            continue
        for temp_file in snapshots_root.rglob('*.tmp'):
            if temp_file.resolve() in tracked_snapshot_temp_paths:
                continue
            _upsert_orphan_entry(
                manifest_path,
                {
                    'category': _ORPHAN_CATEGORY_SNAPSHOT_TEMP,
                    'path': str(temp_file),
                    'status': _ORPHAN_STATUS_ORPHANED,
                    'reason': 'Detected at backup start',
                    'store_path': str(store_path),
                },
            )

    manifest = _load_orphan_manifest(manifest_path)
    entries = manifest['entries']
    assert isinstance(entries, list)
    manifest['entries'] = [entry for entry in entries if Path(str(entry.get('path', ''))).exists()]
    _save_orphan_manifest(manifest_path, manifest)


def _tempcopy_has_environment(entry: dict[str, object], temp_copy_root: Path | None = None) -> bool:
    env_copy_path = entry.get('temp_environment_copy_path')
    if isinstance(env_copy_path, str) and env_copy_path:
        return True

    candidate_root = temp_copy_root
    if candidate_root is None:
        path_value = entry.get('path')
        if isinstance(path_value, str) and path_value:
            candidate_root = Path(path_value)

    if candidate_root is None:
        return False
    return (candidate_root / '__environment__').exists()


def _increment_tempcopy_summary(summary: dict[str, int], prefix: str, entry: dict[str, object], temp_copy_root: Path | None = None) -> None:
    summary[f'{prefix}_world'] += 1
    if _tempcopy_has_environment(entry, temp_copy_root):
        summary[f'{prefix}_environment'] += 1


def _advance_tempcopy_queue(temp_base_dir: Path, manifest_path: Path | None = None) -> dict[str, int]:
    temp_base_dir = temp_base_dir.resolve()
    if manifest_path is None:
        manifest_path = temp_base_dir / _ORPHAN_MANIFEST_FILENAME
    _sweep_orphaned_artifacts(
        manifest_path,
        temp_base_dir=temp_base_dir,
        store_paths=[],
        active_temp_roots=set(),
    )

    manifest = _load_orphan_manifest(manifest_path)
    entries = manifest['entries']
    assert isinstance(entries, list)

    summary = {
        'deleted_world': 0,
        'deleted_environment': 0,
        'queued_world': 0,
        'queued_environment': 0,
    }

    retained_entries: list[dict[str, object]] = []
    for entry in entries:
        if entry.get('category') != _ORPHAN_CATEGORY_TEMPCOPY:
            retained_entries.append(entry)
            continue

        temp_copy_root = Path(str(entry.get('path', '')))
        if entry.get('status') == _ORPHAN_STATUS_QUEUED:
            if temp_copy_root.exists():
                _remove_path_with_retries(temp_copy_root)
                _increment_tempcopy_summary(summary, 'deleted', entry, temp_copy_root)
            continue

        if temp_copy_root.exists():
            updated_entry = dict(entry)
            updated_entry['status'] = _ORPHAN_STATUS_QUEUED
            updated_entry['reason'] = 'Queued for deletion at next backup start'
            retained_entries.append(updated_entry)
            _increment_tempcopy_summary(summary, 'queued', updated_entry, temp_copy_root)

    manifest['entries'] = retained_entries
    _save_orphan_manifest(manifest_path, manifest)
    return summary


def _prune_orphaned_artifacts(
    manifest_path: Path,
    *,
    categories: set[str],
) -> tuple[int, int, int]:
    manifest = _load_orphan_manifest(manifest_path)
    entries = manifest['entries']
    assert isinstance(entries, list)

    kept_entries: list[dict[str, object]] = []
    removed = 0
    failed = 0
    reclaimed_bytes = 0
    for entry in entries:
        category = entry.get('category')
        artifact_path = Path(str(entry.get('path', '')))
        if category not in categories:
            kept_entries.append(entry)
            continue

        entry_size = entry.get('size_bytes')
        if not isinstance(entry_size, int):
            entry_size = _calculate_artifact_size(artifact_path)

        if not artifact_path.exists():
            removed += 1
            reclaimed_bytes += entry_size
            continue

        try:
            if artifact_path.is_dir():
                _remove_path_with_retries(artifact_path)
            else:
                _remove_path_with_retries(artifact_path)
            removed += 1
            reclaimed_bytes += entry_size
        except Exception:
            failed += 1
            kept_entries.append(entry)

    manifest['entries'] = kept_entries
    _save_orphan_manifest(manifest_path, manifest)
    return removed, failed, reclaimed_bytes


def _resolve_chunk_diff_base_version(store: BackupStoreV2, region_key: str, cx: int, cz: int, version: int) -> int | None:
    chunk_data = store.chunks.get(region_key, cx, cz, version)
    if chunk_data is None or not store.chunks.is_diff(region_key, cx, cz, version):
        return None

    from .chunk_diff import deserialize_diff

    try:
        diff = deserialize_diff(chunk_data)
    except Exception:
        return store.chunks.get_previous_version(region_key, cx, cz, version)

    if isinstance(diff.base_hash, str) and ':' in diff.base_hash:
        try:
            return int(diff.base_hash.rsplit(':', 1)[1])
        except ValueError:
            return store.chunks.get_previous_version(region_key, cx, cz, version)

    return store.chunks.get_previous_version(region_key, cx, cz, version)


def _resolve_file_diff_base_version(store: BackupStoreV2, path: str, version: int) -> int | None:
    file_data = store.files.get(path, version)
    if file_data is None or not store.files.is_diff(path, version):
        return None

    from .chunk_diff import deserialize_diff

    try:
        diff = deserialize_diff(file_data)
    except Exception:
        return None

    if isinstance(diff.base_hash, str) and ':' in diff.base_hash:
        try:
            return int(diff.base_hash.rsplit(':', 1)[1])
        except ValueError:
            return None
    return None


def _mark_reachable_chunk_chain(
    store: BackupStoreV2,
    region_key: str,
    cx: int,
    cz: int,
    version: int,
    reachable_chunks: set[tuple[str, int, int, int]],
) -> None:
    current_version = version
    visited_versions: set[int] = set()

    while current_version is not None and current_version not in visited_versions:
        visited_versions.add(current_version)
        ref = (region_key, cx, cz, current_version)
        if ref in reachable_chunks:
            return
        reachable_chunks.add(ref)

        if not store.chunks.is_diff(region_key, cx, cz, current_version):
            return
        current_version = _resolve_chunk_diff_base_version(store, region_key, cx, cz, current_version)


def _mark_reachable_file_chain(
    store: BackupStoreV2,
    path: str,
    version: int,
    reachable_files: set[tuple[str, int]],
) -> None:
    current_version = version
    visited_versions: set[int] = set()

    while current_version is not None and current_version not in visited_versions:
        visited_versions.add(current_version)
        ref = (path, current_version)
        if ref in reachable_files:
            return
        reachable_files.add(ref)

        if not store.files.is_diff(path, current_version):
            return
        current_version = _resolve_file_diff_base_version(store, path, current_version)


def _collect_reachable_store_refs(store: BackupStoreV2) -> tuple[set[tuple[str, int, int, int]], set[tuple[str, int]]]:
    reachable_chunks: set[tuple[str, int, int, int]] = set()
    reachable_files: set[tuple[str, int]] = set()

    for version in store.list_snapshot_versions():
        manifest = load_snapshot_v2(store, version)

        for region_key, chunk_versions in manifest.get('regions', {}).items():
            if not isinstance(chunk_versions, dict) or '_error' in chunk_versions:
                continue
            for coord, ver_info in chunk_versions.items():
                if coord.startswith('_'):
                    continue
                chunk_version, _, is_removed, _, _ = parse_chunk_manifest_ref(ver_info)
                if chunk_version is None or is_removed:
                    continue
                cx, cz = map(int, coord.split(','))
                _mark_reachable_chunk_chain(store, region_key, cx, cz, chunk_version, reachable_chunks)

        for file_key, ver_info in manifest.get('other_files', {}).items():
            if isinstance(ver_info, dict) and '_error' in ver_info:
                continue
            file_version, _, is_removed, _, _, _ = parse_file_manifest_ref(ver_info)
            if is_removed:
                continue
            if file_version is None:
                continue
            _mark_reachable_file_chain(store, file_key, file_version, reachable_files)

    return reachable_chunks, reachable_files


def _scan_orphaned_sqlite_rows(store: BackupStoreV2) -> dict[str, object]:
    reachable_chunks, reachable_files = _collect_reachable_store_refs(store)

    orphaned_chunks: list[dict[str, object]] = []
    orphaned_files: list[dict[str, object]] = []
    chunk_bytes = 0
    file_bytes = 0

    cursor = store.conn.execute(
        """SELECT r.path, c.cx, c.cz, c.version, LENGTH(c.data)
           FROM chunks c
           JOIN regions r ON r.region_id = c.region_id
           ORDER BY r.path, c.cx, c.cz, c.version"""
    )
    for region_path, cx, cz, version, size_bytes in cursor.fetchall():
        ref = (region_path, cx, cz, version)
        if ref in reachable_chunks:
            continue
        row_size = int(size_bytes or 0)
        chunk_bytes += row_size
        orphaned_chunks.append(
            {
                'region_path': region_path,
                'cx': cx,
                'cz': cz,
                'version': version,
                'size_bytes': row_size,
            }
        )

    cursor = store.conn.execute(
        "SELECT path, version, LENGTH(data) FROM files ORDER BY path, version"
    )
    for path, version, size_bytes in cursor.fetchall():
        ref = (path, version)
        if ref in reachable_files:
            continue
        row_size = int(size_bytes or 0)
        file_bytes += row_size
        orphaned_files.append(
            {
                'path': path,
                'version': version,
                'size_bytes': row_size,
            }
        )

    return {
        'version': 1,
        'generated_at': _utc_now_iso(),
        'store_path': str(store.store_path),
        'summary': {
            'chunk_rows': len(orphaned_chunks),
            'file_rows': len(orphaned_files),
            'row_count': len(orphaned_chunks) + len(orphaned_files),
            'chunk_size_bytes': chunk_bytes,
            'file_size_bytes': file_bytes,
            'reclaimable_size_bytes': chunk_bytes + file_bytes,
        },
        'orphaned_chunks': orphaned_chunks,
        'orphaned_files': orphaned_files,
    }


def _record_sqlite_orphan_report(
    manifest_path: Path,
    *,
    store_path: Path,
    report_path: Path,
    report: dict[str, object],
) -> None:
    summary = report.get('summary', {})
    if not isinstance(summary, dict):
        summary = {}

    row_count = int(summary.get('row_count', 0) or 0)
    if row_count == 0:
        if report_path.exists():
            report_path.unlink()
        _remove_orphan_entry(manifest_path, category=_ORPHAN_CATEGORY_SQLITE_ROW_REPORT, artifact_path=report_path)
        return

    _write_json_atomic(report_path, report)
    _upsert_orphan_entry(
        manifest_path,
        {
            'category': _ORPHAN_CATEGORY_SQLITE_ROW_REPORT,
            'path': str(report_path),
            'status': 'tracked',
            'store_path': str(store_path),
            'row_count': row_count,
            'chunk_rows': int(summary.get('chunk_rows', 0) or 0),
            'file_rows': int(summary.get('file_rows', 0) or 0),
            'size_bytes': int(summary.get('reclaimable_size_bytes', 0) or 0),
            'report_file_size_bytes': _calculate_artifact_size(report_path),
        },
    )


def _update_snapshot_metadata(store: BackupStoreV2, version: int, metadata_updates: dict[str, object]) -> None:
    manifest_path = _snapshot_manifest_path(store, version)
    with open(manifest_path, 'r', encoding='utf-8') as handle:
        manifest = json.load(handle)
    metadata = manifest.get('metadata')
    if not isinstance(metadata, dict):
        metadata = {}
    metadata.update(metadata_updates)
    manifest['metadata'] = metadata
    _write_json_atomic(manifest_path, manifest)


def _build_scan_policy(
    *,
    root_path: Path,
    base_patterns: tuple[str, ...],
    store_path: Path | None = None,
    exclude: list[str] | None = None,
    include: list[str] | None = None,
    policy_file: Path | None = None,
    exclude_paths: list[Path] | None = None,
) -> BackupScanPolicy:
    patterns = []
    patterns.extend(exclude or [])
    patterns.extend(f"!{pattern}" for pattern in (include or []))

    policy_files: list[Path] = []
    default_policy_file = root_path / DEFAULT_BACKUP_POLICY_FILE
    if default_policy_file.exists():
        policy_files.append(default_policy_file)
    if policy_file is not None:
        policy_files.append(policy_file)

    compiled_exclude_paths: list[Path] = []
    if store_path is not None:
        compiled_exclude_paths.append(store_path.resolve())
    if exclude_paths is not None:
        compiled_exclude_paths.extend(path.resolve() for path in exclude_paths)

    return BackupScanPolicy(
        base_patterns=base_patterns,
        patterns=tuple(patterns),
        policy_files=tuple(policy_files),
        exclude_paths=tuple(compiled_exclude_paths),
    )


def _build_estimate_scan_policy(
    *,
    root_path: Path,
    snapshot_kind: str,
    store_path: Path | None = None,
    policy_file: Path | None = None,
    exclude_paths: list[Path] | None = None,
) -> BackupScanPolicy:
    if snapshot_kind == 'world':
        base_patterns = tuple(DEFAULT_WORLD_PATTERNS)
    elif snapshot_kind == 'environment':
        base_patterns = tuple(DEFAULT_ENVIRONMENT_PATTERNS)
    else:
        raise ValueError(f'Unsupported snapshot kind: {snapshot_kind}')

    return _build_scan_policy(
        root_path=root_path,
        base_patterns=base_patterns,
        store_path=store_path,
        policy_file=policy_file,
        exclude_paths=exclude_paths,
    )


def _build_world_scan_policy(
    *,
    world_path: Path,
    world_store_path: Path,
    world_exclude: list[str] | None = None,
    world_include: list[str] | None = None,
    world_policy_file: Path | None = None,
) -> BackupScanPolicy:
    return _build_scan_policy(
        root_path=world_path,
        base_patterns=tuple(DEFAULT_WORLD_PATTERNS),
        store_path=world_store_path,
        exclude=world_exclude,
        include=world_include,
        policy_file=world_policy_file,
    )


def _build_environment_scan_policy(
    *,
    environment_path: Path,
    environment_store_path: Path,
    world_path: Path,
    world_store_path: Path,
    world_paths: list[Path] | None = None,
    environment_exclude: list[str] | None = None,
    environment_include: list[str] | None = None,
    environment_policy_file: Path | None = None,
) -> BackupScanPolicy:
    exclude_paths = list(world_paths or [world_path])
    exclude_paths.append(world_store_path)
    return _build_scan_policy(
        root_path=environment_path,
        base_patterns=tuple(DEFAULT_ENVIRONMENT_PATTERNS),
        store_path=environment_store_path,
        exclude=environment_exclude,
        include=environment_include,
        policy_file=environment_policy_file,
        exclude_paths=exclude_paths,
    )


def _build_environment_only_scan_policy(
    *,
    environment_path: Path,
    environment_store_path: Path,
    environment_policy_file: Path | None = None,
    exclude_paths: list[Path] | None = None,
) -> BackupScanPolicy:
    return _build_scan_policy(
        root_path=environment_path,
        base_patterns=tuple(DEFAULT_ENVIRONMENT_PATTERNS),
        store_path=environment_store_path,
        exclude=None,
        include=None,
        policy_file=environment_policy_file,
        exclude_paths=[environment_store_path, *(exclude_paths or [])],
    )


def _build_restore_preserve_policy(
    *,
    root_path: Path,
    snapshot_kind: str,
    policy_file: Path | None = None,
) -> BackupScanPolicy:
    if snapshot_kind == 'world':
        base_patterns = tuple(DEFAULT_WORLD_RESTORE_PATTERNS)
        default_policy_file = root_path / DEFAULT_RESTORE_POLICY_FILE
    elif snapshot_kind == 'environment':
        base_patterns = tuple(DEFAULT_ENVIRONMENT_RESTORE_PATTERNS)
        default_policy_file = root_path / DEFAULT_ENVIRONMENT_RESTORE_POLICY_FILE
    else:
        raise ValueError(f'Unsupported snapshot kind: {snapshot_kind}')

    policy_files: list[Path] = []
    if default_policy_file.exists():
        policy_files.append(default_policy_file)
    if policy_file is not None:
        policy_files.append(policy_file)

    return BackupScanPolicy(
        base_patterns=base_patterns,
        policy_files=tuple(policy_files),
    )


def _log_snapshot_summary(manifest: dict, *, prefix: str = '') -> None:
    for line in build_snapshot_stats_lines(manifest):
        log_info(f"{prefix}{line.strip()}")


def _print_snapshot_summary(manifest: dict, *, file=None, include_file_type_breakdown: bool | None = None) -> None:
    output = file if file is not None else sys.stdout
    print(f"{build_snapshot_created_label(manifest)}: version {manifest['version']}", file=output)
    for line in build_snapshot_stats_lines(manifest, include_file_type_breakdown=include_file_type_breakdown):
        print(line, file=output)


def _resolve_linked_environment(manifest: dict, environment_override: Path | None = None) -> dict[str, object] | None:
    metadata = manifest.get('metadata')
    if not isinstance(metadata, dict):
        return None

    version = metadata.get('linked_environment_snapshot_version')
    store_path = metadata.get('linked_environment_store')
    if version is None or not isinstance(store_path, str) or not store_path:
        return None

    environment_root = environment_override or (
        Path(metadata['linked_environment_root']) if isinstance(metadata.get('linked_environment_root'), str) else None
    )
    linked_name = metadata.get('linked_environment_name')
    return {
        'version': int(version),
        'store_path': Path(store_path),
        'environment_root': environment_root,
        'environment_name': linked_name if isinstance(linked_name, str) else None,
    }


def _resolve_linked_world(manifest: dict) -> dict[str, object] | None:
    metadata = manifest.get('metadata')
    if not isinstance(metadata, dict):
        return None

    version = metadata.get('linked_world_snapshot_version')
    store_path = metadata.get('linked_world_store')
    if version is None or not isinstance(store_path, str) or not store_path:
        return None

    world_root = Path(metadata['linked_world_root']) if isinstance(metadata.get('linked_world_root'), str) else None
    world_name = metadata.get('linked_world_name')
    return {
        'version': int(version),
        'store_path': Path(store_path),
        'world_root': world_root,
        'world_name': world_name if isinstance(world_name, str) else None,
        'world_root_names': _manifest_world_root_names(manifest),
    }


def _print_validation_result(result: dict, *, quiet: bool, label: str) -> None:
    if quiet:
        return

    print(f"\n{label} validation {'PASSED' if result['valid'] else 'FAILED'}")
    print(f"  Chunks: {result['chunks_valid']}/{result['chunks_total']} valid")
    if result['chunks_invalid'] > 0:
        for err in result['chunk_errors'][:5]:
            print(f"    - {err}")
        if len(result['chunk_errors']) > 5:
            print(f"    ... and {len(result['chunk_errors']) - 5} more")

    print(f"  Files: {result['files_valid']}/{result['files_total']} valid")
    nbt_total = result.get('nbt_files_total', 0)
    nbt_valid = result.get('nbt_files_valid', 0)
    if nbt_total > 0:
        print(f"    NBT files: {nbt_valid}/{nbt_total} valid")
        for err in result.get('nbt_file_errors', [])[:3]:
            print(f"      - {err}")
    bin_total = result.get('binary_files_total', 0)
    bin_valid = result.get('binary_files_valid', 0)
    if bin_total > 0:
        print(f"    Binary files: {bin_valid}/{bin_total} valid")
        for err in result.get('binary_file_errors', [])[:3]:
            print(f"      - {err}")

    missing_in_orig = result.get('files_missing_in_original', [])
    if missing_in_orig:
        print(f"  Files in backup but not in original source: {len(missing_in_orig)}")
        for file_name in missing_in_orig[:10]:
            print(f"    - {file_name}")
        if len(missing_in_orig) > 10:
            print(f"    ... and {len(missing_in_orig) - 10} more")


def _run_validation_pass(
    store: BackupStoreV2,
    version: int,
    source_path: Path,
    *,
    quiet: bool,
    label: str,
    max_errors: int,
    tag_tracker=None,
    verbose: bool | None = None,
    on_region_processed=None,
    on_other_file_processed=None,
) -> dict:
    if verbose is None:
        verbose = not quiet

    log_info(f"Starting {label.lower()} validation of snapshot {version}")
    if not quiet:
        print(f"\nValidating {label.lower()} snapshot {version}...")

    result = validate_snapshot_v2(
        store,
        version,
        source_path,
        verbose=verbose,
        max_errors=max_errors,
        tag_tracker=tag_tracker,
        on_region_processed=on_region_processed,
        on_other_file_processed=on_other_file_processed,
    )

    for err in result.get('chunk_errors', []):
        log_error(f"{label} chunk error: {err}")
    for err in result.get('file_errors', []):
        log_error(f"{label} file error: {err}")
    for err in result.get('nbt_file_errors', []):
        log_error(f"{label} NBT file error: {err}")
    for err in result.get('binary_file_errors', []):
        log_error(f"{label} binary file error: {err}")

    log_command_end(
        f"validation-{label.lower().replace(' ', '-')}",
        result['valid'],
        chunks_valid=result['chunks_valid'],
        chunks_total=result['chunks_total'],
        chunks_removed=result.get('chunks_removed', 0),
        files_valid=result['files_valid'],
        files_total=result['files_total'],
    )
    _print_validation_result(result, quiet=quiet, label=label)
    return result


def _prepare_environment_copy(
    *,
    environment_path: Path,
    environment_store_path: Path,
    world_path: Path,
    world_store_path: Path,
    environment_policy: BackupScanPolicy,
    temp_parent: Path,
    environment_name: str,
    verbose: bool,
) -> tuple[Path, Path]:
    staged_root = temp_parent / '__environment__' / _sanitize_store_name(environment_name)
    if staged_root.exists():
        _remove_path_with_retries(staged_root)
    if verbose:
        print(f"[mod-backup] Creating filtered environment copy: {environment_path} -> {staged_root}", file=sys.stderr)
    copy_stats = copy_filtered_tree(environment_path, staged_root, environment_policy)
    log_info(
        f"Prepared environment copy with {copy_stats['files_copied']} files ({_format_bytes(copy_stats['bytes_copied'])}) at {staged_root}"
    )
    return staged_root, staged_root.parent


def cmd_backup(args):
    """Create a snapshot of a Minecraft world."""
    if not args.no_environment and args.environment is None:
        print("Error: --environment is required unless --no-environment is set.", file=sys.stderr)
        return 1

    if args.environment is not None:
        args.environment = args.environment.resolve()
        if not args.environment.exists():
            print(f"Error: environment path does not exist: {args.environment}", file=sys.stderr)
            return 1
        if args.environment == args.world.resolve():
            print("Error: environment path must be separate from the world path.", file=sys.stderr)
            return 1

    args.world = args.world.resolve()
    args.extra_world = [path.resolve() for path in getattr(args, 'extra_world', [])]
    args.store = args.store.resolve()

    try:
        world_roots = _normalize_world_roots([args.world] + args.extra_world)
    except ValueError as e:
        print(f"Error: {e}", file=sys.stderr)
        return 1

    staged_world_bundle = None
    backup_world_source = args.world
    validate_world_source = args.world
    if len(world_roots) > 1:
        staged_world_bundle = _stage_multi_root_world_bundle(
            world_roots=world_roots,
            store_path=args.store,
            world_exclude=args.exclude,
            world_include=args.include,
            world_policy_file=args.policy_file,
            verbose=not args.quiet,
        )
        backup_world_source = staged_world_bundle
        validate_world_source = staged_world_bundle

    world_policy = None if staged_world_bundle is not None else _build_world_scan_policy(
        world_path=args.world,
        world_store_path=args.store,
        world_exclude=args.exclude,
        world_include=args.include,
        world_policy_file=args.policy_file,
    )

    store = BackupStoreV2(args.store, store_uncompressed=args.store_uncompressed)
    environment_store = None
    environment_store_path = None
    environment_version = None
    
    # Set up logging
    setup_logging(args.store, "backup")
    log_command_start("backup", world=str(args.world), world_roots=[str(root) for root in world_roots], store=str(args.store))

    try:
        if args.environment is not None:
            environment_store_path = (
                args.environment_store.resolve()
                if args.environment_store is not None
                else _default_environment_store_path(args.store, args.environment, args.environment_name)
            )
            if environment_store_path == args.store:
                print("Error: environment store must be separate from the world store.", file=sys.stderr)
                store.close()
                return 1

            environment_store = BackupStoreV2(environment_store_path, store_uncompressed=False)
            environment_warnings = _build_backup_space_warnings(
                args.environment,
                environment_store_path,
                include_temp_copy=False,
                first_backup=len(environment_store.list_snapshot_versions()) == 0,
            )
            _emit_backup_space_warnings(environment_warnings, quiet=args.quiet)

            environment_policy = _build_environment_scan_policy(
                environment_path=args.environment,
                environment_store_path=environment_store_path,
                world_path=args.world,
                world_store_path=args.store,
                world_paths=world_roots,
                environment_exclude=args.environment_exclude,
                environment_include=args.environment_include,
                environment_policy_file=args.environment_policy_file,
            )
            environment_metadata = {
                'environment_root': str(args.environment),
                'environment_store': str(environment_store_path),
                'linked_environment_name': args.environment_name or args.environment.name,
                'policy_files': [str(path) for path in environment_policy.policy_files],
                'policy_patterns': list(environment_policy.patterns),
                'linked_world_store': str(args.store),
                'linked_world_root': str(args.world),
            }
            if len(world_roots) > 1:
                environment_metadata['linked_world_roots'] = [str(root) for root in world_roots]
                environment_metadata.update(_world_root_metadata_updates(world_roots))

            try:
                environment_version = create_snapshot_v2(
                    args.environment,
                    environment_store,
                    name=args.name,
                    world_name=args.environment_name or args.environment.name,
                    enable_diffs=not args.disable_diffs,
                    diff_chain_mode=args.diff_chain,
                    diff_threshold=args.diff_threshold,
                    verbose=False,
                    snapshot_kind='environment',
                    scan_policy=environment_policy,
                    metadata=environment_metadata,
                )
                environment_manifest = load_snapshot_v2(environment_store, environment_version)
                _log_snapshot_summary(environment_manifest, prefix='Environment ')
                log_info(f"Environment snapshot version {environment_version} created successfully")
            except Exception as e:
                log_exception(f"Environment backup failed: {e}")
                # Errors are shown even with --quiet, which only silences progress.
                print(f"Error: environment backup failed: {e}", file=sys.stderr)
                print(f"See log file: {get_log_file()}", file=sys.stderr)
                store.close()
                environment_store.close()
                return 1

        warning_messages = _build_backup_space_warnings(
            backup_world_source,
            args.store,
            include_temp_copy=False,
            first_backup=len(store.list_snapshot_versions()) == 0,
            estimated_source_size=_estimate_directory_size(backup_world_source) if staged_world_bundle is not None else None,
        )
        _emit_backup_space_warnings(warning_messages, quiet=args.quiet)

        metadata = {
            'linked_environment_snapshot_version': environment_version,
            'linked_environment_store': str(environment_store_path) if environment_store_path is not None else None,
            'linked_environment_root': str(args.environment) if args.environment is not None else None,
            'linked_environment_name': args.environment_name or (args.environment.name if args.environment is not None else None),
            'policy_files': [str(path) for path in world_policy.policy_files] if world_policy is not None else [],
            'policy_patterns': list(world_policy.patterns) if world_policy is not None else [],
            'world_root': str(args.world),
        }
        metadata.update(_world_root_metadata_updates(world_roots))

        version = create_snapshot_v2(
            backup_world_source,
            store,
            name=args.name,
            metadata=metadata,
            enable_diffs=not args.disable_diffs,
            diff_chain_mode=args.diff_chain,
            diff_threshold=args.diff_threshold,
            verbose=not args.quiet,
            scan_policy=world_policy,
            minecraft_info_path=args.world,
        )
        manifest = load_snapshot_v2(store, version)
        _log_snapshot_summary(manifest)
        log_info(f"Snapshot version {version} created successfully")

        if environment_store is not None and environment_version is not None:
            environment_updates = {
                'linked_world_snapshot_version': version,
                'linked_world_name': args.world.name,
            }
            if len(world_roots) > 1:
                environment_updates['linked_world_roots'] = [str(root) for root in world_roots]
                environment_updates.update(_world_root_metadata_updates(world_roots))
            _update_snapshot_metadata(
                environment_store,
                environment_version,
                environment_updates,
            )
    except Exception as e:
        log_exception(f"Backup failed: {e}")
        # Errors are shown even with --quiet, which only silences progress.
        print(f"Error: {e}", file=sys.stderr)
        print(f"See log file: {get_log_file()}", file=sys.stderr)
        store.close()
        if environment_store is not None:
            environment_store.close()
        _cleanup_temp_path(staged_world_bundle)
        return 1
    
    if not args.quiet:
        if environment_version is not None and environment_store_path is not None:
            print(f"Environment snapshot version: {environment_version}")
            print(f"Environment store: {environment_store_path}")
            print()
            _print_snapshot_summary(environment_manifest, include_file_type_breakdown=False)
        print(f"\nSnapshot version: {version}")
    
    # Run validation if requested
    if args.validate:
        # Initialize tag tracker if requested
        tag_tracker = None
        if getattr(args, 'track_tags', None):
            from .tag_tracker import TagTracker
            tag_depth = getattr(args, 'tag_depth', 1)
            tag_tracker = TagTracker(name_depth=tag_depth)
            if not args.quiet:
                print(f"Tag tracking enabled (depth={tag_depth}), output: {args.track_tags}")
        validation_failed = False

        if environment_store is not None and environment_version is not None and args.environment is not None:
            try:
                environment_result = _run_validation_pass(
                    environment_store,
                    environment_version,
                    args.environment,
                    quiet=args.quiet,
                    label='Environment',
                    max_errors=10,
                    tag_tracker=None,
                )
                validation_failed = validation_failed or (not environment_result['valid'])
            except Exception as e:
                validation_failed = True
                log_exception(f"Environment validation failed with exception: {e}")
                if not args.quiet:
                    print(f"Environment validation error: {e}", file=sys.stderr)

        try:
            result = _run_validation_pass(
                store,
                version,
                validate_world_source,
                quiet=args.quiet,
                label='World',
                max_errors=10,
                tag_tracker=tag_tracker,
            )
        except Exception as e:
            log_exception(f"World validation failed with exception: {e}")
            if not args.quiet:
                print(f"World validation error: {e}", file=sys.stderr)
                print(f"See log file: {get_log_file()}", file=sys.stderr)
            store.close()
            if environment_store is not None:
                environment_store.close()
            _cleanup_temp_path(staged_world_bundle)
            return 1
        
        # Write tag tracking report if enabled
        if tag_tracker and args.track_tags:
            tag_tracker.write_report(args.track_tags)
            if not args.quiet:
                print(f"Tag tracking report written to: {args.track_tags}")

        if not args.quiet:
            print(f"  Log file: {get_log_file()}")

        if validation_failed or not result['valid']:
            store.close()
            if environment_store is not None:
                environment_store.close()
            _cleanup_temp_path(staged_world_bundle)
            return 1
    
    log_command_end("backup", True, version=version)
    store.close()
    if environment_store is not None:
        environment_store.close()
    _cleanup_temp_path(staged_world_bundle)
    return 0


def cmd_mod_backup(args):
    """
    Backup invoked by Minecraft mod.
    
    Exit codes for mod:
    - 0: Success, backup and validation passed
    - 1: Backup failed (pre-validation error)
    - 2: Backup succeeded but validation failed (notify file written)
    - Other: System error
    
    If validation fails and --notify-failure-path is provided, writes JSON
    failure details to that file for the mod to display to players.
    """
    args.world_path = args.world_path.resolve()
    args.additional_world_path = [path.resolve() for path in getattr(args, 'additional_world_path', [])]
    args.store_path = args.store_path.resolve()
    if args.restore_path is not None:
        args.restore_path = args.restore_path.resolve()
    if args.environment_path is not None:
        args.environment_path = args.environment_path.resolve()
    if args.environment_store_path is not None:
        args.environment_store_path = args.environment_store_path.resolve()
    if args.environment_restore_path is not None:
        args.environment_restore_path = args.environment_restore_path.resolve()
    if args.project_root is not None:
        args.project_root = args.project_root.resolve()
    if args.progress_file is not None:
        args.progress_file = args.progress_file.resolve()
    
    try:
        world_roots = _normalize_world_roots([args.world_path] + args.additional_world_path)
    except ValueError as e:
        log_error(str(e))
        if args.verbose:
            print(f"[mod-backup] ERROR: {e}", file=sys.stderr)
        return 1

    staged_world_bundle = None
    existing_bundle_root_names: list[str] = []
    if args.restore_path is not None and _is_multi_root_bundle_root(args.restore_path, primary_root_name=args.world_path.name):
        backup_source = args.restore_path
        validate_source = args.restore_path
        existing_bundle_root_names = _bundle_root_child_names(args.restore_path)
    elif len(world_roots) > 1:
        if args.restore_path is not None:
            message = 'Multi-root mod backups with --restore-path require the restore path to already contain the bundled world roots.'
            log_error(message)
            if args.verbose:
                print(f"[mod-backup] ERROR: {message}", file=sys.stderr)
            return 1
        staged_world_bundle = _stage_multi_root_world_bundle(
            world_roots=world_roots,
            store_path=args.store_path,
            world_policy_file=args.policy_file,
            verbose=args.verbose,
        )
        backup_source = staged_world_bundle
        validate_source = staged_world_bundle
    else:
        # Use restore-path if provided (temp world copy), otherwise original world
        backup_source = args.restore_path if args.restore_path else args.world_path
        validate_source = backup_source

    effective_world_root_names = existing_bundle_root_names or [_world_root_name(root) for root in world_roots]
    environment_world_roots = world_roots
    if len(existing_bundle_root_names) > 1:
        environment_world_roots = _normalize_world_roots([args.world_path.parent / root_name for root_name in effective_world_root_names])
    temp_copy_root = None
    environment_store = None
    environment_store_path = None
    environment_version = None
    environment_backup_source = None
    environment_cleanup_root = None
    progress_reporter = _ModProgressReporter(args.progress_file) if args.progress_file is not None else None
    if args.restore_path:
        temp_parent = args.restore_path.parent
        if temp_parent.name.startswith('dragonbackup_') and temp_parent.parent.name == '.temp-copies':
            temp_copy_root = temp_parent
        else:
            temp_copy_root = args.restore_path
    orphan_manifest_path = _resolve_orphan_manifest_path(temp_copy_root, args.store_path)
    runtime_metadata = _build_mod_runtime_metadata(args)
    
    store = BackupStoreV2(args.store_path, store_uncompressed=False)
    world_policy = None if (staged_world_bundle is not None or existing_bundle_root_names) else _build_world_scan_policy(
        world_path=backup_source,
        world_store_path=args.store_path,
        world_policy_file=args.policy_file,
    )
    world_scan_result = scan_snapshot_files(
        backup_source,
        classify_regions=True,
        policy=world_policy,
    )
    
    # Set up logging
    setup_logging(args.store_path, "mod-backup")
    log_command_start("mod-backup", 
                      world_path=str(args.world_path),
                      world_roots=effective_world_root_names,
                      backup_source=str(backup_source),
                      store=str(args.store_path))

    if orphan_manifest_path is not None and temp_copy_root is not None:
        _sweep_orphaned_artifacts(
            orphan_manifest_path,
            temp_base_dir=temp_copy_root.parent,
            store_paths=[args.store_path],
            active_temp_roots={temp_copy_root},
        )
        _update_temp_copy_orphan_entry(
            orphan_manifest_path,
            temp_copy_root,
            status='in-progress',
            reason='Backup started',
            world_name=args.world_name or args.world_path.name,
            store_path=args.store_path,
        )

    if args.environment_path is not None:
        environment_store_path = (
            args.environment_store_path.resolve()
            if args.environment_store_path is not None
            else _default_environment_store_path(args.store_path, args.environment_path, args.environment_name)
        )
        if environment_store_path == args.store_path:
            log_error("Environment store must be separate from world store")
            store.close()
            _cleanup_temp_path(staged_world_bundle)
            return 1
        environment_policy = _build_environment_scan_policy(
            environment_path=args.environment_path,
            environment_store_path=environment_store_path,
            world_path=args.world_path,
            world_store_path=args.store_path,
            world_paths=[*environment_world_roots, *(path.resolve() for path in getattr(args, "exclude_path", None) or [])],
            environment_policy_file=args.environment_policy_file,
        )
        environment_backup_source = args.environment_restore_path if args.environment_restore_path else args.environment_path

        if orphan_manifest_path is not None:
            _sweep_orphaned_artifacts(
                orphan_manifest_path,
                temp_base_dir=temp_copy_root.parent if temp_copy_root is not None else None,
                store_paths=[args.store_path, environment_store_path],
                active_temp_roots={temp_copy_root} if temp_copy_root is not None else set(),
            )

        if args.environment_restore_path is None and temp_copy_root is not None:
            environment_backup_source, environment_cleanup_root = _prepare_environment_copy(
                environment_path=args.environment_path,
                environment_store_path=environment_store_path,
                world_path=args.world_path,
                world_store_path=args.store_path,
                environment_policy=environment_policy,
                temp_parent=temp_copy_root,
                environment_name=args.environment_name or args.environment_path.name,
                verbose=args.verbose,
            )
            _update_temp_copy_orphan_entry(
                orphan_manifest_path,
                temp_copy_root,
                status='in-progress',
                world_name=args.world_name or args.world_path.name,
                store_path=args.store_path,
                environment_store_path=environment_store_path,
                temp_environment_copy_path=environment_cleanup_root,
            )

        environment_scan_result = scan_snapshot_files(
            environment_backup_source,
            classify_regions=False,
            policy=environment_policy,
        )

        environment_store = BackupStoreV2(environment_store_path, store_uncompressed=False)
        environment_warnings = _build_backup_space_warnings(
            environment_backup_source,
            environment_store_path,
            include_temp_copy=False,
            first_backup=len(environment_store.list_snapshot_versions()) == 0,
            estimated_source_size=_estimate_snapshot_source_size(environment_backup_source, environment_policy),
        )
        _emit_backup_space_warnings(environment_warnings, quiet=not args.verbose)

        if progress_reporter is not None:
            progress_reporter.set_phase('backup')
            progress_reporter.add_backup_totals(
                non_region_total=len(world_scan_result['other_files']) + len(environment_scan_result['other_files']),
                region_total=len(world_scan_result['region_files']),
            )

        try:
            environment_metadata = {
                'environment_root': str(args.environment_path),
                'environment_store': str(environment_store_path),
                'linked_world_store': str(args.store_path),
                'linked_world_root': str(args.world_path),
                'linked_environment_name': args.environment_name or args.environment_path.name,
                'policy_files': [str(path) for path in environment_policy.policy_files],
                'policy_patterns': list(environment_policy.patterns),
            }
            if len(effective_world_root_names) > 1:
                environment_metadata['linked_world_roots'] = [str(root) for root in environment_world_roots]
                environment_metadata['world_root_names'] = list(effective_world_root_names)
                environment_metadata['primary_world_root_name'] = args.world_path.name
            environment_metadata.update(runtime_metadata)

            environment_version = create_snapshot_v2(
                environment_backup_source,
                environment_store,
                name=args.name,
                world_name=args.environment_name or args.environment_path.name,
                enable_diffs=True,
                diff_chain_mode=args.diff_chain,
                diff_threshold=args.diff_threshold,
                verbose=False,
                snapshot_kind='environment',
                scan_policy=environment_policy,
                metadata=environment_metadata,
                scan_result=environment_scan_result,
                on_other_file_processed=progress_reporter.advance_backup_non_region if progress_reporter is not None else None,
            )
            environment_manifest = load_snapshot_v2(environment_store, environment_version)
            _log_snapshot_summary(environment_manifest, prefix='Environment ')
            if progress_reporter is not None and args.validate:
                environment_counts = _snapshot_file_counts(environment_manifest)
                progress_reporter.add_validation_totals(
                    non_region_total=int(environment_counts['other_file_count']),
                    region_total=int(environment_counts['region_file_count']),
                )
            if args.verbose:
                print(f"[mod-backup] Environment snapshot version: {environment_version}", file=sys.stderr)
                print(f"[mod-backup] Environment store: {environment_store_path}", file=sys.stderr)
                print(f"[mod-backup] {build_snapshot_created_label(environment_manifest)}: version {environment_version}", file=sys.stderr)
                for line in build_snapshot_stats_lines(environment_manifest, include_file_type_breakdown=False):
                    print(f"[mod-backup]{line}", file=sys.stderr)
        except Exception as e:
            log_exception(f"Environment backup failed: {e}")
            _update_temp_copy_orphan_entry(
                orphan_manifest_path,
                temp_copy_root,
                status='orphaned',
                reason=f'environment backup failed: {e}',
                world_name=args.world_name or args.world_path.name,
                store_path=args.store_path,
                environment_store_path=environment_store_path,
                temp_environment_copy_path=environment_cleanup_root,
            )
            try:
                _write_mod_notification(
                    args.notify_failure_path,
                    {
                        'status': 'backup_failed',
                        'timestamp': datetime.now(timezone.utc).isoformat(),
                        'reason': f'environment backup failed: {e}',
                        'store_path': str(args.store_path),
                        'environment_store_path': str(environment_store_path) if environment_store_path is not None else None,
                        'temp_copy_path': str(temp_copy_root) if temp_copy_root else None,
                        'temp_environment_copy_path': str(environment_cleanup_root) if environment_cleanup_root else None,
                    },
                    verbose=args.verbose,
                )
            except Exception as notify_error:
                log_exception(f"Failed to write environment backup failure notification: {notify_error}")
            if args.verbose:
                print(f"[mod-backup] ERROR: Environment backup failed: {e}", file=sys.stderr)
            store.close()
            if environment_store is not None:
                environment_store.close()
            _cleanup_temp_path(staged_world_bundle)
            return 1

    elif progress_reporter is not None:
        progress_reporter.set_phase('backup')
        progress_reporter.add_backup_totals(
            non_region_total=len(world_scan_result['other_files']),
            region_total=len(world_scan_result['region_files']),
        )

    warning_messages = _build_backup_space_warnings(
        backup_source,
        args.store_path,
        include_temp_copy=False,
        first_backup=len(store.list_snapshot_versions()) == 0,
        estimated_source_size=_estimate_directory_size(backup_source) if world_policy is None else _estimate_snapshot_source_size(backup_source, world_policy),
    )
    _emit_backup_space_warnings(warning_messages, quiet=not args.verbose)
    
    try:
        # Create backup from the provided source (original or temp copy)
        world_metadata = {
            'linked_environment_snapshot_version': environment_version,
            'linked_environment_store': str(environment_store_path) if environment_store_path is not None else None,
            'linked_environment_root': str(args.environment_path) if args.environment_path is not None else None,
            'linked_environment_name': args.environment_name or (args.environment_path.name if args.environment_path is not None else None),
            'policy_files': [str(path) for path in world_policy.policy_files] if world_policy is not None else [],
            'policy_patterns': list(world_policy.patterns) if world_policy is not None else [],
            'world_root': str(args.world_path),
        }
        if len(effective_world_root_names) > 1:
            world_metadata['world_root_names'] = list(effective_world_root_names)
            world_metadata['primary_world_root_name'] = args.world_path.name
        world_metadata.update(runtime_metadata)

        version = create_snapshot_v2(
            backup_source,
            store,
            name=args.name,
            world_name=args.world_name,
            metadata=world_metadata,
            enable_diffs=True,
            diff_chain_mode=args.diff_chain,
            diff_threshold=args.diff_threshold,
            verbose=args.verbose,
            scan_policy=world_policy,
            scan_result=world_scan_result,
            on_region_processed=progress_reporter.advance_backup_region if progress_reporter is not None else None,
            on_other_file_processed=progress_reporter.advance_backup_non_region if progress_reporter is not None else None,
            minecraft_info_path=args.world_path,
        )
        manifest = load_snapshot_v2(store, version)
        if progress_reporter is not None and args.validate:
            world_counts = _snapshot_file_counts(manifest)
            progress_reporter.add_validation_totals(
                non_region_total=int(world_counts['other_file_count']),
                region_total=int(world_counts['region_file_count']),
            )
        _update_temp_copy_orphan_entry(
            orphan_manifest_path,
            temp_copy_root,
            status='in-progress',
            world_name=args.world_name or args.world_path.name,
            store_path=args.store_path,
            environment_store_path=environment_store_path,
            snapshot_version=version,
            environment_snapshot_version=environment_version,
            temp_environment_copy_path=environment_cleanup_root,
        )
        for line in build_snapshot_stats_lines(manifest):
            log_info(line.strip())
        log_info(f"Snapshot version {version} created successfully")
        
        if args.verbose:
            print(f"[mod-backup] Snapshot version {version} created", file=sys.stderr)

        if environment_store is not None and environment_version is not None:
            environment_updates = {
                'linked_world_snapshot_version': version,
                'linked_world_name': args.world_name,
            }
            if len(effective_world_root_names) > 1:
                environment_updates['world_root_names'] = list(effective_world_root_names)
                environment_updates['primary_world_root_name'] = args.world_path.name
            _update_snapshot_metadata(
                environment_store,
                environment_version,
                environment_updates,
            )
        
    except Exception as e:
        log_exception(f"Backup failed: {e}")
        _update_temp_copy_orphan_entry(
            orphan_manifest_path,
            temp_copy_root,
            status='orphaned',
            reason=str(e),
            world_name=args.world_name or args.world_path.name,
            store_path=args.store_path,
            environment_store_path=environment_store_path,
            environment_snapshot_version=environment_version,
            temp_environment_copy_path=environment_cleanup_root,
        )
        try:
            _write_mod_notification(
                args.notify_failure_path,
                {
                    'status': 'backup_failed',
                    'timestamp': datetime.now(timezone.utc).isoformat(),
                    'reason': str(e),
                    'store_path': str(args.store_path),
                    'environment_store_path': str(environment_store_path) if environment_store_path is not None else None,
                },
                verbose=args.verbose,
            )
        except Exception as notify_error:
            log_exception(f"Failed to write backup failure notification: {notify_error}")
        if args.verbose:
            print(f"[mod-backup] ERROR: Backup failed: {e}", file=sys.stderr)
        store.close()
        if environment_store is not None:
            environment_store.close()
        _cleanup_temp_path(staged_world_bundle)
        return 1
    
    # Validation is enabled by default for mod backups
    if args.validate:
        if args.verbose:
            print(f"[mod-backup] Running validation...", file=sys.stderr)

        environment_result = None
        world_result = None
        validation_errors: list[str] = []

        if environment_store is not None and environment_version is not None and environment_backup_source is not None:
            try:
                if progress_reporter is not None:
                    progress_reporter.set_phase('validation')
                environment_result = _run_validation_pass(
                    environment_store,
                    environment_version,
                    environment_backup_source,
                    quiet=not args.verbose,
                    label='Environment',
                    max_errors=100,
                    tag_tracker=None,
                    verbose=args.verbose,
                    on_region_processed=progress_reporter.advance_validation_region if progress_reporter is not None else None,
                    on_other_file_processed=progress_reporter.advance_validation_non_region if progress_reporter is not None else None,
                )
                if not environment_result['valid']:
                    validation_errors.append('environment validation failed')
            except Exception as e:
                validation_errors.append(f'environment validation error: {e}')
                log_exception(f"Environment validation error: {e}")

        try:
            if progress_reporter is not None:
                progress_reporter.set_phase('validation')
            world_result = _run_validation_pass(
                store,
                version,
                validate_source,
                quiet=not args.verbose,
                label='World',
                max_errors=100,
                tag_tracker=None,
                verbose=args.verbose,
                on_region_processed=progress_reporter.advance_validation_region if progress_reporter is not None else None,
                on_other_file_processed=progress_reporter.advance_validation_non_region if progress_reporter is not None else None,
            )
            if not world_result['valid']:
                validation_errors.append('world validation failed')
        except Exception as e:
            validation_errors.append(f'world validation error: {e}')
            log_exception(f"Validation error: {e}")

        if validation_errors:
            # Validation failed - write notify file and return exit code 2
            log_error(f"Validation failed for snapshot {version}")
            _update_temp_copy_orphan_entry(
                orphan_manifest_path,
                temp_copy_root,
                status='orphaned',
                reason='; '.join(validation_errors),
                world_name=args.world_name or args.world_path.name,
                store_path=args.store_path,
                environment_store_path=environment_store_path,
                snapshot_version=version,
                environment_snapshot_version=environment_version,
                temp_environment_copy_path=environment_cleanup_root,
            )
            
            if args.notify_failure_path:
                notify_data = {
                    "status": "validation_failed",
                    "timestamp": datetime.now(timezone.utc).isoformat(),
                    "reason": "; ".join(validation_errors),
                    "chunks_valid": world_result['chunks_valid'] if world_result else 0,
                    "chunks_total": world_result['chunks_total'] if world_result else 0,
                    "chunks_removed": world_result.get('chunks_removed', 0) if world_result else 0,
                    "chunks_invalid": world_result.get('chunks_invalid', 0) if world_result else 0,
                    "files_valid": world_result['files_valid'] if world_result else 0,
                    "files_total": world_result['files_total'] if world_result else 0,
                    "environment_files_valid": environment_result['files_valid'] if environment_result else None,
                    "environment_files_total": environment_result['files_total'] if environment_result else None,
                    "store_path": str(args.store_path),
                    "environment_store_path": str(environment_store_path) if environment_store_path is not None else None,
                    "latest_snapshot_version": version,
                    "latest_environment_snapshot_version": environment_version,
                    "temp_copy_path": str(temp_copy_root) if temp_copy_root else None,
                    "temp_environment_copy_path": str(environment_cleanup_root) if environment_cleanup_root else None,
                    "keep_for_troubleshooting": True,
                    "next_steps": "Administrator should investigate the backup copy and compare against live world data."
                }
                
                try:
                    _write_mod_notification(args.notify_failure_path, notify_data, verbose=args.verbose)
                except Exception as e:
                    log_exception(f"Failed to write notify file: {e}")
                    if args.verbose:
                        print(f"[mod-backup] ERROR: Failed to write notify file: {e}", file=sys.stderr)
            
            store.close()
            if environment_store is not None:
                environment_store.close()
            _cleanup_temp_path(staged_world_bundle)
            return 2  # Validation failure exit code
        
        if args.verbose:
            print(f"[mod-backup] Validation PASSED", file=sys.stderr)

    if progress_reporter is not None:
        progress_reporter.flush(force=True)

    source_size = _estimate_directory_size(backup_source) if world_policy is None else _estimate_snapshot_source_size(backup_source, world_policy)
    snapshot_added_size = _snapshot_total_new_size(manifest)
    store_total_size = _store_total_size(store)
    environment_source_size = _estimate_snapshot_source_size(environment_backup_source, environment_policy) if environment_backup_source is not None else None
    environment_snapshot_added_size = _snapshot_total_new_size(environment_manifest) if environment_store is not None and environment_version is not None else None
    environment_store_total_size = _store_total_size(environment_store) if environment_store is not None else None
    
    # Clean up temp copy if backup succeeded
    cleanup_target = temp_copy_root if temp_copy_root is not None else args.restore_path
    if cleanup_target and cleanup_target.exists():
        try:
            if args.verbose:
                print(f"[mod-backup] Cleaning up temp world copy: {cleanup_target}", file=sys.stderr)
            _remove_path_with_retries(cleanup_target)
            log_info(f"Cleaned up temp world copy: {cleanup_target}")
            _remove_orphan_entry(orphan_manifest_path, category=_ORPHAN_CATEGORY_TEMPCOPY, artifact_path=cleanup_target)
        except Exception as e:
            log_warning(f"Failed to clean up temp copy {cleanup_target}: {e}")
            _update_temp_copy_orphan_entry(
                orphan_manifest_path,
                cleanup_target,
                status='orphaned',
                reason=f'cleanup failed: {e}',
                world_name=args.world_name or args.world_path.name,
                store_path=args.store_path,
                environment_store_path=environment_store_path,
                snapshot_version=version,
                environment_snapshot_version=environment_version,
                temp_environment_copy_path=environment_cleanup_root,
            )
            if args.verbose:
                print(f"[mod-backup] WARNING: Failed to clean up temp copy: {e}", file=sys.stderr)
    
    log_command_end("mod-backup", True, version=version)

    try:
        _write_mod_notification(
            args.notify_failure_path,
            {
                'status': 'success',
                'timestamp': datetime.now(timezone.utc).isoformat(),
                'latest_snapshot_version': version,
                'latest_environment_snapshot_version': environment_version,
                'world_name': args.world_name or args.world_path.name,
                'source_path': str(backup_source),
                'source_size': source_size,
                'snapshot_added_size': snapshot_added_size,
                'store_path': str(args.store_path),
                'store_total_size': store_total_size,
                'environment_store_path': str(environment_store_path) if environment_store_path is not None else None,
                'environment_source_size': environment_source_size,
                'environment_snapshot_added_size': environment_snapshot_added_size,
                'environment_store_total_size': environment_store_total_size,
            },
            verbose=args.verbose,
        )
    except Exception as e:
        log_exception(f"Failed to write success notification: {e}")

    store.close()
    if environment_store is not None:
        environment_store.close()
    _cleanup_temp_path(staged_world_bundle)
    
    if args.verbose:
        print(f"[mod-backup] Backup and validation completed successfully", file=sys.stderr)
    
    return 0


def cmd_mod_backup_environment(args):
    """Create an environment-only snapshot for mod integration."""
    args.environment_path = args.environment_path.resolve()
    args.store_path = args.store_path.resolve()
    if args.environment_restore_path is not None:
        args.environment_restore_path = args.environment_restore_path.resolve()
    if args.project_root is not None:
        args.project_root = args.project_root.resolve()

    environment_store_path = args.store_path
    environment_store = BackupStoreV2(environment_store_path, store_uncompressed=False)
    environment_backup_source = args.environment_restore_path if args.environment_restore_path else args.environment_path
    environment_cleanup_root = None
    runtime_metadata = _build_mod_runtime_metadata(args)

    setup_logging(environment_store_path, 'mod-backup-environment')
    log_command_start(
        'mod-backup-environment',
        environment_path=str(args.environment_path),
        backup_source=str(environment_backup_source),
        store=str(environment_store_path),
    )

    try:
        environment_policy = _build_environment_only_scan_policy(
            environment_path=args.environment_path,
            environment_store_path=environment_store_path,
            environment_policy_file=args.environment_policy_file,
            exclude_paths=[path.resolve() for path in args.exclude_path],
        )

        if args.environment_restore_path is None:
            temp_parent = environment_store_path / '.temp-environment-copies' / (
                f"dragonbackup_env_{int(time.time())}_{os.getpid()}"
            )
            temp_parent.mkdir(parents=True, exist_ok=True)
            environment_backup_source, environment_cleanup_root = _prepare_environment_copy(
                environment_path=args.environment_path,
                environment_store_path=environment_store_path,
                world_path=args.environment_path,
                world_store_path=environment_store_path,
                environment_policy=environment_policy,
                temp_parent=temp_parent,
                environment_name=args.environment_name or args.environment_path.name,
                verbose=args.verbose,
            )

        warning_messages = _build_backup_space_warnings(
            environment_backup_source,
            environment_store_path,
            include_temp_copy=False,
            first_backup=len(environment_store.list_snapshot_versions()) == 0,
            estimated_source_size=_estimate_snapshot_source_size(environment_backup_source, environment_policy),
        )
        _emit_backup_space_warnings(warning_messages, quiet=not args.verbose)

        metadata = {
            'environment_root': str(args.environment_path),
            'environment_store': str(environment_store_path),
            'linked_environment_name': args.environment_name or args.environment_path.name,
            'policy_files': [str(path) for path in environment_policy.policy_files],
            'policy_patterns': list(environment_policy.patterns),
        }
        metadata.update(runtime_metadata)

        version = create_snapshot_v2(
            environment_backup_source,
            environment_store,
            name=args.name,
            world_name=args.environment_name or args.environment_path.name,
            enable_diffs=True,
            diff_chain_mode=args.diff_chain,
            diff_threshold=args.diff_threshold,
            verbose=False,
            snapshot_kind='environment',
            scan_policy=environment_policy,
            metadata=metadata,
        )
        manifest = load_snapshot_v2(environment_store, version)
        _log_snapshot_summary(manifest, prefix='Environment ')

        if args.validate:
            result = _run_validation_pass(
                environment_store,
                version,
                environment_backup_source,
                quiet=not args.verbose,
                label='Environment',
                max_errors=100,
                tag_tracker=None,
                verbose=args.verbose,
            )
            if not result['valid']:
                reason = 'environment validation failed'
                _write_mod_notification(
                    args.notify_failure_path,
                    {
                        'status': 'validation_failed',
                        'timestamp': datetime.now(timezone.utc).isoformat(),
                        'reason': reason,
                        'environment_files_valid': result['files_valid'],
                        'environment_files_total': result['files_total'],
                        'environment_store_path': str(environment_store_path),
                        'latest_environment_snapshot_version': version,
                        'keep_for_troubleshooting': True,
                    },
                    verbose=args.verbose,
                )
                environment_store.close()
                if environment_cleanup_root is not None and environment_cleanup_root.exists():
                    shutil.rmtree(environment_cleanup_root, ignore_errors=True)
                return 2

        source_size = _estimate_snapshot_source_size(environment_backup_source, environment_policy)
        snapshot_added_size = _snapshot_total_new_size(manifest)
        store_total_size = _store_total_size(environment_store)

        _write_mod_notification(
            args.notify_failure_path,
            {
                'status': 'success',
                'timestamp': datetime.now(timezone.utc).isoformat(),
                'latest_environment_snapshot_version': version,
                'environment_name': args.environment_name or args.environment_path.name,
                'environment_source_path': str(environment_backup_source),
                'environment_source_size': source_size,
                'environment_snapshot_added_size': snapshot_added_size,
                'environment_store_path': str(environment_store_path),
                'environment_store_total_size': store_total_size,
            },
            verbose=args.verbose,
        )
        log_command_end('mod-backup-environment', True, version=version)
    except Exception as e:
        log_exception(f"Environment-only backup failed: {e}")
        _write_mod_notification(
            args.notify_failure_path,
            {
                'status': 'backup_failed',
                'timestamp': datetime.now(timezone.utc).isoformat(),
                'reason': str(e),
                'environment_store_path': str(environment_store_path),
            },
            verbose=args.verbose,
        )
        environment_store.close()
        if environment_cleanup_root is not None and environment_cleanup_root.exists():
            shutil.rmtree(environment_cleanup_root, ignore_errors=True)
        return 1

    environment_store.close()
    if environment_cleanup_root is not None and environment_cleanup_root.exists():
        shutil.rmtree(environment_cleanup_root, ignore_errors=True)
    return 0


def cmd_snapshot_counts(args):
    store = BackupStoreV2(args.store)

    try:
        version = int(args.snapshot)
    except ValueError:
        print(f"Error: Requires integer version number, got: {args.snapshot}", file=sys.stderr)
        store.close()
        return 1

    try:
        manifest = load_snapshot_v2(store, version, include_payload=False)
    finally:
        store.close()

    counts = _snapshot_file_counts(manifest)
    if args.json:
        print(json.dumps(counts, indent=2))
    else:
        print(
            f"Snapshot counts: {counts['region_file_count']} region files, "
            f"{counts['other_file_count']} other files ({counts['snapshot_kind']})"
        )
    return 0


def cmd_restore(args):
    """Restore a world from a snapshot."""
    store = BackupStoreV2(args.store)
    progress_file = getattr(args, 'progress_file', None)
    progress_reporter = _ModProgressReporter(progress_file.resolve()) if progress_file is not None else None
    
    # Set up logging
    setup_logging(args.store, "restore")
    log_command_start("restore", snapshot=args.snapshot, output=str(args.output), store=str(args.store))
    
    try:
        version = int(args.snapshot)
    except ValueError:
        log_error(f"Invalid version number: {args.snapshot}")
        print(f"Error: Requires integer version number, got: {args.snapshot}", file=sys.stderr)
        store.close()
        return 1

    try:
        manifest = load_snapshot_v2(store, version, include_payload=False)
        if progress_reporter is not None:
            counts = _snapshot_file_counts(manifest)
            restore_non_region_total = int(counts['other_file_count'])
            restore_region_total = int(counts['region_file_count'])

            if args.restore_environment and manifest.get('snapshot_kind') == 'world':
                linked_environment = _resolve_linked_environment(manifest, args.environment_source)
                if linked_environment is not None:
                    environment_store = BackupStoreV2(linked_environment['store_path'])
                    try:
                        environment_manifest = load_snapshot_v2(environment_store, linked_environment['version'], include_payload=False)
                    finally:
                        environment_store.close()
                    environment_counts = _snapshot_file_counts(environment_manifest)
                    restore_non_region_total += int(environment_counts['other_file_count'])
                    restore_region_total += int(environment_counts['region_file_count'])

            progress_reporter.set_phase('restore')
            progress_reporter.ensure_restore_totals(
                non_region_total=restore_non_region_total,
                region_total=restore_region_total,
            )

        success = restore_snapshot_v2(
            store,
            version,
            args.output,
            regions=args.region,
            verbose=not args.quiet,
            on_region_processed=progress_reporter.advance_restore_region if progress_reporter is not None else None,
            on_other_file_processed=progress_reporter.advance_restore_non_region if progress_reporter is not None else None,
        )
        log_command_end("restore", success, version=version, output=str(args.output))
    except Exception as e:
        log_exception(f"Restore failed: {e}")
        # Errors are shown even with --quiet, which only silences progress.
        print(f"Error: {e}", file=sys.stderr)
        print(f"See log file: {get_log_file()}", file=sys.stderr)
        store.close()
        return 1

    if not args.quiet:
        print(f"Log file: {get_log_file()}")

    if success and args.restore_environment:
        if manifest.get('snapshot_kind') == 'world':
            linked_environment = _resolve_linked_environment(manifest, args.environment_source)
            if linked_environment is None:
                if not args.quiet:
                    print("No linked environment snapshot found for this world snapshot.", file=sys.stderr)
                store.close()
                return 1

            environment_output = args.environment_output
            if environment_output is None:
                environment_name = linked_environment.get('environment_name')
                if not isinstance(environment_name, str) or not environment_name:
                    env_root = linked_environment.get('environment_root')
                    environment_name = env_root.name if isinstance(env_root, Path) else 'environment'
                environment_output = args.output.parent / _sanitize_store_name(environment_name)

            environment_store = BackupStoreV2(linked_environment['store_path'])
            try:
                env_success = restore_snapshot_v2(
                    environment_store,
                    linked_environment['version'],
                    environment_output,
                    verbose=not args.quiet,
                    on_region_processed=progress_reporter.advance_restore_region if progress_reporter is not None else None,
                    on_other_file_processed=progress_reporter.advance_restore_non_region if progress_reporter is not None else None,
                )
            finally:
                environment_store.close()

            if not env_success:
                store.close()
                return 1
    if progress_reporter is not None:
        progress_reporter.set_phase('complete')
        progress_reporter.flush(force=True)
    store.close()
    return 0 if success else 1


def cmd_restore_preserve_ignored(args):
    try:
        source_path = args.source_path.resolve()
        dest_path = args.dest_path.resolve()

        backup_policy = _build_scan_policy(
            root_path=source_path,
            base_patterns=tuple(DEFAULT_WORLD_PATTERNS if args.snapshot_kind == 'world' else DEFAULT_ENVIRONMENT_PATTERNS),
            policy_file=args.backup_policy_file,
            exclude_paths=args.exclude_path,
        )
        restore_policy = _build_restore_preserve_policy(
            root_path=source_path,
            snapshot_kind=args.snapshot_kind,
            policy_file=args.restore_policy_file,
        )
        result = move_restore_preserved_paths(
            source_path,
            dest_path,
            backup_policy=backup_policy,
            restore_policy=restore_policy,
        )

        if args.json:
            print(json.dumps(result, indent=2))
        elif not args.quiet:
            print(
                "Moved {paths_moved} ignored paths into restored tree "
                "({files_moved} files, {directories_moved} directories, {bytes_moved} bytes; "
                "{conflicts_skipped} conflicts skipped).".format(**result)
            )
        return 0
    except Exception as e:
        print(f"Error: {e}", file=sys.stderr)
        return 1


def _wait_for_process_exit(pid: int) -> None:
    if pid <= 0:
        return

    if os.name == 'nt':
        import ctypes

        kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
        synchronize = 0x00100000
        query_information = 0x0400
        wait_object_0 = 0x00000000
        wait_timeout = 0x00000102

        handle = kernel32.OpenProcess(synchronize | query_information, False, pid)
        if not handle:
            return

        try:
            while True:
                wait_result = kernel32.WaitForSingleObject(handle, 500)
                if wait_result == wait_object_0:
                    return
                if wait_result != wait_timeout:
                    raise OSError(f'WaitForSingleObject failed for pid {pid}: {wait_result}')
        finally:
            kernel32.CloseHandle(handle)

    while True:
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return
        except PermissionError:
            pass
        time.sleep(0.5)


def _try_acquire_world_session_lock(lock_path: Path) -> bool:
    if not lock_path.exists():
        return True

    try:
        with lock_path.open('a+b') as handle:
            if os.name == 'nt' and msvcrt is not None:
                handle.seek(0)
                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
                handle.seek(0)
                msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
                return True

            if fcntl is not None:
                fcntl.lockf(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB, 1)
                fcntl.lockf(handle.fileno(), fcntl.LOCK_UN, 1)
                return True
    except OSError:
        return False

    return True


def _wait_for_world_unlock(world_root: Path, timeout_seconds: float = 120.0) -> None:
    session_lock = world_root / 'session.lock'
    deadline = time.monotonic() + max(1.0, timeout_seconds)

    while True:
        if _try_acquire_world_session_lock(session_lock):
            time.sleep(0.5)
            if _try_acquire_world_session_lock(session_lock):
                return

        if time.monotonic() >= deadline:
            raise TimeoutError(f'Timed out waiting for world session lock to release: {world_root}')
        time.sleep(0.25)


def _load_restore_state_for_helper(state_file: Path) -> dict:
    with state_file.open('r', encoding='utf-8') as handle:
        state = json.load(handle)
    if not isinstance(state, dict):
        raise ValueError(f'Restore state file must contain an object: {state_file}')
    return state


def _write_restore_state_for_helper(state_file: Path, state: dict) -> None:
    state_file.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = state_file.with_suffix(state_file.suffix + '.tmp')
    with tmp_path.open('w', encoding='utf-8') as handle:
        json.dump(state, handle, indent=2, sort_keys=True)
        handle.write('\n')
    tmp_path.replace(state_file)


def _require_state_path(state: dict, key: str) -> Path:
    value = state.get(key)
    if not isinstance(value, str) or not value:
        raise ValueError(f'Restore state is missing required path: {key}')
    return Path(value).resolve()


def _preserve_from_state(
    *,
    source_root: Path,
    dest_root: Path,
    snapshot_kind: str,
    backup_policy_file: Path | None,
    restore_policy_file: Path | None,
    exclude_paths: list[Path] | None = None,
) -> dict[str, int]:
    backup_policy = _build_scan_policy(
        root_path=source_root,
        base_patterns=tuple(DEFAULT_WORLD_PATTERNS if snapshot_kind == 'world' else DEFAULT_ENVIRONMENT_PATTERNS),
        policy_file=backup_policy_file,
        exclude_paths=exclude_paths,
    )
    restore_policy = _build_restore_preserve_policy(
        root_path=source_root,
        snapshot_kind=snapshot_kind,
        policy_file=restore_policy_file,
    )
    return move_restore_preserved_paths(
        source_root,
        dest_root,
        backup_policy=backup_policy,
        restore_policy=restore_policy,
    )


def _state_relative_path(root: Path, relative_value: str | None) -> Path | None:
    if not isinstance(relative_value, str) or not relative_value:
        return None
    return (root / Path(relative_value)).resolve()


def _environment_policy_path(root: Path, file_name: str) -> Path:
    return root / 'config' / 'dragonbackup' / file_name


def _setup_restore_helper_logging(state: dict) -> None:
    for key in ('store_path', 'environment_store_path'):
        raw_value = state.get(key)
        if not isinstance(raw_value, str) or not raw_value:
            continue
        try:
            setup_logging(Path(raw_value).resolve(), 'world-restore-helper')
            return
        except Exception:
            continue


def _emit_restore_helper_diagnostic(message: str) -> None:
    print(f"[restore-helper] {message}", file=sys.stderr, flush=True)
    try:
        log_info(message)
    except Exception:
        pass


def _describe_restore_path(path: Path) -> str:
    try:
        if not path.exists():
            return f'{path} [missing]'

        stat = path.stat()
        details = ['dir' if path.is_dir() else 'file']
        details.append(f'mtime={int(stat.st_mtime)}')
        if path.is_dir():
            try:
                child_count = sum(1 for _ in path.iterdir())
                details.append(f'children={child_count}')
            except OSError:
                pass
        else:
            details.append(f'size={stat.st_size}')
        return f"{path} [{' '.join(details)}]"
    except OSError as exc:
        return f'{path} [error={exc}]'


def _world_restore_swap_entries(
    live_world_root: Path,
    restored_world_root: Path,
    rollback_world_root: Path,
) -> list[tuple[Path, Path, Path]]:
    if _is_multi_root_bundle_root(restored_world_root, primary_root_name=live_world_root.name):
        entries: list[tuple[Path, Path, Path]] = []
        live_parent = live_world_root.parent
        rollback_parent = rollback_world_root.parent
        for root_name in _bundle_root_child_names(restored_world_root):
            restored_child = restored_world_root / root_name
            if not restored_child.is_dir():
                continue
            rollback_child = rollback_world_root if root_name == live_world_root.name else rollback_parent / root_name
            entries.append((
                live_parent / root_name,
                restored_child,
                rollback_child,
            ))
        if entries:
            return entries
    return [(live_world_root, restored_world_root, rollback_world_root)]


def _world_preserve_entries_from_rollback(
    live_world_root: Path,
    rollback_world_root: Path,
) -> list[tuple[Path, Path]]:
    entries = [(live_world_root, rollback_world_root)]
    live_parent = live_world_root.parent
    rollback_parent = rollback_world_root.parent
    if rollback_parent == rollback_world_root or not rollback_parent.exists():
        return entries

    for child in sorted(rollback_parent.iterdir()):
        if child == rollback_world_root or not child.is_dir():
            continue
        live_candidate = live_parent / child.name
        if live_candidate.exists():
            entries.append((live_candidate, child))
    return entries


def _apply_world_restore_swap(state: dict) -> dict[str, object]:
    live_world_root = _require_state_path(state, 'live_world_path')
    restored_world_root = _require_state_path(state, 'restored_world_path')
    rollback_world_root = _require_state_path(state, 'rollback_world_path')

    if not restored_world_root.exists():
        raise FileNotFoundError(f'Prepared restored world is missing: {restored_world_root}')
    if not live_world_root.exists():
        raise FileNotFoundError(f'Live world path is missing before deferred swap: {live_world_root}')

    raw_backup_policy = state.get('world_backup_policy_file')
    raw_restore_policy = state.get('world_restore_policy_file')
    backup_policy_file = Path(raw_backup_policy).resolve() if isinstance(raw_backup_policy, str) and raw_backup_policy else None
    restore_policy_file = Path(raw_restore_policy).resolve() if isinstance(raw_restore_policy, str) and raw_restore_policy else None

    world_preserve = {
        'paths_selected': 0,
        'paths_moved': 0,
        'files_moved': 0,
        'directories_moved': 0,
        'bytes_moved': 0,
        'conflicts_skipped': 0,
    }
    for live_root, restored_root, rollback_root in _world_restore_swap_entries(
        live_world_root,
        restored_world_root,
        rollback_world_root,
    ):
        if not restored_root.exists():
            raise FileNotFoundError(f'Prepared restored world is missing: {restored_root}')
        if not live_root.exists():
            raise FileNotFoundError(f'Live world path is missing before deferred swap: {live_root}')

        if rollback_root.exists():
            _remove_path_with_retries(rollback_root)

        _emit_restore_helper_diagnostic(
            'World swap starting: '
            + f'live={_describe_restore_path(live_root)}; '
            + f'restored={_describe_restore_path(restored_root)}; '
            + f'rollback={_describe_restore_path(rollback_root)}'
        )

        rollback_parent = rollback_root.parent
        if rollback_parent is not None:
            rollback_parent.mkdir(parents=True, exist_ok=True)
        _move_with_retries(live_root, rollback_root)
        _move_with_retries(restored_root, live_root)

        _emit_restore_helper_diagnostic(
            'World swap moved into place: '
            + f'live={_describe_restore_path(live_root)}; '
            + f'rollback={_describe_restore_path(rollback_root)}'
        )

        preserve_stats = _preserve_from_state(
            source_root=rollback_root,
            dest_root=live_root,
            snapshot_kind='world',
            backup_policy_file=backup_policy_file if backup_policy_file is not None and backup_policy_file.exists() else None,
            restore_policy_file=restore_policy_file if restore_policy_file is not None and restore_policy_file.exists() else None,
        )
        for key, value in preserve_stats.items():
            world_preserve[key] = int(world_preserve.get(key, 0)) + int(value)

        _emit_restore_helper_diagnostic(
            f'World preserve complete for {live_root.name}: {preserve_stats}'
        )

    return {'world_preserve': world_preserve}


def _apply_environment_restore_swap(state: dict) -> dict[str, object]:
    live_environment_root = _require_state_path(state, 'live_environment_path')
    restored_environment_root = _require_state_path(state, 'restored_environment_path')
    rollback_environment_root = _require_state_path(state, 'rollback_environment_path')
    environment_only_restore = bool(state.get('environment_only_restore'))
    live_world_root = _require_state_path(state, 'live_world_path')
    rollback_world_root = _require_state_path(state, 'rollback_world_path')

    if not restored_environment_root.exists():
        raise FileNotFoundError(f'Prepared restored environment is missing: {restored_environment_root}')
    if not live_environment_root.exists():
        raise FileNotFoundError(f'Live environment path is missing before deferred swap: {live_environment_root}')

    if rollback_environment_root.exists():
        _remove_path_with_retries(rollback_environment_root)

    rollback_environment_root.parent.mkdir(parents=True, exist_ok=True)
    _move_with_retries(live_environment_root, rollback_environment_root)
    _move_with_retries(restored_environment_root, live_environment_root)

    if environment_only_restore:
        world_preserve = {
            'paths_selected': 0,
            'paths_moved': 0,
            'files_moved': 0,
            'directories_moved': 0,
            'bytes_moved': 0,
            'conflicts_skipped': 0,
        }
    else:
        world_preserve = {
            'paths_selected': 0,
            'paths_moved': 0,
            'files_moved': 0,
            'directories_moved': 0,
            'bytes_moved': 0,
            'conflicts_skipped': 0,
        }
        for live_root, rollback_root in _world_preserve_entries_from_rollback(
            live_world_root,
            rollback_world_root,
        ):
            world_policy_file = _environment_policy_path(rollback_root, DEFAULT_BACKUP_POLICY_FILE)
            world_restore_policy_file = _environment_policy_path(rollback_root, DEFAULT_RESTORE_POLICY_FILE)
            preserve_stats = _preserve_from_state(
                source_root=rollback_root,
                dest_root=live_root,
                snapshot_kind='world',
                backup_policy_file=world_policy_file if world_policy_file.exists() else None,
                restore_policy_file=world_restore_policy_file if world_restore_policy_file.exists() else None,
            )
            for key, value in preserve_stats.items():
                world_preserve[key] = int(world_preserve.get(key, 0)) + int(value)

    environment_exclude_paths = []
    for raw_relative in state.get('environment_preserve_exclude_relpaths', []) or []:
        exclude_path = _state_relative_path(rollback_environment_root, raw_relative)
        if exclude_path is not None:
            environment_exclude_paths.append(exclude_path)

    env_policy_file = _environment_policy_path(rollback_environment_root, DEFAULT_ENVIRONMENT_POLICY_FILE)
    env_restore_policy_file = _environment_policy_path(rollback_environment_root, DEFAULT_ENVIRONMENT_RESTORE_POLICY_FILE)
    environment_preserve = _preserve_from_state(
        source_root=rollback_environment_root,
        dest_root=live_environment_root,
        snapshot_kind='environment',
        backup_policy_file=env_policy_file if env_policy_file.exists() else None,
        restore_policy_file=env_restore_policy_file if env_restore_policy_file.exists() else None,
        exclude_paths=environment_exclude_paths,
    )

    return {
        'world_preserve': world_preserve,
        'environment_preserve': environment_preserve,
    }


def cmd_complete_restore_swap(args):
    state_file = args.state_file.resolve()
    try:
        state = _load_restore_state_for_helper(state_file)
        _setup_restore_helper_logging(state)
        _emit_restore_helper_diagnostic(
            f'Helper starting for state {state_file} with status={state.get("status")} wait_pid={args.wait_pid}'
        )

        if args.wait_pid is not None:
            _emit_restore_helper_diagnostic(f'Waiting for process exit: pid={args.wait_pid}')
            _wait_for_process_exit(args.wait_pid)
            _emit_restore_helper_diagnostic(f'Observed process exit: pid={args.wait_pid}')

        status = state.get('status')
        if status in {'swapped', 'swapped_preserve_failed'}:
            # Already completed (for example in-game, before a shutdown hook ran this again).
            _emit_restore_helper_diagnostic(f'Nothing to do: restore state is already {status}')
            if not args.quiet:
                print('The restore swap was already completed.')
            return 0
        if status == 'prepared':
            live_world_path = _require_state_path(state, 'live_world_path')
            _emit_restore_helper_diagnostic(
                f'Waiting for session lock release: {_describe_restore_path(live_world_path)}'
            )
            _wait_for_world_unlock(live_world_path)
            _emit_restore_helper_diagnostic(
                f'Session lock released: {_describe_restore_path(live_world_path)}'
            )

        if status == 'prepared':
            preserve_stats = _apply_world_restore_swap(state)
        elif status in {'prepared_external_swap', 'prepared_environment_swap'}:
            preserve_stats = _apply_environment_restore_swap(state)
        else:
            raise ValueError(f'Restore state is not ready for external completion: {status}')

        state['status'] = 'swapped'
        state['swapped_at'] = _utc_now_iso()
        state['preserve_stats'] = preserve_stats
        _write_restore_state_for_helper(state_file, state)
        _emit_restore_helper_diagnostic(
            f'Helper completed swap with preserve_stats={preserve_stats}'
        )

        if args.json:
            print(json.dumps({'status': 'swapped', 'preserve_stats': preserve_stats}, indent=2))
        elif not args.quiet and status == 'prepared':
            print('Completed deferred world restore swap.')
        elif not args.quiet:
            print('Completed deferred environment restore swap.')
        return 0
    except Exception as e:
        try:
            state = _load_restore_state_for_helper(state_file)
        except Exception:
            state = None
        if isinstance(state, dict):
            if state.get('status') == 'prepared':
                state['status'] = 'swap_failed'
                state['swap_failed_at'] = _utc_now_iso()
                state['swap_failure_reason'] = str(e)
            else:
                state['status'] = 'swapped_preserve_failed'
                state['swapped_at'] = _utc_now_iso()
                state['ignored_preserve_error'] = str(e)
            _write_restore_state_for_helper(state_file, state)
        _emit_restore_helper_diagnostic(f'Helper failed: {e}')
        print(f"Error: {e}", file=sys.stderr)
        return 1


def cmd_restore_chunks(args):
    from .chunk_restore import REFUSED_EXIT_CODE, ChunkRestoreError, ChunkRestoreRefused, resolve_region_dir, restore_chunks_v2

    def corner(text):
        x, z = (int(v) for v in text.split(','))
        return (x >> 4, z >> 4) if args.blocks else (x, z)

    store = BackupStoreV2(args.store)
    try:
        world = args.world.resolve()
        regions = load_snapshot_v2(store, int(args.snapshot)).get('regions', {})
        report = restore_chunks_v2(
            store, int(args.snapshot), world, corner(args.corner1), corner(args.corner2),
            region_dir=resolve_region_dir(regions, world, args.dimension), include_related=not args.no_related,
            force=args.force, dry_run=args.dry_run,
        )
    except ChunkRestoreRefused as e:
        print(f"Error: {e}", file=sys.stderr)
        return REFUSED_EXIT_CODE
    except (ChunkRestoreError, ValueError) as e:
        print(f"Error: {e}", file=sys.stderr)
        return 1
    finally:
        store.close()
    if args.json:
        print(json.dumps(report, indent=2))
    elif not args.quiet:
        action = 'Would restore' if args.dry_run else 'Restored'
        print(f"{action} {report['chunks_restored']} chunks, removed {report['chunks_removed']} "
              f"(not in snapshot), in {len(report['regions_written'])} region files.")
        for warning in report['warnings']:
            print(f"  Warning (forced): {warning}")
        if report['backup_dir']:
            print(f"Original region files saved to {report['backup_dir']}")
    return 0


def cmd_restore_files(args):
    store = BackupStoreV2(args.store)

    setup_logging(args.store, 'restore-files')
    log_command_start('restore-files', snapshot=args.snapshot, output=str(args.output), paths=args.path, store=str(args.store))

    try:
        version = int(args.snapshot)
    except ValueError:
        log_error(f"Invalid version number: {args.snapshot}")
        print(f"Error: Requires integer version number, got: {args.snapshot}", file=sys.stderr)
        store.close()
        return 1

    try:
        success = restore_selected_files_v2(
            store,
            version,
            args.output,
            args.path,
            verbose=not args.quiet,
        )
        log_command_end('restore-files', success, version=version, output=str(args.output))
    except Exception as e:
        log_exception(f"Restore files failed: {e}")
        # Errors are shown even with --quiet, which only silences progress.
        print(f"Error: {e}", file=sys.stderr)
        print(f"See log file: {get_log_file()}", file=sys.stderr)
        store.close()
        return 1

    store.close()
    return 0 if success else 1


def cmd_prune(args):
    if args.scope != 'orphaned':
        print(f"Error: Unsupported prune scope: {args.scope}", file=sys.stderr)
        return 1

    temp_base = args.temp_base.resolve()
    manifest_path = _resolve_orphan_manifest_path(None, args.store.resolve())
    assert manifest_path is not None
    _sweep_orphaned_artifacts(
        manifest_path,
        temp_base_dir=temp_base,
        store_paths=[args.store.resolve()],
        active_temp_roots=set(),
    )

    categories = {_ORPHAN_CATEGORY_TEMPCOPY}
    if args.target == 'all':
        categories.add(_ORPHAN_CATEGORY_SNAPSHOT_TEMP)

    removed, failed, reclaimed_bytes = _prune_orphaned_artifacts(manifest_path, categories=categories)
    if not args.quiet:
        print(
            f"Pruned orphaned artifacts: removed {removed}, failed {failed}, reclaimed about {_format_bytes(reclaimed_bytes)}"
        )
        print(f"Orphan manifest: {manifest_path}")
    return 0 if failed == 0 else 1


def cmd_scan_orphaned_rows(args):
    store = BackupStoreV2(args.store.resolve())
    manifest_path = _resolve_orphan_manifest_path(None, args.store.resolve())
    assert manifest_path is not None
    report_path = _resolve_orphan_report_path(args.store.resolve(), 'sqlite-orphan-rows')

    setup_logging(args.store, 'scan-orphaned-rows')
    log_command_start('scan-orphaned-rows', store=str(args.store), temp_base=str(args.temp_base))

    try:
        report = _scan_orphaned_sqlite_rows(store)
        _record_sqlite_orphan_report(
            manifest_path,
            store_path=args.store.resolve(),
            report_path=report_path,
            report=report,
        )
        summary = report['summary']
        assert isinstance(summary, dict)
        if not args.quiet:
            print(
                "Scanned SQLite rows: "
                f"{summary['chunk_rows']} orphaned chunk rows, {summary['file_rows']} orphaned file rows, "
                f"about {_format_bytes(int(summary['reclaimable_size_bytes']))} reclaimable"
            )
            print(f"Orphan manifest: {manifest_path}")
            if int(summary['row_count']) > 0:
                print(f"Detailed report: {report_path}")
        log_command_end(
            'scan-orphaned-rows',
            True,
            row_count=int(summary['row_count']),
            reclaimable_size_bytes=int(summary['reclaimable_size_bytes']),
        )
    finally:
        store.close()

    return 0


def cmd_advance_tempcopy_queue(args):
    try:
        summary = _advance_tempcopy_queue(
            args.temp_base.resolve(),
            manifest_path=_resolve_orphan_manifest_path(None, args.store.resolve()),
        )
        if args.json:
            print(json.dumps(summary, indent=2))
        elif not args.quiet:
            print(
                "Advanced temp copy queue: deleted {deleted_world} world / {deleted_environment} environment; "
                "queued {queued_world} world / {queued_environment} environment.".format(**summary)
            )
        return 0
    except Exception as e:
        print(f"Error: {e}", file=sys.stderr)
        return 1


def format_size(size_bytes: int) -> str:
    """Format size in human-readable units."""
    if size_bytes < 1024:
        return f"{size_bytes}B"
    elif size_bytes < 1024 * 1024:
        return f"{size_bytes / 1024:.1f}KB"
    else:
        return f"{size_bytes / 1024 / 1024:.2f}MB"


def cmd_list(args):
    """List all snapshots in the store."""
    store = BackupStoreV2(args.store)
    snapshots = list_snapshots_v2(store, verbose=args.verbose)
    store.close()
    
    if args.json:
        print(json.dumps(snapshots, indent=2))
    else:
        if not snapshots:
            print("No snapshots found.")
            return 0
        
        print(f"{'Ver':<5} {'Name':<15} {'Profile':<12} {'Chunks':>7} {'Added':>6} {'Upd':>4} {'Diff':>5}   {'Files':>5} {'Add':>4} {'Upd':>4} {'Diff':>4} {'Size':>10} {'EnvFiles':>8} {'EnvSize':>10}")
        print("-" * 121)
        for s in snapshots:
            name = (s.get('name') or '')[:15]
            profile = s.get('normalize_profile', 'strict')[:12]
            total_size = s.get('total_new_size', 0)
            added = s.get('added_chunks', 0)
            updated = s.get('updated_chunks', 0)
            diff_chunks = s.get('diff_chunks', 0)
            files = s.get('files', 0)
            added_files = s.get('added_files', 0)
            updated_files = s.get('updated_files', 0)
            diff_files = s.get('diff_files', 0)
            environment_files = s.get('environment_files')
            environment_size = s.get('environment_total_new_size')
            env_files_display = '-' if environment_files is None else str(environment_files)
            env_size_display = '-' if environment_size is None else format_size(environment_size)
            print(f"{s['version']:<5} {name:<15} {profile:<12} {s.get('chunks', 0):>7} {added:>6} {updated:>4} {diff_chunks:>5}   {files:>5} {added_files:>4} {updated_files:>4} {diff_files:>4} {format_size(total_size):>10} {env_files_display:>8} {env_size_display:>10}")
        
        total_all = sum(s.get('total_new_size', 0) for s in snapshots)
        print("-" * 121)
        print(f"{'Total':<5} {'':<15} {'':<12} {'':<7} {'':<6} {'':<4} {'':<5}   {'':<5} {'':<4} {'':<4} {'':<4} {format_size(total_all):>10} {'':>8} {'':>10}")
    
    return 0


def cmd_verify(args):
    """Verify snapshot integrity."""
    store = BackupStoreV2(args.store)
    if str(args.snapshot).lower() == 'all':
        versions = store.list_snapshot_versions()
    else:
        try:
            versions = [int(args.snapshot)]
        except ValueError:
            print(f"Error: Requires integer version number or 'all', got: {args.snapshot}", file=sys.stderr)
            store.close()
            return 1
    checked = set()
    results = [verify_snapshot_v2(store, version, verbose=not args.quiet, deep=args.deep, checked=checked)
               for version in versions]
    store.close()
    
    if args.json:
        print(json.dumps(results[0] if len(results) == 1 else results, indent=2))
    
    return 0 if all(result['valid'] for result in results) else 1


def cmd_validate(args):
    """Validate snapshot against original world for semantic equivalence."""
    store = BackupStoreV2(args.store)
    args.extra_world = [path.resolve() for path in getattr(args, 'extra_world', [])]
    
    # Set up logging
    setup_logging(args.store, "validate")
    log_command_start("validate", snapshot=args.snapshot, world=str(args.world), store=str(args.store))
    
    try:
        version = int(args.snapshot)
    except ValueError:
        log_error(f"Invalid version number: {args.snapshot}")
        print(f"Error: V2 requires integer version number, got: {args.snapshot}", file=sys.stderr)
        return 1
    
    original_world = Path(args.world).resolve()
    if not original_world.exists():
        log_error(f"Original source not found: {original_world}")
        print(f"Error: Original source not found: {original_world}", file=sys.stderr)
        return 1

    manifest = load_snapshot_v2(store, version, include_payload=False)
    try:
        validation_world_source, validation_cleanup_root = _resolve_validation_world_source(
            manifest=manifest,
            primary_root=original_world,
            extra_world_roots=args.extra_world,
            store_path=args.store.resolve(),
            quiet=args.quiet,
        )
    except Exception as e:
        log_exception(f"Failed to prepare validation source: {e}")
        print(f"Error: {e}", file=sys.stderr)
        store.close()
        return 1
    
    # Initialize tag tracker if requested
    tag_tracker = None
    if args.track_tags:
        from .tag_tracker import TagTracker
        tag_tracker = TagTracker(name_depth=args.tag_depth)
        if not args.quiet:
            print(f"Tag tracking enabled (depth={args.tag_depth}), output: {args.track_tags}")
    
    validation_failed = False
    environment_result = None

    try:
        result = _run_validation_pass(
            store,
            version,
            validation_world_source,
            quiet=args.quiet,
            label='Environment' if manifest.get('snapshot_kind') == 'environment' else 'World',
            max_errors=args.max_errors,
            tag_tracker=tag_tracker,
        )
    except Exception as e:
        log_exception(f"Validation failed with exception: {e}")
        if not args.quiet:
            print(f"Validation error: {e}", file=sys.stderr)
            print(f"See log file: {get_log_file()}", file=sys.stderr)
        store.close()
        _cleanup_temp_path(validation_cleanup_root)
        return 1

    if manifest.get('snapshot_kind') == 'world' and not args.no_associated_environment:
        linked_environment = _resolve_linked_environment(manifest, args.environment)
        if linked_environment is not None:
            environment_root = linked_environment.get('environment_root')
            if not isinstance(environment_root, Path) or not environment_root.exists():
                if not args.quiet:
                    print("Associated environment path is unavailable. Use --environment to supply it or --no-associated-environment to skip it.", file=sys.stderr)
                validation_failed = True
            else:
                environment_store = BackupStoreV2(linked_environment['store_path'])
                try:
                    environment_result = _run_validation_pass(
                        environment_store,
                        linked_environment['version'],
                        environment_root,
                        quiet=args.quiet,
                        label='Environment',
                        max_errors=args.max_errors,
                        tag_tracker=None,
                    )
                    validation_failed = validation_failed or (not environment_result['valid'])
                finally:
                    environment_store.close()

    store.close()
    _cleanup_temp_path(validation_cleanup_root)
    
    # Write tag tracking report if enabled
    if tag_tracker and args.track_tags:
        tag_tracker.write_report(args.track_tags)
        if not args.quiet:
            print(f"\nTag tracking report written to: {args.track_tags}")
    
    if args.json:
        payload = {
            'primary': result,
            'associated_environment': environment_result,
        }
        print(json.dumps(payload, indent=2))
    else:
        print(f"  Log file: {get_log_file()}")

    return 0 if (result['valid'] and not validation_failed) else 1


def cmd_stats(args):
    """Show store statistics."""
    store = BackupStoreV2(args.store)
    stats = store.stats()
    
    # Calculate manifest sizes
    snapshots = list_snapshots_v2(store)
    total_manifest_size = sum(s.get('manifest_size', 0) for s in snapshots)
    stats['manifests_size'] = total_manifest_size
    stats['logs_size'] = _store_logs_size(args.store)
    store.close()
    
    if args.json:
        print(json.dumps(stats, indent=2))
    else:
        total_size = stats['chunks_size'] + stats.get('files_size', 0) + total_manifest_size + stats['logs_size']
        print(f"Backup Store: {args.store}")
        print(f"  Snapshots: {stats['snapshots']}")
        print(f"  Regions: {stats['regions']}")
        print(f"  Chunk versions: {stats['chunk_versions']} ({format_size(stats['chunks_size'])})")
        print(f"  File versions: {stats['file_versions']} ({format_size(stats['files_size'])})")
        print(f"  Manifests: {format_size(total_manifest_size)}")
        print(f"  Logs: {format_size(stats['logs_size'])}")
        print(f"  Total store size: {format_size(total_size)}")
    
    return 0


def cmd_estimate_size(args):
    source_path = args.source_path.resolve()
    store_path = args.store_path.resolve() if args.store_path is not None else None
    policy_file = args.policy_file.resolve() if args.policy_file is not None else None
    exclude_paths = [path.resolve() for path in args.exclude_path]

    policy = _build_estimate_scan_policy(
        root_path=source_path,
        snapshot_kind=args.snapshot_kind,
        store_path=store_path,
        policy_file=policy_file,
        exclude_paths=exclude_paths,
    )
    print(_estimate_snapshot_source_size(source_path, policy))
    return 0


def cmd_info(args):
    """Show detailed snapshot information."""
    store = BackupStoreV2(args.store)
    try:
        version = int(args.snapshot)
    except ValueError:
        print(f"Error: Requires integer version number, got: {args.snapshot}", file=sys.stderr)
        return 1
    manifest = load_snapshot_v2(store, version, include_payload=args.json)
    store.close()
    
    if args.json:
        print(json.dumps(manifest, indent=2))
    else:
        print(f"Snapshot: version {manifest['version']}")
        print(f"  Name: {manifest.get('name') or '(none)'}")
        print(f"  Kind: {manifest.get('snapshot_kind', 'world')}")
        print(f"  World: {manifest.get('world_name')}")
        print(f"  Minecraft: {manifest.get('minecraft_version')}")
        print(f"  Created: {manifest.get('created_at')}")
        print(f"  Normalize: {manifest.get('normalize_profile', 'strict')}")
        print(f"  Diffs: {'enabled' if manifest.get('enable_diffs') else 'disabled'}")
        print(f"  Regions: {manifest.get('regions_count', len(manifest.get('regions', {})))}")
        print(f"  Other files: {manifest.get('other_files_count', len(manifest.get('other_files', {})))}")
        metadata = manifest.get('metadata') if isinstance(manifest.get('metadata'), dict) else {}
        if metadata.get('linked_environment_snapshot_version') is not None:
            print(f"  Linked environment snapshot: {metadata.get('linked_environment_snapshot_version')}")
            print(f"  Linked environment store: {metadata.get('linked_environment_store')}")
        if metadata.get('linked_world_snapshot_version') is not None:
            print(f"  Linked world snapshot: {metadata.get('linked_world_snapshot_version')}")
            print(f"  Linked world store: {metadata.get('linked_world_store')}")
        world_root_names = _manifest_world_root_names(manifest)
        if len(world_root_names) > 1:
            print(f"  World roots: {', '.join(world_root_names)}")
        for line in build_snapshot_stats_lines(manifest):
            print(line)
    
    return 0


def cmd_recompress_v2(args):
    """Recompress/decompress chunk data in a V2 database."""
    from .store_v2 import (
        BackupStoreV2, decompress_chunk_for_storage, recompress_chunk_from_storage
    )
    
    store = BackupStoreV2(args.store)
    
    # Get count first (lightweight)
    total = store.conn.execute("SELECT COUNT(*) FROM chunks").fetchone()[0]
    
    if not args.quiet:
        mode = "decompressing" if args.decompress else "recompressing"
        print(f"{mode.capitalize()} {total} chunks...", file=sys.stderr)
    
    processed = 0
    skipped = 0
    errors = 0
    old_size = 0
    new_size = 0
    
    # Process in batches to avoid loading entire DB into memory
    BATCH_SIZE = 1000
    offset = 0
    
    while True:
        # Fetch one batch at a time
        cursor = store.conn.execute(
            "SELECT region_id, cx, cz, version, is_diff, data FROM chunks LIMIT ? OFFSET ?",
            (BATCH_SIZE, offset)
        )
        batch = cursor.fetchall()
        
        if not batch:
            break
        
        for region_id, cx, cz, version, is_diff, data in batch:
            try:
                old_size += len(data)
                
                # Skip diffs - they're stored as-is
                if is_diff:
                    new_size += len(data)
                    skipped += 1
                    continue
                
                if args.decompress:
                    # Decompress: convert from region format to raw NBT
                    new_data = decompress_chunk_for_storage(data)
                else:
                    # Recompress: convert from raw NBT back to region format
                    new_data = recompress_chunk_from_storage(data)
                
                new_size += len(new_data)
                
                if new_data != data:
                    store.conn.execute(
                        "UPDATE chunks SET data = ? WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?",
                        (new_data, region_id, cx, cz, version)
                    )
                    processed += 1
                else:
                    skipped += 1
                    
            except Exception as e:
                if not args.quiet:
                    print(f"  Error processing chunk: {e}", file=sys.stderr)
                errors += 1
        
        offset += BATCH_SIZE
        
        # Commit after each batch to avoid large transactions
        store.conn.commit()
        
        # Checkpoint WAL to keep it from growing too large
        # TRUNCATE mode resets WAL to zero size after checkpoint
        store.conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        
        if not args.quiet:
            print(f"  Progress: {min(offset, total)}/{total}", file=sys.stderr)
    
    store.vacuum()
    store.close()
    
    if not args.quiet:
        mode = "Decompression" if args.decompress else "Recompression"
        print(f"\n{mode} complete:", file=sys.stderr)
        print(f"  Processed: {processed}", file=sys.stderr)
        print(f"  Skipped: {skipped}", file=sys.stderr)
        print(f"  Errors: {errors}", file=sys.stderr)
        print(f"  Old total size: {format_size(old_size)}", file=sys.stderr)
        print(f"  New total size: {format_size(new_size)}", file=sys.stderr)
        if old_size > 0:
            ratio = new_size / old_size * 100
            print(f"  Ratio: {ratio:.1f}%", file=sys.stderr)
    
    if args.json:
        print(json.dumps({
            "processed": processed,
            "skipped": skipped,
            "errors": errors,
            "old_size": old_size,
            "new_size": new_size,
        }, indent=2))
    
    return 0 if errors == 0 else 1


def cmd_dump_chunk(args):
    """Dump a chunk's NBT structure as JSON for inspection."""
    from .nbt import parse_nbt
    from .region import RegionFile
    from .store_v2 import BackupStoreV2
    import gzip
    import zlib
    
    def get_type_suffix(obj, show_types):
        """Get type suffix for show_types mode."""
        if not show_types:
            return ""
        if isinstance(obj, dict):
            return " #compound"
        elif isinstance(obj, list):
            return f" #list[{len(obj)}]"
        elif hasattr(obj, 'data'):
            type_name = type(obj).__name__.lower()
            return f" #{type_name}[{len(obj.data)}]"
        elif isinstance(obj, bytes):
            return f" #bytes[{len(obj)}]"
        elif isinstance(obj, str):
            return " #string"
        elif isinstance(obj, bool):
            return " #byte"
        elif isinstance(obj, float):
            return " #double"
        elif isinstance(obj, int):
            if -128 <= obj <= 127:
                return " #byte"
            elif -32768 <= obj <= 32767:
                return " #short"
            elif -2147483648 <= obj <= 2147483647:
                return " #int"
            else:
                return " #long"
        return ""
    
    def nbt_to_json(obj, max_array_len=16, show_types=False):
        """Convert NBT data to JSON-serializable format."""
        suffix = get_type_suffix(obj, show_types)
        
        if isinstance(obj, dict):
            result = {k: nbt_to_json(v, max_array_len, show_types) for k, v in obj.items()}
            if show_types:
                result["__type__"] = "compound"
            return result
        elif isinstance(obj, list):
            if len(obj) > max_array_len:
                items = [nbt_to_json(x, max_array_len, show_types) for x in obj[:max_array_len]] + [f"... ({len(obj)} items total)"]
            else:
                items = [nbt_to_json(x, max_array_len, show_types) for x in obj]
            if show_types:
                return {"__type__": f"list[{len(obj)}]", "items": items}
            return items
        elif hasattr(obj, 'tolist'):  # numpy array
            arr = obj.tolist()
            if len(arr) > max_array_len:
                arr = arr[:max_array_len] + [f"... ({len(arr)} items total)"]
            if show_types:
                return {"__type__": f"array[{len(obj)}]", "data": arr}
            return arr
        elif hasattr(obj, 'data'):  # IntArray, LongArray, etc.
            arr = list(obj.data) if hasattr(obj.data, '__iter__') else [obj.data]
            full_len = len(arr)
            if len(arr) > max_array_len:
                arr = arr[:max_array_len] + [f"... ({full_len} items total)"]
            if show_types:
                return {"__type__": f"{type(obj).__name__}[{full_len}]", "data": arr}
            return arr
        elif isinstance(obj, bytes):
            if len(obj) > max_array_len:
                return f"<bytes: {len(obj)} bytes>"
            if show_types:
                return {"__type__": f"bytes[{len(obj)}]", "data": list(obj)}
            return list(obj)
        elif isinstance(obj, (int, float, str, bool, type(None))):
            if show_types and obj is not None:
                return f"{obj}{suffix}"
            return obj
        else:
            return str(obj)
    
    chunk_data = None
    
    if args.from_store:
        # Load from V2 store (uses global --store path)
        store = BackupStoreV2(args.store)
        region_key = str(args.region)  # Region key as string (e.g., "region/r.0.0.mca")
        chunk_data = store.chunks.get(region_key, args.x, args.z, args.version)
        store.close()
        
        if chunk_data is None:
            print(f"Error: Chunk not found in store at {region_key} ({args.x},{args.z}) version {args.version}", file=sys.stderr)
            return 1
    else:
        # Load from region file
        region_path = Path(args.region)
        if not region_path.exists():
            print(f"Error: Region file not found: {region_path}", file=sys.stderr)
            return 1
        region_file = RegionFile(region_path)
        for x, z, chunk in region_file.iter_chunks():
            if x == args.x and z == args.z:
                chunk_data = chunk.get_raw_blob()
                break
        
        if chunk_data is None:
            print(f"Error: Chunk {args.x},{args.z} not found in region file", file=sys.stderr)
            return 1
    
    # Parse the chunk data
    try:
        # Chunk blob format: 4-byte length + 1-byte compression + compressed data
        if len(chunk_data) >= 5:
            compression_type = chunk_data[4]
            compressed_data = chunk_data[5:]
            
            if compression_type == 1:  # GZip
                raw_nbt = gzip.decompress(compressed_data)
            elif compression_type == 2:  # Zlib
                raw_nbt = zlib.decompress(compressed_data)
            elif compression_type == 3:  # Uncompressed
                raw_nbt = compressed_data
            else:
                print(f"Unknown compression type: {compression_type}", file=sys.stderr)
                return 1
            
            _, nbt = parse_nbt(raw_nbt, compressed=False)
        else:
            _, nbt = parse_nbt(chunk_data)
        
        show_types = getattr(args, 'show_types', False)
        json_data = nbt_to_json(nbt, max_array_len=args.max_array if hasattr(args, 'max_array') else 16, show_types=show_types)
        json_output = json.dumps(json_data, indent=2)
        
        # Write to file or stdout
        if args.output:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            with open(args.output, 'w') as f:
                f.write(json_output)
            print(f"Output written to {args.output}", file=sys.stderr)
        else:
            print(json_output)
        return 0
        
    except Exception as e:
        print(f"Error parsing chunk: {e}", file=sys.stderr)
        return 1


def cmd_migrate(args):
    """Migrate a store from file-based to SQLite format."""
    from .store_sqlite import migrate_to_sqlite
    
    if not args.source.exists():
        print(f"Error: Source store not found: {args.source}", file=sys.stderr)
        return 1
    
    if args.dest.exists() and (args.dest / "store.db").exists():
        print(f"Error: Destination already has a database: {args.dest}", file=sys.stderr)
        return 1
    
    if not args.quiet:
        print(f"Migrating {args.source} to SQLite at {args.dest}...")
    
    try:
        stats = migrate_to_sqlite(args.source, args.dest, verbose=not args.quiet)
        
        if not args.quiet:
            print(f"\nMigration complete:")
            print(f"  Chunks: {stats['chunks']}")
            print(f"  Files: {stats['files']}")
            print(f"  Diffs: {stats['diffs']}")
            print(f"  Snapshots: {stats['snapshots']}")
            
            # Show size comparison
            import os
            source_size = sum(
                os.path.getsize(os.path.join(dirpath, filename))
                for dirpath, _, filenames in os.walk(args.source)
                for filename in filenames
            )
            dest_size = sum(
                os.path.getsize(os.path.join(dirpath, filename))
                for dirpath, _, filenames in os.walk(args.dest)
                for filename in filenames
            )
            print(f"\nStorage comparison:")
            print(f"  Source (file-based): {format_size(source_size)}")
            print(f"  Destination (SQLite): {format_size(dest_size)}")
            print(f"  Savings: {format_size(source_size - dest_size)} ({(1 - dest_size/source_size)*100:.1f}%)")
        
        if args.json:
            print(json.dumps(stats, indent=2))
        
        return 0
    except Exception as e:
        print(f"Error: {e}", file=sys.stderr)
        return 1


def main():
    parser = argparse.ArgumentParser(
        description='Minecraft world backup system with chunk-level deduplication',
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="""
Examples:
  # Create a backup
  python -m dragonbackup backup /path/to/world --store ./backups --name "Before boss fight"

  # List all snapshots
  python -m dragonbackup list --store ./backups

  # Restore a snapshot
  python -m dragonbackup restore 2024-01-15T10-30-00Z /path/to/output --store ./backups

  # Compare two snapshots
  python -m dragonbackup compare snapshot1 snapshot2 --store ./backups

  # Show store statistics
  python -m dragonbackup stats --store ./backups
"""
    )
    
    # Global options
    parser.add_argument('--store', type=Path, default=Path('./dragon_backups'),
                        help='Backup store directory (default: ./dragon_backups)')
    parser.add_argument('--json', action='store_true',
                        help='Output in JSON format')
    parser.add_argument('-q', '--quiet', action='store_true',
                        help='Minimal output')
    
    subparsers = parser.add_subparsers(dest='command', help='Command to run')
    
    # backup command
    p_backup = subparsers.add_parser('backup', help='Create a snapshot of a world')
    p_backup.add_argument('world', type=Path, help='Path to Minecraft world directory')
    p_backup.add_argument('--extra-world', type=Path, action='append', default=[],
                          help='Additional world root to include under its directory name (repeatable)')
    p_backup.add_argument('--name', '-n', help='Human-readable name for the snapshot')
    p_backup.add_argument('--disable-diffs', action='store_true',
                          help='Disable chunk diff storage (store full chunks instead of diffs)')
    p_backup.add_argument('--diff-threshold', type=float, default=0.5,
                          help='Only store diff if diff_size < full_size * threshold (default: 0.5)')
    p_backup.add_argument('--diff-chain', choices=['jump', 'linear'], default='jump',
                          help='Diff chain mode: jump (default) or linear (legacy 1-step)')
    p_backup.add_argument('--store-uncompressed', action='store_true',
                          help='(V2 only) Store chunks without internal compression for better whole-database compression')
    p_backup.add_argument('--exclude', action='append', default=[],
                          help='Gitignore-style exclusion pattern for world backup (repeatable)')
    p_backup.add_argument('--include', action='append', default=[],
                          help='Gitignore-style re-include pattern for world backup (repeatable)')
    p_backup.add_argument('--policy-file', type=Path, default=None,
                          help='Additional gitignore-style policy file for world backup')
    p_backup.add_argument('--environment', type=Path, default=None,
                          help='Environment directory to snapshot alongside the world backup')
    p_backup.add_argument('--no-environment', action='store_true',
                          help='Skip environment backup for this run')
    p_backup.add_argument('--environment-store', type=Path, default=None,
                          help='Environment backup store path (default: sibling _environments/<environment-name>)')
    p_backup.add_argument('--environment-name', type=str, default=None,
                          help='Environment snapshot display/store name (default: environment directory name)')
    p_backup.add_argument('--environment-exclude', action='append', default=[],
                          help='Gitignore-style exclusion pattern for environment backup (repeatable)')
    p_backup.add_argument('--environment-include', action='append', default=[],
                          help='Gitignore-style re-include pattern for environment backup (repeatable)')
    p_backup.add_argument('--environment-policy-file', type=Path, default=None,
                          help='Additional gitignore-style policy file for environment backup')
    p_backup.add_argument('--validate', action='store_true',
                          help='(V2 only) Validate snapshot immediately after creation')
    p_backup.add_argument('--track-tags', type=Path, default=None,
                          help='(V2 only, with --validate) Output file for tag tracking statistics')
    p_backup.add_argument('--tag-depth', type=int, default=1,
                          help='(V2 only, with --validate) Parent tag depth for tag names (default: 1)')
    p_backup.set_defaults(func=cmd_backup)
    
    # mod-backup command (invoked by Fabric mod)
    p_mod_backup = subparsers.add_parser('mod-backup', 
                                          help='Backup invoked by Minecraft mod (for mod integration)')
    p_mod_backup.add_argument('--world-path', type=Path, required=True,
                               help='Path to Minecraft world directory')
    p_mod_backup.add_argument('--additional-world-path', type=Path, action='append', default=[],
                               help='Additional world root to include under its directory name (repeatable)')
    p_mod_backup.add_argument('--exclude-path', type=Path, action='append', default=[],
                               help='Directory to leave out of the environment snapshot (repeatable)')
    p_mod_backup.add_argument('--store-path', type=Path, required=True,
                               help='Path to backup store')
    p_mod_backup.add_argument('--restore-path', type=Path, default=None,
                               help='Path to temp world copy (if provided, backup from this instead of world-path)')
    p_mod_backup.add_argument('--validate', action='store_true', default=True,
                               help='Run validation after backup (default: enabled)')
    p_mod_backup.add_argument('--no-validate', dest='validate', action='store_false',
                               help='Skip validation')
    p_mod_backup.add_argument('--world-name', type=str, default=None,
                               help='Human-readable world name')
    p_mod_backup.add_argument('--name', type=str, default=None,
                               help='Human-readable name for the created snapshot')
    p_mod_backup.add_argument('--notify-failure-path', type=Path, default=None,
                               help='Path to write failure notification JSON on validation failure')
    p_mod_backup.add_argument('--diff-chain', choices=['jump', 'linear'], default='jump',
                               help='Diff chain mode (default: jump)')
    p_mod_backup.add_argument('--diff-threshold', type=float, default=0.5,
                               help='Diff efficiency threshold (default: 0.5)')
    p_mod_backup.add_argument('--environment-path', type=Path, default=None,
                               help='Path to Minecraft environment root for linked environment backups')
    p_mod_backup.add_argument('--environment-store-path', type=Path, default=None,
                               help='Path to environment backup store')
    p_mod_backup.add_argument('--environment-restore-path', type=Path, default=None,
                               help='Path to filtered environment copy for backup input')
    p_mod_backup.add_argument('--environment-name', type=str, default=None,
                               help='Environment display/store name')
    p_mod_backup.add_argument('--policy-file', type=Path, default=None,
                               help='Additional gitignore-style policy file for world backup')
    p_mod_backup.add_argument('--environment-policy-file', type=Path, default=None,
                               help='Additional gitignore-style policy file for environment backup')
    p_mod_backup.add_argument('--project-root', type=Path, default=None,
                               help='Path to the Minecraft-Compression repository used by the mod')
    p_mod_backup.add_argument('--mod-loader', type=str, default=None,
                               help='Loader name for the invoking mod runtime')
    p_mod_backup.add_argument('--mod-version', type=str, default=None,
                               help='Mod version for the invoking mod runtime')
    p_mod_backup.add_argument('--mod-minecraft-version', type=str, default=None,
                               help='Minecraft version for the invoking mod runtime')
    p_mod_backup.add_argument('--progress-file', type=Path, default=None,
                               help='Optional JSON file for reporting backup progress')
    p_mod_backup.add_argument('-v', '--verbose', action='store_true',
                               help='Enable verbose logging')
    p_mod_backup.set_defaults(func=cmd_mod_backup)

    p_mod_backup_environment = subparsers.add_parser(
        'mod-backup-environment',
        help='Environment-only backup invoked by Minecraft mod'
    )
    p_mod_backup_environment.add_argument('--environment-path', type=Path, required=True,
                                          help='Path to Minecraft environment root')
    p_mod_backup_environment.add_argument('--store-path', type=Path, required=True,
                                          help='Path to environment backup store')
    p_mod_backup_environment.add_argument('--environment-restore-path', type=Path, default=None,
                                          help='Path to filtered environment copy for backup input')
    p_mod_backup_environment.add_argument('--validate', action='store_true', default=True,
                                          help='Run validation after backup (default: enabled)')
    p_mod_backup_environment.add_argument('--no-validate', dest='validate', action='store_false',
                                          help='Skip validation')
    p_mod_backup_environment.add_argument('--environment-name', type=str, default=None,
                                          help='Environment display/store name')
    p_mod_backup_environment.add_argument('--name', type=str, default=None,
                                          help='Human-readable name for the created snapshot')
    p_mod_backup_environment.add_argument('--notify-failure-path', type=Path, default=None,
                                          help='Path to write failure notification JSON on validation failure')
    p_mod_backup_environment.add_argument('--diff-chain', choices=['jump', 'linear'], default='jump',
                                          help='Diff chain mode (default: jump)')
    p_mod_backup_environment.add_argument('--diff-threshold', type=float, default=0.5,
                                          help='Diff efficiency threshold (default: 0.5)')
    p_mod_backup_environment.add_argument('--exclude-path', type=Path, action='append', default=[],
                                          help='Directory to leave out, such as the server\'s world folders (repeatable)')
    p_mod_backup_environment.add_argument('--environment-policy-file', type=Path, default=None,
                                          help='Additional gitignore-style policy file for environment backup')
    p_mod_backup_environment.add_argument('--project-root', type=Path, default=None,
                                          help='Path to the Minecraft-Compression repository used by the mod')
    p_mod_backup_environment.add_argument('--mod-loader', type=str, default=None,
                                          help='Loader name for the invoking mod runtime')
    p_mod_backup_environment.add_argument('--mod-version', type=str, default=None,
                                          help='Mod version for the invoking mod runtime')
    p_mod_backup_environment.add_argument('--mod-minecraft-version', type=str, default=None,
                                          help='Minecraft version for the invoking mod runtime')
    p_mod_backup_environment.add_argument('-v', '--verbose', action='store_true',
                                          help='Enable verbose logging')
    p_mod_backup_environment.set_defaults(func=cmd_mod_backup_environment)

    p_estimate_size = subparsers.add_parser('estimate-size', help='Estimate included source size after backup policy filtering')
    p_estimate_size.add_argument('--source-path', type=Path, required=True,
                                 help='Source directory to scan')
    p_estimate_size.add_argument('--snapshot-kind', choices=['world', 'environment'], required=True,
                                 help='Backup source type')
    p_estimate_size.add_argument('--store-path', type=Path, default=None,
                                 help='Store path to exclude from the scan when it resides under the source root')
    p_estimate_size.add_argument('--policy-file', type=Path, default=None,
                                 help='Additional gitignore-style policy file for the scan')
    p_estimate_size.add_argument('--exclude-path', type=Path, action='append', default=[],
                                 help='Additional path to exclude from the scan (can be repeated)')
    p_estimate_size.set_defaults(func=cmd_estimate_size)
    
    # restore command
    p_restore = subparsers.add_parser('restore', help='Restore a world from a snapshot')
    p_restore.add_argument('snapshot', help='Snapshot ID to restore')
    p_restore.add_argument('output', type=Path, help='Output directory')
    p_restore.add_argument('--region', '-r', action='append',
                           help='Specific region to restore (can be repeated)')
    p_restore.add_argument('--restore-environment', action='store_true',
                           help='Also restore the environment linked to this world snapshot')
    p_restore.add_argument('--environment-output', type=Path, default=None,
                           help='Output directory for linked environment restore')
    p_restore.add_argument('--environment-source', type=Path, default=None,
                           help='Override source environment root when following linked environment metadata')
    p_restore.add_argument('--progress-file', type=Path, default=None,
                           help='Optional JSON file for reporting restore progress')
    p_restore.set_defaults(func=cmd_restore)

    p_snapshot_counts = subparsers.add_parser('snapshot-counts', help='Show region/non-region file counts for a snapshot')
    p_snapshot_counts.add_argument('snapshot', help='Snapshot version to inspect')
    p_snapshot_counts.add_argument('--json', action='store_true', help='Emit counts as JSON')
    p_snapshot_counts.set_defaults(func=cmd_snapshot_counts)

    p_restore_files = subparsers.add_parser('restore-files', help='Restore selected non-region files from a snapshot')
    p_restore_files.add_argument('snapshot', help='Snapshot version to restore from')
    p_restore_files.add_argument('output', type=Path, help='Output directory')
    p_restore_files.add_argument('--path', action='append', required=True,
                                 help='Relative file path, directory prefix, or glob pattern to restore (repeatable)')
    p_restore_files.set_defaults(func=cmd_restore_files)

    p_restore_chunks = subparsers.add_parser(
        'restore-chunks', help='Restore a rectangle of chunks from a snapshot into an existing world, in place')
    p_restore_chunks.add_argument('snapshot', help='Snapshot version to restore from')
    p_restore_chunks.add_argument('world', type=Path, help='World directory to modify (close the world first)')
    p_restore_chunks.add_argument('--from', dest='corner1', required=True, help='First corner "X,Z" (chunk coordinates)')
    p_restore_chunks.add_argument('--to', dest='corner2', required=True, help='Opposite corner "X,Z" (inclusive)')
    p_restore_chunks.add_argument('--blocks', action='store_true', help='Corners are block coordinates instead of chunks')
    p_restore_chunks.add_argument('--dimension', default='overworld',
                                  help='overworld, the_nether, the_end, a dimension id (mymod:mining), or a region '
                                       'folder relative to the world, e.g. DIM-1/region')
    p_restore_chunks.add_argument('--no-related', action='store_true',
                                  help='Do not also restore matching entities/ and poi/ chunks (1.17+)')
    p_restore_chunks.add_argument('--dry-run', action='store_true', help='Only report what would change')
    p_restore_chunks.add_argument('--force', action='store_true',
                                  help='Skip cross-version and block-id safety checks')
    p_restore_chunks.set_defaults(func=cmd_restore_chunks)

    p_restore_preserve = subparsers.add_parser(
        'restore-preserve-ignored',
        help='Move backup-ignored paths from an old world into a restored world',
    )
    p_restore_preserve.add_argument('--source-path', type=Path, required=True,
                                    help='Path to the old world directory being preserved')
    p_restore_preserve.add_argument('--dest-path', type=Path, required=True,
                                    help='Path to the restored world directory')
    p_restore_preserve.add_argument('--snapshot-kind', choices=['world', 'environment'], default='world',
                                    help='Policy kind to use (default: world)')
    p_restore_preserve.add_argument('--backup-policy-file', type=Path, default=None,
                                    help='Additional gitignore-style policy file used during backup exclusion')
    p_restore_preserve.add_argument('--restore-policy-file', type=Path, default=None,
                                    help='Additional gitignore-style policy file used to exclude paths from restore preservation')
    p_restore_preserve.add_argument('--exclude-path', type=Path, action='append', default=[],
                                    help='Additional path to exclude from restore preservation scanning (can be repeated)')
    p_restore_preserve.set_defaults(func=cmd_restore_preserve_ignored)

    p_complete_restore = subparsers.add_parser(
        'complete-restore-swap',
        help='Complete a deferred environment restore after the game process exits',
    )
    p_complete_restore.add_argument('--state-file', type=Path, required=True,
                                    help='Restore state JSON file written by the mod')
    p_complete_restore.add_argument('--wait-pid', type=int, default=None,
                                    help='Wait for the specified process ID to exit before swapping')
    p_complete_restore.set_defaults(func=cmd_complete_restore_swap)
    
    # list command
    p_list = subparsers.add_parser('list', help='List all snapshots')
    p_list.add_argument('-v', '--verbose', action='store_true',
                        help='Include full manifest data')
    p_list.add_argument('--json', action='store_true',
                        help='Emit snapshot list as JSON')
    p_list.set_defaults(func=cmd_list)
    
    # verify command
    p_verify = subparsers.add_parser('verify', help='Verify snapshot integrity')
    p_verify.add_argument('snapshot', help="Snapshot ID to verify, or 'all'")
    p_verify.add_argument('--deep', action='store_true',
                          help='Rebuild every referenced chunk/file version and check its recorded content hash '
                               '(no source world needed)')
    p_verify.set_defaults(func=cmd_verify)
    
    # validate command
    p_validate = subparsers.add_parser('validate', help='Validate snapshot against original world')
    p_validate.add_argument('snapshot', help='Snapshot version to validate')
    p_validate.add_argument('world', type=Path, help='Path to original world or environment directory')
    p_validate.add_argument('--extra-world', type=Path, action='append', default=[],
                            help='Additional world root when validating a multi-root world snapshot (repeatable)')
    p_validate.add_argument('--environment', type=Path, default=None,
                            help='Override the associated environment path when validating a linked world snapshot')
    p_validate.add_argument('--no-associated-environment', action='store_true',
                            help='Skip validating a linked environment snapshot')
    p_validate.add_argument('--max-errors', type=int, default=10,
                            help='Maximum number of errors to report per category (default: 10)')
    p_validate.add_argument('--track-tags', type=Path, default=None,
                            help='Output file for tag tracking statistics')
    p_validate.add_argument('--tag-depth', type=int, default=1,
                            help='Parent tag depth for tag names (default: 1)')
    p_validate.set_defaults(func=cmd_validate)
    
    # stats command
    p_stats = subparsers.add_parser('stats', help='Show store statistics')
    p_stats.set_defaults(func=cmd_stats)
    
    # info command
    p_info = subparsers.add_parser('info', help='Show detailed snapshot information')
    p_info.add_argument('snapshot', help='Snapshot ID')
    p_info.set_defaults(func=cmd_info)
    
    # recompress command
    p_recompress_v2 = subparsers.add_parser('recompress-v2', 
                                             help='Toggle compression mode in V2 database')
    p_recompress_v2.add_argument('--decompress', '-d', action='store_true',
                                  help='Decompress chunks (remove internal compression for whole-DB compression)')
    p_recompress_v2.set_defaults(func=cmd_recompress_v2)
    
    # dump-chunk command
    p_dump = subparsers.add_parser('dump-chunk', help='Dump chunk NBT structure as JSON')
    p_dump.add_argument('region', help='Region file path or region key (with --from-store)')
    p_dump.add_argument('x', type=int, help='Chunk X coordinate within region (0-31)')
    p_dump.add_argument('z', type=int, help='Chunk Z coordinate within region (0-31)')
    p_dump.add_argument('--from-store', action='store_true',
                        help='Load from V2 store (uses global --store path) instead of region file')
    p_dump.add_argument('--version', type=int, default=0,
                        help='Snapshot version (for --from-store)')
    p_dump.add_argument('--max-array', type=int, default=16,
                        help='Max array elements to display (default: 16)')
    p_dump.add_argument('--output', '-o', type=Path,
                        help='Write output to file instead of stdout')
    p_dump.add_argument('--show-types', action='store_true',
                        help='Append data type indicators to values (e.g., #compound, #int)')
    p_dump.set_defaults(func=cmd_dump_chunk)

    p_prune = subparsers.add_parser('prune', help='Prune tracked backup artifacts')
    p_prune.add_argument('scope', choices=['orphaned'], help='Artifact scope to prune')
    p_prune.add_argument('target', choices=['tempcopies', 'all'], help='Which orphaned artifacts to prune')
    p_prune.add_argument('--temp-base', type=Path, default=Path('.temp-copies'),
                         help='Temp copy base directory to scan for queued/orphaned temp copies (default: ./.temp-copies)')
    p_prune.set_defaults(func=cmd_prune)

    p_advance_tempcopy_queue = subparsers.add_parser(
        'advance-tempcopy-queue',
        help='Delete queued temp copies and queue any remaining stale temp copies for the next backup start',
    )
    p_advance_tempcopy_queue.add_argument('--temp-base', type=Path, default=Path('.temp-copies'),
                                          help='Temp copy base directory to scan for queued/orphaned temp copies (default: ./.temp-copies)')
    p_advance_tempcopy_queue.add_argument('--json', action='store_true',
                                          help='Emit queue summary as JSON')
    p_advance_tempcopy_queue.set_defaults(func=cmd_advance_tempcopy_queue)

    p_scan_orphaned_rows = subparsers.add_parser('scan-orphaned-rows', help='Scan the SQLite store for unreferenced rows and record a report')
    p_scan_orphaned_rows.add_argument('--temp-base', type=Path, default=Path('.temp-copies'),
                                      help='Temp copy base directory to scan for queued/orphaned temp copies (default: ./.temp-copies)')
    p_scan_orphaned_rows.set_defaults(func=cmd_scan_orphaned_rows)
    
    # migrate command
    p_migrate = subparsers.add_parser('migrate', help='Migrate store between file-based and SQLite formats')
    p_migrate.add_argument('source', type=Path, help='Source store directory')
    p_migrate.add_argument('dest', type=Path, help='Destination store directory')
    p_migrate.add_argument('--to-sqlite', action='store_true', default=True,
                           help='Migrate to SQLite format (default)')
    p_migrate.set_defaults(func=cmd_migrate)
    
    args = parser.parse_args()
    
    if not args.command:
        parser.print_help()
        return 1
    
    from .store_v2 import StoreFormatError
    try:
        return args.func(args)
    except StoreFormatError as e:
        print(f"Error: {e}", file=sys.stderr)
        return 2
    finally:
        from .logging_config import close_logging
        close_logging()


if __name__ == '__main__':
    sys.exit(main())
