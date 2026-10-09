from __future__ import annotations

"""
Version-based snapshot creation and management for Minecraft world backups.

Uses version numbers (snapshot numbers) instead of hashes in manifests.
Each chunk/file references the snapshot version when it was last changed.
"""

import json
import os
import posixpath
import sys
import gzip
import struct
from datetime import datetime, timezone
from pathlib import Path
from time import perf_counter
from typing import Any, Callable, Dict, List, Optional, Tuple

from .backup_policy import BackupScanPolicy
from .region import RegionFile
from .nbt import parse_nbt
from .store_v2 import BackupStoreV2, content_hash_bytes, legacy_store_key, normalize_store_key
from .file_encoding import (MIN_OTHER_APPEND_SIZE, RAW, SAME_AS, already_compressed, append_base, decode_append,
                            encode_append, encode_append_other, encode_full, encode_same_as, inflate, is_append)
from .hashing import hash_bytes, hash_file
from .large_files import (PART_SIZE, PartHasher, content_hash as large_content_hash, is_large as is_large_file,
                          iter_stored, scan as scan_large_file)


# Files to exclude from backup (system/temp files that shouldn't be backed up)
EXCLUDED_FILES = {
    'session.lock',      # Minecraft lock file
    '.DS_Store',         # macOS folder metadata
    'Thumbs.db',         # Windows thumbnail cache
    'desktop.ini',       # Windows folder settings
    '.gitignore',        # Git ignore file (shouldn't be in world)
}

# Region file extensions
REGION_EXTENSIONS = {'.mca', '.mcr'}  # Anvil (1.2+) and McRegion (Beta 1.3 - 1.1): same container
REGION_FILE_HASH_KEY = '_file_hash'
REGION_FILE_SIZE_KEY = '_file_size'
# Version whose region_timestamps row holds this region's timestamp table.
REGION_TIMESTAMPS_KEY = '_ts'
# Set on region files that exist but hold no chunks, so restore recreates them.
REGION_EMPTY_KEY = '_empty'
# Store format 5. {"x,z": version}: chunks saved again with only LastUpdate/InhabitedTime
# changed; their values are in that version's chunk_volatile row (see volatile_fields).
REGION_VOLATILE_KEY = '_vol'
# Store format 5. ["x,z", ...]: chunks too large for the region file, kept in a c.<x>.<z>.mcc
# file beside it. They are stored like any chunk; a restore writes the .mcc file again.
REGION_EXTERNAL_KEY = '_ext'
REGION_HEADER_SIZE = 8192


def _read_region_timestamp_table(region_path: Path) -> Optional[bytes]:
    """The 4 KiB timestamp table of a region file, or None if the file is too short."""
    with open(region_path, 'rb') as fh:
        fh.seek(4096)
        table = fh.read(4096)
    return table if len(table) == 4096 else None


def _record_region_timestamps(store: BackupStoreV2, region_key: str, version: int,
                              region_path: Path, prev_entry: Any) -> Optional[int]:
    """Store the region's timestamp table if it changed; return the version holding it."""
    table = _read_region_timestamp_table(region_path)
    if table is None:
        return None
    prev_ref = prev_entry.get(REGION_TIMESTAMPS_KEY) if isinstance(prev_entry, dict) else None
    if isinstance(prev_ref, int) and store.region_timestamps.get(region_key, prev_ref) == table:
        return prev_ref
    store.region_timestamps.put(region_key, version, table)
    return version


def _fml_minecraft_version(nbt) -> Optional[str]:
    """The Minecraft version of a Forge world from before 1.9, whose level.dat names none:
    FML 4.x-8.x numbers itself after it (FML 7.10.99.99 is Minecraft 1.7.10)."""
    try:
        for mod in nbt.get('FML', {}).get('ModList', []):
            if mod.get('ModId') == 'FML':
                parts = str(mod.get('ModVersion', '')).split('.')
                if len(parts) >= 2 and parts[0] in ('4', '5', '6', '7', '8') and parts[1].isdigit():
                    return f"1.{parts[0]}.{parts[1]}"
    except (AttributeError, TypeError):
        pass
    return None


def get_minecraft_version(world_path: Path) -> Tuple[Optional[str], Optional[int]]:
    """Extract Minecraft version info from level.dat (before 1.9 there is none, except what
    a Forge world's FML version tells; DataVersion began in 1.9)."""
    level_dat = world_path / "level.dat"
    if not level_dat.exists():
        return None, None
    
    try:
        _, nbt = parse_nbt(level_dat.read_bytes())
        
        data = nbt.get('Data', nbt)
        version_info = data.get('Version', {})
        version_name = version_info.get('Name') or _fml_minecraft_version(nbt)
        data_version = data.get('DataVersion')
        
        return version_name, data_version
    except Exception:
        return None, None


def scan_snapshot_files(
    root_path: Path,
    *,
    classify_regions: bool = True,
    policy: Optional[BackupScanPolicy] = None,
) -> Dict[str, List[Path]]:
    """Scan a snapshot source directory for region files and regular files."""
    result = {
        'region_files': [],
        'other_files': [],
        'excluded': [],
    }

    compiled_policy = policy.compile(root_path) if policy else None
    
    for path in root_path.rglob('*'):
        if compiled_policy and compiled_policy.should_exclude(path):
            result['excluded'].append(path)
            continue

        if path.is_file():
            if path.name in EXCLUDED_FILES:
                result['excluded'].append(path)
                continue
            
            # Region files too short to hold a chunk (chunks start after the 8 KiB header),
            # such as those left by a crash, are kept as ordinary files: a restore brings
            # back their exact bytes instead of a standard empty header.
            if classify_regions and path.suffix in REGION_EXTENSIONS and path.stat().st_size >= REGION_HEADER_SIZE:
                result['region_files'].append(path)
            else:
                result['other_files'].append(path)
    
    return result


def parse_diff_ref(value: str) -> Tuple[Optional[int], Optional[int]]:
    """
    Parse diff reference payloads.

    Supported formats:
    - "<version>" (legacy linear)
    - "<version>:<base_version>" (jump diff)
    """
    if not value:
        return None, None

    parts = value.split(':', 1)
    try:
        version = int(parts[0])
    except ValueError:
        return None, None

    if len(parts) == 1:
        return version, None

    try:
        base_version = int(parts[1])
    except ValueError:
        return version, None
    return version, base_version


def parse_chunk_manifest_ref(ver_info: Any) -> Tuple[Optional[int], bool, bool, Optional[int], Optional[str]]:
    """
    Parse a chunk manifest reference.

    Returns:
        (version, is_diff, is_removed, diff_base_version, diff_ref_payload)
    """
    if isinstance(ver_info, int):
        return ver_info, False, False, None, None

    if not isinstance(ver_info, str):
        return None, False, False, None, None

    if ver_info.startswith("D:"):
        ver, base = parse_diff_ref(ver_info[2:])
        if ver is None:
            return None, False, False, None, None
        return ver, True, False, base, ver_info[2:]

    if ver_info.startswith("RD:"):
        ver, base = parse_diff_ref(ver_info[3:])
        if ver is None:
            return None, True, True, None, None
        return ver, True, True, base, ver_info[3:]

    if ver_info.startswith("R:"):
        ver, _ = parse_diff_ref(ver_info[2:])
        if ver is None:
            return None, False, True, None, None
        return ver, False, True, None, None

    return None, False, False, None, None


def format_diff_ref(version: int, base_version: int) -> str:
    """A chunk or file diff's manifest reference."""
    return f"D:{version}:{base_version}"


def parse_file_manifest_ref(ver_info: Any) -> Tuple[Optional[int], bool, bool, Optional[int], Optional[str], Optional[int]]:
    """
    Parse a file manifest reference.

    Returns:
        (version, is_diff, is_removed, diff_base_version, diff_ref_payload, mode)
    """
    mode = None
    ref = ver_info

    if isinstance(ver_info, dict):
        if '_error' in ver_info:
            return None, False, False, None, None, None
        ref = ver_info.get('ref')
        raw_mode = ver_info.get('mode')
        if isinstance(raw_mode, int) and raw_mode >= 0:
            mode = raw_mode

    if isinstance(ref, int):
        return ref, False, False, None, None, mode

    if not isinstance(ref, str):
        return None, False, False, None, None, mode

    if ref.startswith("D:"):
        ver, base = parse_diff_ref(ref[2:])
        if ver is None:
            return None, False, False, None, None, mode
        return ver, True, False, base, ref[2:], mode

    if ref.startswith("RD:"):
        ver, base = parse_diff_ref(ref[3:])
        if ver is None:
            return None, True, True, None, None, mode
        return ver, True, True, base, ref[3:], mode

    if ref.startswith("R:"):
        ver, _ = parse_diff_ref(ref[2:])
        if ver is None:
            return None, False, True, None, None, mode
        return ver, False, True, None, None, mode

    return None, False, False, None, None, mode


def _build_file_manifest_entry(ref: int | str, *, mode: Optional[int]) -> int | str | dict[str, int | str]:
    if mode is None:
        return ref
    return {
        'ref': ref,
        'mode': mode,
    }


def _choose_chunk_manifest_ref(existing: Any, incoming: Any) -> Any:
    existing_ver, existing_is_diff, existing_is_removed, existing_base, _ = parse_chunk_manifest_ref(existing)
    incoming_ver, incoming_is_diff, incoming_is_removed, incoming_base, _ = parse_chunk_manifest_ref(incoming)

    if existing_is_removed != incoming_is_removed:
        return incoming if not incoming_is_removed else existing
    if (existing_ver is None) != (incoming_ver is None):
        return incoming if incoming_ver is not None else existing
    if incoming_ver is not None and existing_ver is not None:
        if incoming_ver != existing_ver:
            return incoming if incoming_ver > existing_ver else existing
        if existing_is_diff != incoming_is_diff:
            return existing if existing_is_diff else incoming
        if existing_base != incoming_base:
            existing_base_rank = existing_base if existing_base is not None else existing_ver
            incoming_base_rank = incoming_base if incoming_base is not None else incoming_ver
            return incoming if incoming_base_rank >= existing_base_rank else existing
    return existing


def _choose_file_manifest_ref(existing: Any, incoming: Any) -> Any:
    existing_ver, existing_is_diff, existing_is_removed, existing_base, _, existing_mode = parse_file_manifest_ref(existing)
    incoming_ver, incoming_is_diff, incoming_is_removed, incoming_base, _, incoming_mode = parse_file_manifest_ref(incoming)

    if existing_is_removed != incoming_is_removed:
        chosen = incoming if not incoming_is_removed else existing
    elif (existing_ver is None) != (incoming_ver is None):
        chosen = incoming if incoming_ver is not None else existing
    elif incoming_ver is not None and existing_ver is not None and incoming_ver != existing_ver:
        chosen = incoming if incoming_ver > existing_ver else existing
    elif incoming_ver is not None and existing_ver is not None and existing_is_diff != incoming_is_diff:
        chosen = existing if existing_is_diff else incoming
    elif incoming_ver is not None and existing_ver is not None and existing_base != incoming_base:
        existing_base_rank = existing_base if existing_base is not None else existing_ver
        incoming_base_rank = incoming_base if incoming_base is not None else incoming_ver
        chosen = incoming if incoming_base_rank >= existing_base_rank else existing
    else:
        chosen = existing

    chosen_mode = existing_mode if chosen is existing else incoming_mode
    if chosen_mode is None:
        chosen_mode = incoming_mode if chosen is existing else existing_mode

    chosen_ref = chosen.get('ref') if isinstance(chosen, dict) else chosen
    if chosen_mode is None or not isinstance(chosen_ref, (int, str)):
        return chosen
    return _build_file_manifest_entry(chosen_ref, mode=chosen_mode)


def _normalize_snapshot_payload_keys(payload: Dict[str, Any], exact: bool) -> Dict[str, Any]:
    """Keys of a manifest payload; those from before store format 7 (not exact) as legacy_store_key."""
    key_of = str if exact else (lambda k: legacy_store_key(str(k)))
    normalized_regions: Dict[str, Any] = {}
    for raw_region_key, chunk_versions in payload.get('regions', {}).items():
        region_key = key_of(raw_region_key)
        existing_entry = normalized_regions.get(region_key)
        if not isinstance(chunk_versions, dict):
            if existing_entry is None:
                normalized_regions[region_key] = chunk_versions
            continue

        merged_entry = dict(existing_entry) if isinstance(existing_entry, dict) else {}
        for coord, ver_info in chunk_versions.items():
            if coord.startswith('_'):
                if coord not in merged_entry:
                    merged_entry[coord] = ver_info
                continue
            existing_ref = merged_entry.get(coord)
            merged_entry[coord] = ver_info if existing_ref is None else _choose_chunk_manifest_ref(existing_ref, ver_info)
        normalized_regions[region_key] = merged_entry

    normalized_other_files: Dict[str, Any] = {}
    for raw_path, ver_info in payload.get('other_files', {}).items():
        file_key = key_of(raw_path)
        existing_ref = normalized_other_files.get(file_key)
        normalized_other_files[file_key] = ver_info if existing_ref is None else _choose_file_manifest_ref(existing_ref, ver_info)

    payload['regions'] = normalized_regions
    payload['other_files'] = normalized_other_files
    return payload


def _get_region_manifest_metadata(region_entry: Any) -> Tuple[Optional[str], Optional[int]]:
    """Extract persisted whole-region metadata from a manifest entry."""
    if not isinstance(region_entry, dict):
        return None, None

    region_hash = region_entry.get(REGION_FILE_HASH_KEY)
    region_size = region_entry.get(REGION_FILE_SIZE_KEY)
    if not isinstance(region_hash, str):
        region_hash = None
    if not isinstance(region_size, int):
        region_size = None
    return region_hash, region_size


def _count_region_manifest_chunks(region_entry: Any) -> int:
    """Count non-metadata chunk references in a region manifest entry."""
    if not isinstance(region_entry, dict):
        return 0
    return sum(1 for coord in region_entry if not coord.startswith('_'))


def _select_chunk_diff_base_version(
    store: BackupStoreV2,
    region_path: str,
    cx: int,
    cz: int,
    prev_version: int,
) -> int:
    """
    Select the base version for a new diff: diff number n since the last full version is
    based on diff number n - lowbit(n), so restores apply O(log n) diffs.
    """
    chain = store.chunks.get_version_chain(region_path, cx, cz, max_version=prev_version)
    if not chain:
        return prev_version

    # Start from latest full version and count diffs from there.
    last_full_idx = None
    for idx in range(len(chain) - 1, -1, -1):
        if not chain[idx][1]:
            last_full_idx = idx
            break

    if last_full_idx is None:
        return prev_version

    segment = chain[last_full_idx:]
    if not segment or segment[-1][0] != prev_version:
        return prev_version

    # segment[0] is full base, segment[1:] are existing diffs in this segment
    existing_diffs = len(segment) - 1
    new_diff_index = existing_diffs + 1
    parent_index = new_diff_index - (new_diff_index & -new_diff_index)
    return segment[parent_index][0]


def _select_file_diff_base_version(
    store: BackupStoreV2,
    path: str,
    prev_version: int,
) -> int:
    """Select the base version for a new file diff (as for chunks)."""
    chain = store.files.get_version_chain(path, max_version=prev_version)
    if not chain:
        return prev_version

    last_full_idx = None
    for idx in range(len(chain) - 1, -1, -1):
        if not chain[idx][1]:
            last_full_idx = idx
            break

    if last_full_idx is None:
        return prev_version

    segment = chain[last_full_idx:]
    if not segment or segment[-1][0] != prev_version:
        return prev_version

    existing_diffs = len(segment) - 1
    new_diff_index = existing_diffs + 1
    parent_index = new_diff_index - (new_diff_index & -new_diff_index)
    return segment[parent_index][0]


def format_duration(seconds: float) -> str:
    """Format a duration in human-readable units."""
    if seconds < 1.0:
        return f"{seconds * 1000:.1f}ms"
    if seconds < 60.0:
        return f"{seconds:.2f}s"
    minutes = int(seconds // 60)
    remaining = seconds - (minutes * 60)
    return f"{minutes}m{remaining:04.1f}s"


def format_size(size_bytes: int) -> str:
    """Format size in human-readable units."""
    if size_bytes < 1024:
        return f"{size_bytes}B"
    if size_bytes < 1024 * 1024:
        return f"{size_bytes / 1024:.1f}KB"
    return f"{size_bytes / 1024 / 1024:.2f}MB"


# Store format 4: a snapshot's payload ("regions" and "other_files") may be a delta against
# the most recent full payload: {"delta_of": <that payload, relative to snapshots/>,
# "regions": {region: {key: value or null} or null}, "other_files": {path: value or null}},
# null meaning removed. A delta always names a full payload (never another delta), so losing
# one payload file affects at most the snapshots that share its base. A delta is written
# only while it stays under PAYLOAD_DELTA_MAX_RATIO of the full payload's size; otherwise
# the payload is full and becomes the base for the next ones. A snapshot identical to the
# previous one names the previous snapshot's payload file as its own. (Deleting a snapshot
# must first rewrite the deltas that name its payload as full payloads, and keep its
# payload file while later snapshots name it.)
PAYLOAD_DELTA_MAX_RATIO = 0.5


def _payload_json(payload: Dict[str, Any]) -> str:
    return json.dumps(payload, separators=(',', ':'))


def payload_delta(base: Dict[str, Any], new: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    """The delta turning payload base into new; None if new holds a null a delta cannot express."""
    regions, base_regions = {}, base.get("regions", {})
    for key, entry in new.get("regions", {}).items():
        old = base_regions.get(key)
        if entry is None:
            return None
        if isinstance(entry, dict) and isinstance(old, dict):
            if any(v is None for v in entry.values()):
                return None
            patch = {k: v for k, v in entry.items() if k not in old or old[k] != v}
            patch.update({k: None for k in old if k not in entry})
            if patch:
                regions[key] = patch
        elif isinstance(entry, dict) and old is None:
            if any(v is None for v in entry.values()):
                return None
            regions[key] = entry
        elif old != entry:
            return None  # a region entry that is not a dict: keep such payloads full
    regions.update({key: None for key in base_regions if key not in new.get("regions", {})})
    files, base_files = {}, base.get("other_files", {})
    for key, entry in new.get("other_files", {}).items():
        if entry is None:
            return None
        if key not in base_files or base_files[key] != entry:
            files[key] = entry
    files.update({key: None for key in base_files if key not in new.get("other_files", {})})
    return {"regions": regions, "other_files": files}


def apply_payload_delta(base: Dict[str, Any], delta: Dict[str, Any]) -> Dict[str, Any]:
    regions = dict(base.get("regions", {}))
    for key, patch in delta.get("regions", {}).items():
        if patch is None:
            regions.pop(key, None)
            continue
        entry = dict(regions.get(key) or {})
        for k, v in patch.items():
            if v is None:
                entry.pop(k, None)
            else:
                entry[k] = v
        regions[key] = entry
    files = dict(base.get("other_files", {}))
    for key, entry in delta.get("other_files", {}).items():
        if entry is None:
            files.pop(key, None)
        else:
            files[key] = entry
    return {"regions": regions, "other_files": files}


def _read_payload_file(path: Path) -> Dict[str, Any]:
    if not path.exists():
        raise ValueError(f"Snapshot payload file not found: {path}")
    with gzip.open(path, 'rt', encoding='utf-8') as handle:
        return json.load(handle)


def load_payload_file(snapshots_path: Path, relative: str) -> Dict[str, Any]:
    """A payload file's regions and other_files, applying it to its base if it is a delta."""
    payload = _read_payload_file(snapshots_path / relative)
    base_relative = payload.get("delta_of")
    if base_relative is None:
        return payload
    base = _read_payload_file(snapshots_path / base_relative)
    if "delta_of" in base:
        raise ValueError(f"Snapshot payload {relative} is based on {base_relative}, which is itself a delta")
    return apply_payload_delta(base, payload)


def _payload_base_for_next(store: BackupStoreV2, prev_version: Optional[int]) -> Optional[str]:
    """The full payload the next snapshot's delta may name: the previous snapshot's own
    payload if full, or the payload it is based on."""
    if prev_version is None:
        return None
    try:
        prev = _load_snapshot_manifest(store, prev_version)
    except (ValueError, OSError, json.JSONDecodeError):
        return None
    return prev.get("payload_delta_of") or prev.get("payload_file")


def _write_snapshot_payload(
    store: BackupStoreV2,
    manifest_path: Path,
    regions: Dict[str, Any],
    other_files: Dict[str, Any],
    base_relative: Optional[str] = None,
) -> Tuple[str, int, Optional[str]]:
    """Write the large manifest sections to a gzipped JSON sidecar file, as a delta against
    base_relative when that is small enough. Returns (relative path, size, delta base)."""
    payload_path = store.get_snapshot_payload_path(manifest_path)
    temp_payload_path = payload_path.with_name(payload_path.name + ".tmp")
    payload = {
        "regions": regions,
        "other_files": other_files,
    }
    text = _payload_json(payload)
    delta_of = None
    if base_relative is not None:
        try:
            base = _read_payload_file(store.snapshots_path / base_relative)
        except (ValueError, OSError, json.JSONDecodeError):
            base = None
        if base is not None and "delta_of" not in base:
            delta = payload_delta(base, payload)
            if delta is not None:
                delta_text = _payload_json({"delta_of": base_relative, **delta})
                if len(delta_text) < PAYLOAD_DELTA_MAX_RATIO * len(text):
                    text, delta_of = delta_text, base_relative
    with gzip.open(temp_payload_path, 'wt', encoding='utf-8') as handle:
        handle.write(text)
    os.replace(temp_payload_path, payload_path)
    relative_path = payload_path.relative_to(store.snapshots_path).as_posix()
    return relative_path, payload_path.stat().st_size, delta_of


def _load_snapshot_payload(store: BackupStoreV2, manifest: Dict[str, Any]) -> Dict[str, Any]:
    """Load large manifest sections from their sidecar file when present."""
    if "payload_file" in manifest:
        return load_payload_file(store.snapshots_path, manifest["payload_file"])

    # Compatibility for the previous regions-only sidecar format.
    if "regions_file" in manifest:
        regions_path = store.snapshots_path / manifest["regions_file"]
        if not regions_path.exists():
            raise ValueError(f"Snapshot regions file not found: {regions_path}")
        with gzip.open(regions_path, 'rt', encoding='utf-8') as handle:
            regions = json.load(handle)
        return {
            "regions": regions,
            "other_files": manifest.get("other_files", {}),
        }

    return {
        "regions": manifest.get("regions", {}),
        "other_files": manifest.get("other_files", {}),
    }


def _load_snapshot_manifest(store: BackupStoreV2, version: int) -> Dict[str, Any]:
    """Load the metadata manifest JSON without inflating the regions sidecar."""
    manifest_path = store.get_snapshot_path(version)
    if not manifest_path.exists():
        raise ValueError(f"Snapshot not found: version {version}")

    with open(manifest_path, 'r') as handle:
        return json.load(handle)


def build_snapshot_stats_lines(
    manifest: Dict[str, Any],
    *,
    include_file_type_breakdown: Optional[bool] = None,
) -> List[str]:
    """Build human-readable snapshot storage and timing summary lines."""
    stats = manifest.get("stats", {})
    has_timing = any(key.endswith("_time_sec") for key in stats)
    if include_file_type_breakdown is None:
        include_file_type_breakdown = manifest.get("snapshot_kind") != "environment"

    lines: List[str] = []

    chunk_parts = [f"{stats.get('total_chunks', 0)} total"]
    if has_timing and "total_chunks_time_sec" in stats:
        chunk_parts[0] += f" ({format_duration(stats.get('total_chunks_time_sec', 0.0))})"
    if stats.get("added_chunks", 0) > 0:
        part = f"{stats['added_chunks']} added ({format_size(stats.get('added_chunks_size', 0))}"
        if has_timing:
            part += f", {format_duration(stats.get('added_chunks_time_sec', 0.0))}"
        part += ")"
        chunk_parts.append(part)
    if stats.get("updated_chunks", 0) > 0:
        part = f"{stats['updated_chunks']} updated ({format_size(stats.get('updated_chunks_size', 0))}"
        if has_timing:
            part += f", {format_duration(stats.get('updated_chunks_time_sec', 0.0))}"
        part += ")"
        chunk_parts.append(part)
    if stats.get("diff_chunks", 0) > 0:
        part = f"{stats['diff_chunks']} diff ({format_size(stats.get('diff_chunks_size', 0))}"
        if has_timing:
            part += f", {format_duration(stats.get('diff_chunks_time_sec', 0.0))}"
        part += ")"
        chunk_parts.append(part)
    if stats.get("resaved_chunks", 0) > 0:
        # Saved again by the game with only their save time changed.
        chunk_parts.append(f"{stats['resaved_chunks']} re-saved ({format_size(stats.get('resaved_chunks_size', 0))})")
    if stats.get("unchanged_chunks", 0) > 0:
        part = f"{stats['unchanged_chunks']} unchanged"
        if has_timing:
            part += f" ({format_duration(stats.get('unchanged_chunks_time_sec', 0.0))})"
        chunk_parts.append(part)
    lines.append(f"  Chunks: {', '.join(chunk_parts)}")

    file_parts = [f"{stats.get('total_files', 0)} total"]
    if has_timing and "total_files_time_sec" in stats:
        file_parts[0] += f" ({format_duration(stats.get('total_files_time_sec', 0.0))})"
    if stats.get("added_files", 0) > 0:
        part = f"{stats['added_files']} added ({format_size(stats.get('added_files_size', 0))}"
        if has_timing:
            part += f", {format_duration(stats.get('added_files_time_sec', 0.0))}"
        part += ")"
        file_parts.append(part)
    if stats.get("updated_files", 0) > 0:
        part = f"{stats['updated_files']} updated ({format_size(stats.get('updated_files_size', 0))}"
        if has_timing:
            part += f", {format_duration(stats.get('updated_files_time_sec', 0.0))}"
        part += ")"
        file_parts.append(part)
    if stats.get("diff_files", 0) > 0:
        part = f"{stats['diff_files']} diff ({format_size(stats.get('diff_files_size', 0))}"
        if has_timing:
            part += f", {format_duration(stats.get('diff_files_time_sec', 0.0))}"
        part += ")"
        file_parts.append(part)
    if stats.get("unchanged_files", 0) > 0:
        part = f"{stats['unchanged_files']} unchanged"
        if has_timing:
            part += f" ({format_duration(stats.get('unchanged_files_time_sec', 0.0))})"
        file_parts.append(part)
    lines.append(f"  Files: {', '.join(file_parts)}")

    nbt_total = stats.get("nbt_files_total", 0)
    binary_total = stats.get("binary_files_total", 0)
    if include_file_type_breakdown and (nbt_total > 0 or binary_total > 0):
        nbt_size = (
            stats.get("nbt_files_added_size", 0)
            + stats.get("nbt_files_updated_size", 0)
            + stats.get("nbt_files_diff_size", 0)
        )
        nbt_parts = []
        if stats.get("nbt_files_added", 0) > 0:
            part = f"{stats['nbt_files_added']} added ({format_size(stats.get('nbt_files_added_size', 0))}"
            if has_timing:
                part += f", {format_duration(stats.get('nbt_files_added_time_sec', 0.0))}"
            part += ")"
            nbt_parts.append(part)
        if stats.get("nbt_files_updated", 0) > 0:
            part = f"{stats['nbt_files_updated']} updated ({format_size(stats.get('nbt_files_updated_size', 0))}"
            if has_timing:
                part += f", {format_duration(stats.get('nbt_files_updated_time_sec', 0.0))}"
            part += ")"
            nbt_parts.append(part)
        if stats.get("nbt_files_diff", 0) > 0:
            part = f"{stats['nbt_files_diff']} diff ({format_size(stats.get('nbt_files_diff_size', 0))}"
            if has_timing:
                part += f", {format_duration(stats.get('nbt_files_diff_time_sec', 0.0))}"
            part += ")"
            nbt_parts.append(part)
        if stats.get("nbt_files_unchanged", 0) > 0:
            part = f"{stats['nbt_files_unchanged']} unchanged"
            if has_timing:
                part += f" ({format_duration(stats.get('nbt_files_unchanged_time_sec', 0.0))})"
            nbt_parts.append(part)
        nbt_line = f"    NBT files: {nbt_total} total ({format_size(nbt_size)}"
        if has_timing:
            nbt_line += f", {format_duration(stats.get('nbt_files_time_sec', 0.0))}"
        nbt_line += ")"
        if nbt_parts:
            nbt_line += f"; {', '.join(nbt_parts)}"
        lines.append(nbt_line)

        binary_size = (
            stats.get("binary_files_added_size", 0)
            + stats.get("binary_files_updated_size", 0)
            + stats.get("binary_files_diff_size", 0)
        )
        binary_parts = []
        if stats.get("binary_files_added", 0) > 0:
            part = f"{stats['binary_files_added']} added ({format_size(stats.get('binary_files_added_size', 0))}"
            if has_timing:
                part += f", {format_duration(stats.get('binary_files_added_time_sec', 0.0))}"
            part += ")"
            binary_parts.append(part)
        if stats.get("binary_files_updated", 0) > 0:
            part = f"{stats['binary_files_updated']} updated ({format_size(stats.get('binary_files_updated_size', 0))}"
            if has_timing:
                part += f", {format_duration(stats.get('binary_files_updated_time_sec', 0.0))}"
            part += ")"
            binary_parts.append(part)
        if stats.get("binary_files_diff", 0) > 0:
            part = f"{stats['binary_files_diff']} diff ({format_size(stats.get('binary_files_diff_size', 0))}"
            if has_timing:
                part += f", {format_duration(stats.get('binary_files_diff_time_sec', 0.0))}"
            part += ")"
            binary_parts.append(part)
        if stats.get("binary_files_unchanged", 0) > 0:
            part = f"{stats['binary_files_unchanged']} unchanged"
            if has_timing:
                part += f" ({format_duration(stats.get('binary_files_unchanged_time_sec', 0.0))})"
            binary_parts.append(part)
        binary_line = f"    Binary files: {binary_total} total ({format_size(binary_size)}"
        if has_timing:
            binary_line += f", {format_duration(stats.get('binary_files_time_sec', 0.0))}"
        binary_line += ")"
        if binary_parts:
            binary_line += f"; {', '.join(binary_parts)}"
        lines.append(binary_line)

    manifest_size = stats.get("manifest_size", 0)
    manifest_main_size = stats.get("manifest_main_size", manifest_size)
    manifest_payload_size = stats.get(
        "manifest_payload_size",
        stats.get("manifest_regions_size", 0),
    )
    manifest_line = f"  Manifest: {format_size(manifest_size)}"
    if manifest_payload_size > 0:
        manifest_line += (
            f" [main {format_size(manifest_main_size)}"
            f" + payload {format_size(manifest_payload_size)}]"
        )
    if has_timing and "manifest_write_time_sec" in stats:
        manifest_line += f" ({format_duration(stats.get('manifest_write_time_sec', 0.0))})"
    lines.append(manifest_line)

    total_files_size = (
        stats.get("added_files_size", stats.get("new_files_size", 0))
        + stats.get("updated_files_size", 0)
        + stats.get("diff_files_size", 0)
    )
    total_size = (
        stats.get("added_chunks_size", 0)
        + stats.get("updated_chunks_size", 0)
        + stats.get("diff_chunks_size", 0)
        + total_files_size
        + manifest_size
    )
    total_line = f"  Total new storage: {format_size(total_size)}"
    if has_timing and "snapshot_total_time_sec" in stats:
        total_line += f" ({format_duration(stats.get('snapshot_total_time_sec', 0.0))})"
    lines.append(total_line)

    return lines


def build_snapshot_created_label(manifest: Dict[str, Any], *, with_errors: bool = False) -> str:
    snapshot_kind = manifest.get("snapshot_kind")
    label = "Environment Snapshot" if snapshot_kind == "environment" else "Snapshot"
    if with_errors:
        return f"{label} created WITH ERRORS"
    return f"{label} created"


def create_snapshot_v2(
    world_path: Path,
    store: BackupStoreV2,
    name: Optional[str] = None,
    world_name: Optional[str] = None,
    enable_diffs: bool = True,
    diff_threshold: float = 0.5,
    verbose: bool = False,
    snapshot_kind: str = 'world',
    scan_policy: Optional[BackupScanPolicy] = None,
    metadata: Optional[Dict[str, Any]] = None,
    scan_result: Optional[Dict[str, List[Path]]] = None,
    on_region_processed: Optional[Callable[[], None]] = None,
    on_other_file_processed: Optional[Callable[[], None]] = None,
    minecraft_info_path: Optional[Path] = None,
) -> int:
    """
    Create a snapshot of a Minecraft world using version-based storage.
    
    Args:
        world_path: Path to Minecraft world directory
        store: BackupStoreV2 instance for storage
        name: Optional human-readable name for snapshot
        world_name: Optional human-readable world name for manifest metadata
        enable_diffs: Enable chunk diff storage for changed chunks
        diff_threshold: Only store diff if diff_size < full_size * threshold
        verbose: Print progress information
        snapshot_kind: Source type: 'world' or 'environment'
        scan_policy: Optional scan policy for path exclusions/includes
        metadata: Optional manifest metadata payload
        
    Returns:
        Snapshot version number (0-indexed)
    """
    world_path = Path(world_path)
    if not world_path.exists():
        raise ValueError(f"World path does not exist: {world_path}")

    if snapshot_kind not in ('world', 'environment'):
        raise ValueError(f"Invalid snapshot_kind: {snapshot_kind}")

    snapshot_start = perf_counter()
    
    # Get next version number
    version = store.get_next_version()
    
    # Get version info
    if snapshot_kind == 'world':
        info_root = Path(minecraft_info_path) if minecraft_info_path is not None else world_path
        mc_version, data_version = get_minecraft_version(info_root)
    else:
        mc_version, data_version = None, None
    
    # Scan source files
    files = scan_result if scan_result is not None else scan_snapshot_files(
        world_path,
        classify_regions=True,  # environments too: a world left in a server folder keeps chunk-level storage
        policy=scan_policy,
    )
    
    # Load previous snapshot for change detection (if exists)
    prev_version = version - 1 if version > 0 else None
    prev_manifest = None
    if prev_version is not None:
        try:
            prev_manifest = load_snapshot_v2(store, prev_version)
        except Exception:
            prev_version = None
    
    now = datetime.now(timezone.utc)
    manifest_world_name = world_name if world_name else world_path.name
    source_label = 'World' if snapshot_kind == 'world' else 'Environment'
    
    if verbose:
        print(f"Creating snapshot: version {version}", file=sys.stderr)
        print(f"{source_label}: {manifest_world_name}", file=sys.stderr)
        print(f"Minecraft version: {mc_version or 'unknown'}", file=sys.stderr)
        if prev_version is not None:
            print(f"Previous version: {prev_version}", file=sys.stderr)
        if enable_diffs:
            print(f"Diffs: enabled (threshold={diff_threshold})", file=sys.stderr)
        print(f"Region files: {len(files['region_files'])}", file=sys.stderr)
        print(f"Other files: {len(files['other_files'])}", file=sys.stderr)
    
    # Initialize manifest
    manifest = {
        "version": version,
        "name": name,
        "snapshot_kind": snapshot_kind,
        "minecraft_version": mc_version,
        "data_version": data_version,
        "world_name": manifest_world_name,
        "created_at": now.isoformat(),
        "enable_diffs": enable_diffs,
        "keys_exact": True,
        "metadata": metadata or {},
        "regions": {},
        "other_files": {},
        "stats": {}
    }
    
    # Track statistics
    from .chunk_diff import DIFF_VERIFY_STATS, reset_diff_verify_stats
    reset_diff_verify_stats()
    chunks_processed = 0
    chunks_added = 0
    chunks_added_size = 0
    chunks_updated = 0
    chunks_updated_size = 0
    chunks_diff = 0
    chunks_diff_size = 0
    chunks_unchanged = 0
    chunks_resaved = 0
    chunks_resaved_size = 0
    consumed_mcc = set()  # .mcc files stored as chunks, so not again as files
    chunks_total_time = 0.0
    chunks_added_time = 0.0
    chunks_updated_time = 0.0
    chunks_diff_time = 0.0
    chunks_unchanged_time = 0.0
    
    # Build version lookup from previous manifest for change detection.
    # prev_versions[(region_key, coord)] = (version, is_diff, is_removed, diff_base, diff_payload)
    prev_versions: Dict[Tuple[str, str], Tuple[int, bool, bool, Optional[int], Optional[str]]] = {}
    if prev_manifest:
        for raw_region_key, chunks in prev_manifest.get("regions", {}).items():
            region_key = raw_region_key
            if isinstance(chunks, dict):
                for coord, ver_info in chunks.items():
                    if coord.startswith('_'):
                        continue
                    parsed = parse_chunk_manifest_ref(ver_info)
                    if parsed[0] is not None:
                        prev_versions[(region_key, coord)] = parsed
    
    # Process region files
    prev_regions = (
        dict(prev_manifest.get("regions", {}))
        if prev_manifest else {}
    )

    unreadable_regions = []  # backed up as ordinary files instead
    for region_path in sorted(files['region_files']):
        region_start = perf_counter()
        rel_path = region_path.relative_to(world_path)
        region_key = normalize_store_key(str(rel_path))
        
        if verbose:
            print(f"  Processing {region_key}...", file=sys.stderr, end="", flush=True)
        
        try:
            region_file_size = region_path.stat().st_size
            region_file_hash = None
            prev_region_entry = prev_regions.get(region_key)
            prev_region_hash, prev_region_size = _get_region_manifest_metadata(prev_region_entry)

            if (
                prev_region_hash is not None
                and prev_region_size == region_file_size
                and isinstance(prev_region_entry, dict)
                and "_error" not in prev_region_entry
                and REGION_EXTERNAL_KEY not in prev_region_entry  # its .mcc files may have changed
            ):
                region_file_hash = hash_file(region_path)
                if region_file_hash == prev_region_hash:
                    reused_region = dict(prev_region_entry)
                    manifest["regions"][region_key] = reused_region
                    region_chunk_count = _count_region_manifest_chunks(reused_region)
                    region_elapsed = perf_counter() - region_start
                    chunks_processed += region_chunk_count
                    chunks_unchanged += region_chunk_count
                    chunks_total_time += region_elapsed
                    chunks_unchanged_time += region_elapsed
                    if verbose:
                        print(f" {region_chunk_count} chunks ({region_chunk_count} unchanged, region fast path)", file=sys.stderr)
                    continue

            region = RegionFile(region_path)
            damage = region.find_damage()
            if damage:
                raise ValueError(damage)  # before anything of it is stored
            if region_file_hash is None:
                region_file_hash = hash_file(region_path)
            timestamps_ref = _record_region_timestamps(store, region_key, version, region_path, prev_region_entry)
            
            # Empty region files hold no chunks but are still restored as files.
            if region.is_empty:
                empty_entry = {
                    REGION_EMPTY_KEY: True,
                    REGION_FILE_HASH_KEY: region_file_hash,
                    REGION_FILE_SIZE_KEY: region_file_size,
                }
                if timestamps_ref is not None:
                    empty_entry[REGION_TIMESTAMPS_KEY] = timestamps_ref
                manifest["regions"][region_key] = empty_entry
                if verbose:
                    print(f" (empty)", file=sys.stderr)
                continue
            
            chunk_versions = {}
            # Stored hashes let unchanged chunks be recognised without rebuilding the
            # previous version: full versions by their compressed bytes (so new and
            # byte-identical chunks are never decompressed), diffs by their content.
            region_hashes = store.chunks.get_region_hashes(region_key)
            region_added = 0
            region_updated = 0
            region_diff = 0
            region_unchanged = 0
            prev_volatile = prev_region_entry.get(REGION_VOLATILE_KEY) if isinstance(prev_region_entry, dict) else None
            prev_volatile = prev_volatile if isinstance(prev_volatile, dict) else {}
            volatile_rows: Dict[int, Dict[int, Dict[str, int]]] = {}
            region_volatile: Dict[str, int] = {}
            new_volatile: Dict[int, Dict[str, int]] = {}
            region_external: List[str] = []
            
            for x, z, chunk in region.iter_chunks():
                chunk_start = perf_counter()
                coord = f"{x},{z}"
                chunk_result = ""
                
                # Get raw compressed blob
                raw_blob = chunk.get_raw_blob()
                if chunk.external and not chunk.compressed_data:
                    mcc = region.external_chunk_path(x, z)
                    if mcc is not None and mcc.is_file():
                        data = mcc.read_bytes()
                        raw_blob = struct.pack('>I', len(data) + 1) + bytes((chunk.compression,)) + data
                        region_external.append(coord)
                        consumed_mcc.add(normalize_store_key(str(mcc.relative_to(world_path))))
                blob_hash = content_hash_bytes(raw_blob)
                
                # Check against previous version
                prev_info = prev_versions.get((region_key, coord))
                prev_hash = None
                prev_was_diff = False
                prev_ver = None
                was_removed = False
                prev_diff_base = None
                prev_diff_payload = None
                
                if prev_info is not None:
                    prev_ver, prev_was_diff, was_removed, prev_diff_base, prev_diff_payload = prev_info
                    prev_blob = None
                    stored_hash, stored_blob_hash = region_hashes.get((x, z, prev_ver), (None, None))
                    if stored_blob_hash is not None and blob_hash == stored_blob_hash:
                        prev_hash = "IDENTICAL"
                    elif stored_hash is not None:
                        # Unchanged means identical uncompressed NBT; compare hashes and only
                        # rebuild the previous version when the chunk changed (needed for a diff).
                        if _chunk_content_hash(raw_blob) == stored_hash:
                            prev_hash = "IDENTICAL"
                        # else: the previous version is rebuilt only if a diff is needed
                    else:
                        # A full version known by its bytes (which differ), or one stored
                        # before hashes existed: compare uncompressed NBT.
                        prev_blob = _get_chunk_blob_v2(store, region_key, x, z, prev_ver)
                        if prev_blob and (raw_blob == prev_blob or _chunk_payload_equal(raw_blob, prev_blob)):
                            prev_hash = "IDENTICAL"
                
                if prev_hash == "IDENTICAL":
                    # Unchanged - reference previous version
                    if prev_was_diff:
                        if prev_diff_payload is not None:
                            chunk_versions[coord] = f"D:{prev_diff_payload}"
                        else:
                            chunk_versions[coord] = f"D:{prev_ver}"
                    else:
                        chunk_versions[coord] = prev_ver
                    chunks_unchanged += 1
                    region_unchanged += 1
                    chunk_result = "unchanged"
                elif (prev_ver is not None and not was_removed
                      and (resaved := _resaved_values(store, region_key, x, z, prev_ver, raw_blob)) is not None):
                    # Saved again with only LastUpdate/InhabitedTime changed: keep the stored
                    # version and record the two values (unless the previous snapshot has them).
                    from .volatile_fields import chunk_index, decode_row
                    index = chunk_index(coord)
                    prev_row_version = prev_volatile.get(coord)
                    if isinstance(prev_row_version, int) and prev_row_version not in volatile_rows:
                        row = store.chunk_volatile.get(region_key, prev_row_version)
                        volatile_rows[prev_row_version] = decode_row(row) if row is not None else {}
                    if isinstance(prev_row_version, int) and volatile_rows[prev_row_version].get(index) == resaved:
                        region_volatile[coord] = prev_row_version
                        chunks_unchanged += 1
                        region_unchanged += 1
                        chunk_result = "unchanged"
                    else:
                        new_volatile[index] = resaved
                        region_volatile[coord] = version
                        chunks_resaved += 1
                        chunk_result = "resaved"
                    if prev_was_diff:
                        chunk_versions[coord] = f"D:{prev_diff_payload}" if prev_diff_payload is not None else f"D:{prev_ver}"
                    else:
                        chunk_versions[coord] = prev_ver
                elif prev_ver is not None and enable_diffs:
                    # Changed - try to compute diff (we already have prev_blob from above)
                    from .chunk_diff import compute_chunk_diff
                    
                    if prev_blob is None:
                        prev_blob = _get_chunk_blob_v2(store, region_key, x, z, prev_ver)
                    base_blob = prev_blob
                    
                    if base_blob:
                        diff_base_version = _select_chunk_diff_base_version(
                            store, region_key, x, z, prev_ver
                        )
                        base_for_diff = _get_chunk_blob_v2(store, region_key, x, z, diff_base_version)
                        if base_for_diff is None:
                            base_for_diff = base_blob
                            diff_base_version = prev_ver
                        # Verify the diff through the exact chain a restore will apply.
                        verify_chain = _get_chunk_chain_v2(store, region_key, x, z, diff_base_version)

                        diff = compute_chunk_diff(
                            base_for_diff, raw_blob, f":{diff_base_version}",
                            use_level2=True,  # Level 2 canonical palettes improve deduplication
                            verify_chain=verify_chain,
                        )
                        
                        if diff and diff.is_efficient(len(raw_blob), diff_threshold):
                            # Store as diff (serialized form is already cached in diff object)
                            diff_data = diff.serialized
                            store.chunks.put(region_key, x, z, version, diff_data, is_diff=True,
                                             content_hash=_chunk_content_hash(raw_blob))
                            chunks_diff += 1
                            chunks_diff_size += len(diff_data)
                            region_diff += 1
                            chunk_versions[coord] = format_diff_ref(version, diff_base_version)
                            chunk_result = "diff"
                        else:
                            # Diff not efficient, store full
                            store.chunks.put(region_key, x, z, version, raw_blob, is_diff=False,
                                             blob_hash=blob_hash)
                            chunks_updated += 1
                            chunks_updated_size += len(raw_blob)
                            region_updated += 1
                            chunk_versions[coord] = version
                            chunk_result = "updated"
                    else:
                        # Couldn't get base, store full
                        store.chunks.put(region_key, x, z, version, raw_blob, is_diff=False,
                                             blob_hash=blob_hash)
                        chunks_updated += 1
                        chunks_updated_size += len(raw_blob)
                        region_updated += 1
                        chunk_versions[coord] = version
                        chunk_result = "updated"
                elif prev_ver is not None:
                    # Changed but diffs disabled
                    store.chunks.put(region_key, x, z, version, raw_blob, is_diff=False,
                                             blob_hash=blob_hash)
                    chunks_updated += 1
                    chunks_updated_size += len(raw_blob)
                    region_updated += 1
                    chunk_versions[coord] = version
                    chunk_result = "updated"
                else:
                    # New chunk
                    store.chunks.put(region_key, x, z, version, raw_blob, is_diff=False,
                                             blob_hash=blob_hash)
                    chunks_added += 1
                    chunks_added_size += len(raw_blob)
                    region_added += 1
                    chunk_versions[coord] = version
                    chunk_result = "added"
                
                chunks_processed += 1
                chunk_elapsed = perf_counter() - chunk_start
                chunks_total_time += chunk_elapsed
                if chunk_result == "added":
                    chunks_added_time += chunk_elapsed
                elif chunk_result == "updated":
                    chunks_updated_time += chunk_elapsed
                elif chunk_result == "diff":
                    chunks_diff_time += chunk_elapsed
                elif chunk_result in ("unchanged", "resaved"):
                    chunks_unchanged_time += chunk_elapsed
            
            if not chunk_versions:
                # Header-only region file: no chunks, but restore must recreate it.
                chunk_versions[REGION_EMPTY_KEY] = True
            chunk_versions[REGION_FILE_HASH_KEY] = region_file_hash
            chunk_versions[REGION_FILE_SIZE_KEY] = region_file_size
            if timestamps_ref is not None:
                chunk_versions[REGION_TIMESTAMPS_KEY] = timestamps_ref
            if new_volatile:
                from .volatile_fields import encode_row
                row = encode_row(new_volatile)
                store.chunk_volatile.put(region_key, version, row)
                chunks_resaved_size += len(row)
            if region_volatile:
                chunk_versions[REGION_VOLATILE_KEY] = _by_chunk_index(region_volatile)
            if region_external:
                chunk_versions[REGION_EXTERNAL_KEY] = list(_by_chunk_index({c: None for c in region_external}))
            manifest["regions"][region_key] = chunk_versions
            
            if verbose:
                changes = []
                if region_added > 0:
                    changes.append(f"{region_added} added")
                if region_updated > 0:
                    changes.append(f"{region_updated} updated")
                if region_diff > 0:
                    changes.append(f"{region_diff} diff")
                if region_unchanged > 0:
                    changes.append(f"{region_unchanged} unchanged")
                change_str = f" ({', '.join(changes)})" if changes else ""
                print(f" {len(chunk_versions)} chunks{change_str}", file=sys.stderr)
                
        except Exception as e:
            # Damaged (e.g. a chunk cut off by a crash): keep its exact bytes. Minecraft skips
            # chunks it cannot read, so the world loads the same after a restore.
            if verbose:
                print(f" unreadable", file=sys.stderr)
            print(f"WARNING: {region_key} could not be read as a region file ({e}); "
                  "backed up as an ordinary file.", file=sys.stderr)
            manifest["regions"].pop(region_key, None)
            unreadable_regions.append(region_path)
        finally:
            if on_region_processed is not None:
                on_region_processed()
    
    # Track removed chunks - chunks that were in previous manifest but not in current world
    if prev_manifest:
        for region_key, prev_chunks in prev_manifest.get("regions", {}).items():
            if not isinstance(prev_chunks, dict):
                continue
            
            current_chunks = manifest["regions"].get(region_key, {})
            if isinstance(current_chunks, dict) and "_error" not in current_chunks:
                for coord, ver_info in prev_chunks.items():
                    if coord.startswith('_'):
                        continue
                    
                    # If chunk was in previous manifest but not in current, mark as removed
                    if coord not in current_chunks:
                        # Parse previous version info
                        if isinstance(ver_info, int):
                            current_chunks[coord] = f"R:{ver_info}"
                        elif isinstance(ver_info, str):
                            if ver_info.startswith("D:"):
                                current_chunks[coord] = f"RD:{ver_info[2:]}"
                            elif ver_info.startswith("RD:"):
                                current_chunks[coord] = ver_info  # Keep RD: indicator
                            elif ver_info.startswith("R:"):
                                current_chunks[coord] = ver_info  # Keep R: indicator
                
                # Update manifest with removed chunk markers
                if current_chunks:
                    manifest["regions"][region_key] = current_chunks
    
    # Process other files
    files_processed = 0
    files_added = 0
    files_added_size = 0
    files_updated = 0
    files_updated_size = 0
    files_diff = 0
    files_diff_size = 0
    files_unchanged = 0
    files_total_time = 0.0
    files_added_time = 0.0
    files_updated_time = 0.0
    files_diff_time = 0.0
    files_unchanged_time = 0.0
    
    # NBT vs non-NBT file tracking (counts and sizes)
    nbt_files_total = 0
    nbt_files_added = 0
    nbt_files_added_size = 0
    nbt_files_updated = 0
    nbt_files_updated_size = 0
    nbt_files_diff = 0
    nbt_files_diff_size = 0
    nbt_files_unchanged = 0
    nbt_files_added_time = 0.0
    nbt_files_updated_time = 0.0
    nbt_files_diff_time = 0.0
    nbt_files_unchanged_time = 0.0
    nbt_files_time = 0.0
    binary_files_total = 0
    binary_files_added = 0
    binary_files_added_size = 0
    binary_files_updated = 0
    binary_files_updated_size = 0
    binary_files_diff = 0
    binary_files_diff_size = 0
    binary_files_unchanged = 0
    binary_files_added_time = 0.0
    binary_files_updated_time = 0.0
    binary_files_diff_time = 0.0
    binary_files_unchanged_time = 0.0
    binary_files_time = 0.0
    
    # Build file version lookup from previous manifest
    prev_file_versions: Dict[str, Tuple[int, bool, bool, Optional[int], Optional[str], Optional[int]]] = {}
    if prev_manifest:
        for raw_path, ver_info in prev_manifest.get("other_files", {}).items():
            path = raw_path
            parsed = parse_file_manifest_ref(ver_info)
            if parsed[0] is not None:
                prev_file_versions[path] = parsed
    
    same_folder = None  # the previous snapshot's files by folder, for _other_path_append
    for file_path in sorted(files['other_files'] + unreadable_regions):
        file_start = perf_counter()
        rel_path = normalize_store_key(str(file_path.relative_to(world_path)))
        if rel_path in consumed_mcc:
            continue
        file_result = ""
        is_nbt = False
        
        try:
            current_mode = file_path.stat().st_mode & 0o7777
            large = is_large_file(file_path.stat().st_size)  # stored in parts, never read whole
            file_data = b'' if large else file_path.read_bytes()
            file_hash = None if large else hash_bytes(file_data)
            
            # Check against previous version
            prev_info = prev_file_versions.get(rel_path)
            prev_ver = None
            prev_was_diff = False
            was_removed = False
            prev_diff_base = None
            prev_diff_payload = None
            prev_mode = None
            prev_data = None
            prev_file_hash = None
            
            if prev_info is not None:
                prev_ver, prev_was_diff, was_removed, prev_diff_base, prev_diff_payload, prev_mode = prev_info
                prev_data = None if large or store.files.is_large_version(rel_path, prev_ver) \
                    else store.files.get(rel_path, prev_ver)
                if prev_data is not None:
                    # If previous was a diff, we need to resolve it first
                    if prev_was_diff:
                        prev_data = _resolve_file_diff(store, rel_path, prev_ver)
                    if prev_data is not None:
                        prev_file_hash = hash_bytes(prev_data)
            
            if large:
                # Parts already stored are not stored again, so an unchanged file adds nothing.
                # A file that grew by at most a part since its previous version (a large one too)
                # is stored as the bytes it gained (large_files.py).
                size = file_path.stat().st_size
                base_version = base_size = base_hash = None
                if prev_ver is not None and enable_diffs and _file_chain_length(store, rel_path, prev_ver) < MAX_FILE_CHAIN:
                    base_version = prev_ver
                    base_size = store.files.get_size(rel_path, base_version)
                    base_hash = store.files.get_content_hash(rel_path, base_version)
                    if base_size is None or base_hash is None or not is_large_file(base_size) \
                            or not 0 < size - base_size <= PART_SIZE:
                        base_version = base_size = None
                read = scan_large_file(store.files, file_path, base_size)
                parts_hash = large_content_hash(read.keys)
                diff = None
                if prev_ver is not None and store.files.get_content_hash(rel_path, prev_ver) == parts_hash:
                    ref = f"D:{prev_diff_payload or prev_ver}" if prev_was_diff else prev_ver
                    manifest["other_files"][rel_path] = _build_file_manifest_entry(ref, mode=current_mode)
                    files_unchanged += 1
                    binary_files_unchanged += 1
                    file_result = "unchanged"
                else:
                    if read.prefix_hash is not None and read.prefix_hash == base_hash:
                        diff = encode_append(base_version, read.appended())
                        if len(diff) >= size * diff_threshold:
                            diff = None
                    if diff is not None:
                        store.files.put(rel_path, version, diff, is_diff=True, content_hash=parts_hash, size=size)
                        manifest["other_files"][rel_path] = _build_file_manifest_entry(
                            format_diff_ref(version, base_version), mode=current_mode)
                        files_diff += 1
                        files_diff_size += len(diff)
                        binary_files_diff += 1
                        binary_files_diff_size += len(diff)
                        file_result = "diff"
                    else:
                        read.store_held()
                        store.files.put(rel_path, version, read.keys, content_hash=parts_hash, parts=True, size=size)
                        manifest["other_files"][rel_path] = _build_file_manifest_entry(version, mode=current_mode)
                        if prev_ver is not None:
                            files_updated += 1
                            files_updated_size += size
                            binary_files_updated += 1
                            binary_files_updated_size += size
                            file_result = "updated"
                        else:
                            files_added += 1
                            files_added_size += size
                            binary_files_added += 1
                            binary_files_added_size += size
                            file_result = "added"
                        print(f"WARNING: {rel_path} ({size / 1e9:.2f} GB) is backed up in parts; if it is a backup or "
                              "an archive that need not be kept, an ignore rule can leave it out", file=sys.stderr)
                binary_files_total += 1
            elif prev_file_hash is not None and prev_file_hash == file_hash:
                # Unchanged - reference previous version
                from .chunk_diff import is_nbt_file, is_nbt_data
                is_nbt = is_nbt_file(rel_path) and is_nbt_data(file_data)
                if prev_was_diff:
                    if prev_diff_payload is not None:
                        manifest["other_files"][rel_path] = _build_file_manifest_entry(
                            f"D:{prev_diff_payload}",
                            mode=current_mode,
                        )
                    else:
                        manifest["other_files"][rel_path] = _build_file_manifest_entry(
                            f"D:{prev_ver}",
                            mode=current_mode,
                        )
                else:
                    manifest["other_files"][rel_path] = _build_file_manifest_entry(prev_ver, mode=current_mode)
                files_unchanged += 1
                if is_nbt:
                    nbt_files_unchanged += 1
                    nbt_files_total += 1
                else:
                    binary_files_unchanged += 1
                    binary_files_total += 1
                file_result = "unchanged"
            else:
                # Changed or new: a reference to a stored version with the same content, an
                # NBT diff, an append diff (a file that only grew), or a full version.
                from .chunk_diff import is_nbt_file, is_nbt_data, compute_nbt_file_diff
                is_nbt = is_nbt_file(rel_path) and is_nbt_data(file_data)
                content_hash = content_hash_bytes(file_data)
                stored_data = None
                stored_is_diff = False
                encoding = RAW
                entry_ref = version
                file_result = "updated" if prev_ver is not None else "added"
                same = store.files.find_same_content(rel_path, content_hash, file_data)
                if same is not None:
                    stored_data, encoding = encode_same_as(*same), SAME_AS
                elif prev_ver is not None and enable_diffs:
                    diff_base_version = _select_file_diff_base_version(
                        store, rel_path, prev_ver
                    )
                    if is_nbt and prev_data is not None:
                        base_for_diff = None if store.files.is_large_version(rel_path, diff_base_version) \
                            else store.files.get(rel_path, diff_base_version)
                        if base_for_diff is None:
                            base_for_diff = prev_data
                            diff_base_version = prev_ver
                        elif store.files.is_diff(rel_path, diff_base_version):
                            resolved_base = _resolve_file_diff(store, rel_path, diff_base_version)
                            if resolved_base is None:
                                base_for_diff = prev_data
                                diff_base_version = prev_ver
                            else:
                                base_for_diff = resolved_base
                        diff = compute_nbt_file_diff(
                            base_for_diff, file_data, f":{diff_base_version}",
                        )
                        if diff and diff.is_efficient(len(file_data), diff_threshold):
                            stored_data = diff.serialized
                    elif not is_nbt and not already_compressed(file_data) \
                            and _file_chain_length(store, rel_path, prev_ver) < MAX_FILE_CHAIN:
                        # Append diffs are based on the previous version: a restore of one only
                        # joins the bytes each added, so a long chain costs little.
                        diff_base_version = prev_ver
                        stored_data = _append_diff(store, rel_path, diff_base_version, file_data, diff_threshold)
                    if stored_data is not None:
                        stored_is_diff = True
                        entry_ref = format_diff_ref(version, diff_base_version)
                        file_result = "diff"
                if stored_data is None and enable_diffs and not is_nbt and len(file_data) >= MIN_OTHER_APPEND_SIZE \
                        and not already_compressed(file_data):
                    if same_folder is None:
                        same_folder = {}
                        for other, (other_version, _, other_removed, *_) in prev_file_versions.items():
                            if not other_removed:
                                same_folder.setdefault(posixpath.dirname(other), []).append((other, other_version))
                    other_diff = _other_path_append(store, rel_path, file_data,
                                                    same_folder.get(posixpath.dirname(rel_path), []), diff_threshold)
                    if other_diff is not None:
                        stored_data, diff_base_version = other_diff
                        stored_is_diff = True
                        entry_ref = format_diff_ref(version, diff_base_version)
                        file_result = "diff"
                if stored_data is None:
                    encoding, stored_data = encode_full(file_data)
                store.files.put(rel_path, version, stored_data, is_diff=stored_is_diff,
                                content_hash=content_hash, encoding=encoding, size=len(file_data))
                stored_size = len(stored_data)
                manifest["other_files"][rel_path] = _build_file_manifest_entry(entry_ref, mode=current_mode)
                if file_result == "added":
                    files_added += 1
                    files_added_size += stored_size
                elif file_result == "updated":
                    files_updated += 1
                    files_updated_size += stored_size
                else:
                    files_diff += 1
                    files_diff_size += stored_size
                if is_nbt:
                    nbt_files_total += 1
                    if file_result == "added":
                        nbt_files_added += 1
                        nbt_files_added_size += stored_size
                    elif file_result == "updated":
                        nbt_files_updated += 1
                        nbt_files_updated_size += stored_size
                    else:
                        nbt_files_diff += 1
                        nbt_files_diff_size += stored_size
                else:
                    binary_files_total += 1
                    if file_result == "added":
                        binary_files_added += 1
                        binary_files_added_size += stored_size
                    elif file_result == "updated":
                        binary_files_updated += 1
                        binary_files_updated_size += stored_size
                    else:
                        binary_files_diff += 1
                        binary_files_diff_size += stored_size

            if snapshot_kind == 'environment' and (rel_path == 'level.dat' or rel_path.endswith('/level.dat')) \
                    and rel_path not in prev_file_versions:
                folder = 'the environment folder' if rel_path == 'level.dat' else rel_path[:-len('level.dat')]
                print(f"WARNING: {folder} holds a world (it has a level.dat) that the ignore rules do not leave out; "
                      "it is backed up with the environment", file=sys.stderr)
            files_processed += 1
            file_elapsed = perf_counter() - file_start
            files_total_time += file_elapsed
            if file_result == "added":
                files_added_time += file_elapsed
            elif file_result == "updated":
                files_updated_time += file_elapsed
            elif file_result == "diff":
                files_diff_time += file_elapsed
            elif file_result == "unchanged":
                files_unchanged_time += file_elapsed

            if is_nbt:
                nbt_files_time += file_elapsed
                if file_result == "added":
                    nbt_files_added_time += file_elapsed
                elif file_result == "updated":
                    nbt_files_updated_time += file_elapsed
                elif file_result == "diff":
                    nbt_files_diff_time += file_elapsed
                elif file_result == "unchanged":
                    nbt_files_unchanged_time += file_elapsed
            else:
                binary_files_time += file_elapsed
                if file_result == "added":
                    binary_files_added_time += file_elapsed
                elif file_result == "updated":
                    binary_files_updated_time += file_elapsed
                elif file_result == "diff":
                    binary_files_diff_time += file_elapsed
                elif file_result == "unchanged":
                    binary_files_unchanged_time += file_elapsed
        except Exception as e:
            manifest["other_files"][rel_path] = {"_error": str(e)}
        finally:
            if on_other_file_processed is not None:
                on_other_file_processed()
    
    # Track removed files - files that were in previous manifest but not in current world
    if prev_manifest:
        for raw_file_path, ver_info in prev_manifest.get("other_files", {}).items():
            file_path = raw_file_path
            if isinstance(ver_info, dict) and '_error' in ver_info:
                continue
            
            # If file was in previous manifest but not in current, mark as removed
            if file_path not in manifest["other_files"]:
                prev_ver, prev_was_diff, was_removed, _, prev_diff_payload, _ = parse_file_manifest_ref(ver_info)
                if prev_ver is None:
                    continue
                if was_removed:
                    if prev_was_diff and prev_diff_payload is not None:
                        manifest["other_files"][file_path] = f"RD:{prev_diff_payload}"
                    elif prev_was_diff:
                        manifest["other_files"][file_path] = f"RD:{prev_ver}"
                    else:
                        manifest["other_files"][file_path] = f"R:{prev_ver}"
                elif prev_was_diff:
                    if prev_diff_payload is not None:
                        manifest["other_files"][file_path] = f"RD:{prev_diff_payload}"
                    else:
                        manifest["other_files"][file_path] = f"RD:{prev_ver}"
                else:
                    manifest["other_files"][file_path] = f"R:{prev_ver}"
    
    # Update stats
    manifest["stats"] = {
        "total_chunks": chunks_processed,
        "added_chunks": chunks_added,
        "added_chunks_size": chunks_added_size,
        "updated_chunks": chunks_updated,
        "updated_chunks_size": chunks_updated_size,
        "diff_chunks": chunks_diff,
        "diff_chunks_size": chunks_diff_size,
        "unchanged_chunks": chunks_unchanged,
        "total_chunks_time_sec": chunks_total_time,
        "added_chunks_time_sec": chunks_added_time,
        "updated_chunks_time_sec": chunks_updated_time,
        "diff_chunks_time_sec": chunks_diff_time,
        "unchanged_chunks_time_sec": chunks_unchanged_time,
        # Verify-on-write outcomes; 'mismatch' diffs were stored as full versions instead.
        "diff_verify": dict(DIFF_VERIFY_STATS),
        "total_files": files_processed,
        "added_files": files_added,
        "added_files_size": files_added_size,
        "updated_files": files_updated,
        "updated_files_size": files_updated_size,
        "diff_files": files_diff,
        "diff_files_size": files_diff_size,
        "unchanged_files": files_unchanged,
        "total_files_time_sec": files_total_time,
        "added_files_time_sec": files_added_time,
        "updated_files_time_sec": files_updated_time,
        "diff_files_time_sec": files_diff_time,
        "unchanged_files_time_sec": files_unchanged_time,
        "nbt_files_total": nbt_files_total,
        "nbt_files_added": nbt_files_added,
        "nbt_files_added_size": nbt_files_added_size,
        "nbt_files_updated": nbt_files_updated,
        "nbt_files_updated_size": nbt_files_updated_size,
        "nbt_files_diff": nbt_files_diff,
        "nbt_files_diff_size": nbt_files_diff_size,
        "nbt_files_unchanged": nbt_files_unchanged,
        "nbt_files_added_time_sec": nbt_files_added_time,
        "nbt_files_updated_time_sec": nbt_files_updated_time,
        "nbt_files_diff_time_sec": nbt_files_diff_time,
        "nbt_files_unchanged_time_sec": nbt_files_unchanged_time,
        "nbt_files_time_sec": nbt_files_time,
        "binary_files_total": binary_files_total,
        "binary_files_added": binary_files_added,
        "binary_files_added_size": binary_files_added_size,
        "binary_files_updated": binary_files_updated,
        "binary_files_updated_size": binary_files_updated_size,
        "binary_files_diff": binary_files_diff,
        "binary_files_diff_size": binary_files_diff_size,
        "binary_files_unchanged": binary_files_unchanged,
        "binary_files_added_time_sec": binary_files_added_time,
        "binary_files_updated_time_sec": binary_files_updated_time,
        "binary_files_diff_time_sec": binary_files_diff_time,
        "binary_files_unchanged_time_sec": binary_files_unchanged_time,
        "binary_files_time_sec": binary_files_time,
    }
    if chunks_resaved:  # (only then, to keep every manifest small)
        manifest["stats"]["resaved_chunks"] = chunks_resaved
        manifest["stats"]["resaved_chunks_size"] = chunks_resaved_size

    store.flush_pending_writes()
    
    # Write manifest with timestamp_version filename.
    # Manifest size depends on the stats we embed, so iterate until the stored
    # size converges on the actual on-disk size.
    manifest_path = store.create_snapshot_path(version)
    regions_data = manifest.pop("regions")
    other_files_data = manifest.pop("other_files")
    region_errors = {k: v for k, v in regions_data.items() if isinstance(v, dict) and "_error" in v}
    if (prev_manifest is not None and isinstance(prev_manifest.get("payload_file"), str)
            and regions_data == prev_manifest.get("regions") and other_files_data == prev_manifest.get("other_files")):
        # Nothing changed since the previous snapshot: share its payload file.
        payload_file, payload_size, payload_delta_of = (
            prev_manifest["payload_file"], 0, prev_manifest.get("payload_delta_of"))
    else:
        payload_file, payload_size, payload_delta_of = _write_snapshot_payload(
            store, manifest_path, regions_data, other_files_data, _payload_base_for_next(store, prev_version))
    manifest["payload_file"] = payload_file
    manifest["payload_format"] = "json.gz"
    if payload_delta_of is not None:
        manifest["payload_delta_of"] = payload_delta_of
    manifest["regions_count"] = len(regions_data)
    manifest["other_files_count"] = len(other_files_data)
    manifest_write_start = perf_counter()
    previous_size = -1
    temp_manifest_path = manifest_path.with_name(manifest_path.name + ".tmp")
    for _ in range(6):
        manifest["stats"]["manifest_payload_size"] = payload_size
        manifest["stats"]["manifest_write_time_sec"] = perf_counter() - manifest_write_start
        manifest["stats"]["snapshot_total_time_sec"] = perf_counter() - snapshot_start
        with open(temp_manifest_path, 'w') as f:
            json.dump(manifest, f, separators=(',', ':'))
        os.replace(temp_manifest_path, manifest_path)
        manifest_main_size = manifest_path.stat().st_size
        manifest["stats"]["manifest_main_size"] = manifest_main_size
        manifest["stats"]["manifest_size"] = manifest_main_size + payload_size
        if manifest_main_size == previous_size:
            break
        previous_size = manifest_main_size
    
    # Check for region errors
    if region_errors:
        if not verbose:
            # Always show region errors, even in non-verbose mode, as this indicates backup failure
            print(f"ERROR: Backup failed for {len(region_errors)} region(s):", file=sys.stderr)
            for region_key, error_dict in region_errors.items():
                print(f"  {region_key}: {error_dict['_error']}", file=sys.stderr)
            if chunks_processed == 0:
                print("CRITICAL ERROR: No chunks were stored. This backup is INVALID.", file=sys.stderr)
        if verbose or len(region_errors) > 0:
            print(file=sys.stderr)
            print(f"WARNING: Backup has {len(region_errors)} region(s) with errors:", file=sys.stderr)
            for region_key, error_dict in region_errors.items():
                print(f"  {region_key}: {error_dict['_error']}", file=sys.stderr)
            print(f"Snapshot version {version} is incomplete and should not be relied upon.", file=sys.stderr)
    
    if verbose:
        print(file=sys.stderr)
        if region_errors:
            print(f"{build_snapshot_created_label(manifest, with_errors=True)}: version {version}", file=sys.stderr)
            if chunks_processed == 0:
                print("CRITICAL ERROR: No chunks were stored. This backup is INVALID.", file=sys.stderr)
        else:
            print(f"{build_snapshot_created_label(manifest)}: version {version}", file=sys.stderr)
        for line in build_snapshot_stats_lines(manifest):
            print(line, file=sys.stderr)
    
    return version


def _by_chunk_index(entries: Dict[str, Any]) -> Dict[str, Any]:
    """entries ordered by chunk index (x + 32 z), as manifests list them."""
    from .volatile_fields import chunk_index
    return {coord: entries[coord] for coord in sorted(entries, key=chunk_index)}


def _resaved_values(store: BackupStoreV2, region_key: str, x: int, z: int, version: int,
                    raw_blob: bytes) -> Optional[Dict[str, int]]:
    """The chunk's LastUpdate/InhabitedTime if it differs from stored version `version` in
    nothing else, else None. The stored version's two values come from its diffs (or its
    full version); with them written in, the chunk must hash exactly to the stored version."""
    from .hashing import decompress_chunk_blob
    from . import volatile_fields

    raw = decompress_chunk_blob(raw_blob)
    located = volatile_fields.locate(raw)
    if located is None:
        return None
    stored = volatile_fields.stored_values(store, region_key, x, z, version, located.prefix)
    if stored is None:
        return None
    values, full_raw = stored
    if set(values) != set(located.values):
        return None
    patched = volatile_fields.patch(raw, located, values)
    if full_raw is not None:
        same = patched == full_raw
    else:
        expected = store.chunks.get_content_hash(region_key, x, z, version)
        same = expected is not None and content_hash_bytes(patched) == expected
    return dict(located.values) if same else None


class RegionChunkFinisher:
    """Turns stored chunk blobs back into what the world held (store format 5): writes a
    re-saved chunk's LastUpdate/InhabitedTime back, and splits an oversized chunk into its
    region-file entry and the contents of its .mcc file."""

    def __init__(self, store: BackupStoreV2, region_key: str, entry: Any):
        entry = entry if isinstance(entry, dict) else {}
        volatile = entry.get(REGION_VOLATILE_KEY)
        external = entry.get(REGION_EXTERNAL_KEY)
        self.store = store
        self.region_key = region_key
        self.volatile = volatile if isinstance(volatile, dict) else {}
        self.external = set(external) if isinstance(external, list) else set()
        self._rows: Dict[int, Dict[int, Dict[str, int]]] = {}

    def volatile_values(self, coord: str) -> Optional[Dict[str, int]]:
        """The chunk's recorded values, or None if it has none; ValueError if they are lost."""
        from .volatile_fields import chunk_index, decode_row
        version = self.volatile.get(coord)
        if version is None:
            return None
        if version not in self._rows:
            row = self.store.chunk_volatile.get(self.region_key, int(version))
            if row is None:
                raise ValueError(f"saved LastUpdate/InhabitedTime row v{version} is missing")
            self._rows[version] = decode_row(row)
        values = self._rows[version].get(chunk_index(coord))
        if values is None:
            raise ValueError(f"saved LastUpdate/InhabitedTime row v{version} has no entry for chunk {coord}")
        return values

    def finish(self, coord: str, blob: bytes) -> Tuple[bytes, Optional[bytes]]:
        """(region-file blob, .mcc contents or None) for a stored chunk blob."""
        values = self.volatile_values(coord)
        if values is not None:
            from .chunk_diff import compress_chunk_payload
            from .hashing import decompress_chunk_blob
            from . import volatile_fields
            raw = decompress_chunk_blob(blob)
            located = volatile_fields.locate(raw)
            if located is None:
                raise ValueError(f"chunk {coord} has no LastUpdate/InhabitedTime to restore")
            rebuilt = compress_chunk_payload(volatile_fields.patch(raw, located, values), blob[4] & 0x7F)
            if rebuilt is None:
                raise ValueError(f"chunk {coord} uses unsupported compression type {blob[4] & 0x7F}")
            blob = rebuilt
        if coord in self.external:
            return struct.pack('>I', 1) + bytes((blob[4] | 0x80,)), blob[5:]
        return blob, None


def _get_chunk_chain_v2(
    store: BackupStoreV2,
    region_path: str,
    cx: int,
    cz: int,
    version: int
):
    """Return (full base blob, diffs oldest first) needed to rebuild a chunk version,
    or None if the chain is broken."""
    chain = _get_chunk_chain_with_versions(store, region_path, cx, cz, version)
    return None if chain is None else chain[:2]


def _describe_chain(versions: List[int]) -> str:
    """'full v3 + diffs v5, v7': which stored versions a rebuild used (for error messages)."""
    text = f"full v{versions[0]}"
    if len(versions) > 1:
        text += (" + diffs " if len(versions) > 2 else " + diff ") + ", ".join(f"v{v}" for v in versions[1:])
    return text


def _get_chunk_chain_with_versions(store: BackupStoreV2, region_path: str, cx: int, cz: int, version: int):
    """Like _get_chunk_chain_v2, plus the stored versions read (base first). A diff that
    cannot be read raises ValueError naming its version."""
    from .chunk_diff import deserialize_diff

    diff_chain = []
    versions = []
    current_version = version
    visited_versions = set()
    while True:
        if current_version in visited_versions:
            return None
        visited_versions.add(current_version)

        chunk_data = store.chunks.get(region_path, cx, cz, current_version)
        if chunk_data is None:
            return None
        versions.append(current_version)
        if not store.chunks.is_diff(region_path, cx, cz, current_version):
            return chunk_data, list(reversed(diff_chain)), list(reversed(versions))

        try:
            diff = deserialize_diff(chunk_data)
        except Exception as e:
            raise ValueError(f"stored diff v{current_version} cannot be read (damaged): {e}") from e
        diff_chain.append(diff)
        # Preferred path: explicit base version encoded in diff metadata.
        prev_version = None
        if isinstance(diff.base_hash, str) and ':' in diff.base_hash:
            try:
                prev_version = int(diff.base_hash.rsplit(':', 1)[1])
            except ValueError:
                prev_version = None
        # Fallback to legacy linear predecessor when metadata is missing.
        if prev_version is None:
            prev_version = store.chunks.get_previous_version(region_path, cx, cz, current_version)
        if prev_version is None:
            return None
        current_version = prev_version


def _get_chunk_blob_v2(
    store: BackupStoreV2,
    region_path: str,
    cx: int,
    cz: int,
    version: int
) -> Optional[bytes]:
    """
    Get a chunk blob, restoring from diff chain if necessary. A rebuilt diff must match
    its recorded content hash (stored diffs may carry no checksum of their own).
    """
    try:
        chain = _get_chunk_chain_with_versions(store, region_path, cx, cz, version)
    except ValueError as e:
        print(f"Error restoring chunk {region_path}:{cx},{cz} v{version}: {e}", file=sys.stderr)
        return None
    if chain is None:
        print(f"Error restoring chunk {region_path}:{cx},{cz} v{version}: missing from the store or its diff chain is broken",
              file=sys.stderr)
        return None
    base_blob, diffs, versions = chain
    if not diffs:
        return base_blob
    try:
        from .chunk_diff import rebuild_chunk_raw, compress_chunk_payload
        from .hashing import decompress_chunk_blob

        base_raw = decompress_chunk_blob(base_blob)
        if not base_raw:
            return None
        # Apply the whole chain to one decoded base (oldest first), then recompress
        # exactly as Minecraft does.
        raw = rebuild_chunk_raw(base_raw, diffs)
        expected = store.chunks.get_content_hash(region_path, cx, cz, version)
        if expected is not None and content_hash_bytes(raw) != expected:
            print(f"Error restoring chunk {region_path}:{cx},{cz} v{version}: rebuilt from {_describe_chain(versions)}, "
                  f"does not match the hash recorded for v{version} (one of these stored versions is damaged)",
                  file=sys.stderr)
            return None
        return compress_chunk_payload(raw, base_blob[4])
    except Exception as e:
        print(f"Error restoring chunk {region_path}:{cx},{cz} v{version}: cannot be rebuilt from "
              f"{_describe_chain(versions)} (one of these stored versions is damaged): {e}", file=sys.stderr)
        return None


def _chunk_content_hash(blob: bytes) -> Optional[bytes]:
    """content_hash_bytes() of a chunk blob's uncompressed NBT."""
    from .hashing import decompress_chunk_blob
    raw = decompress_chunk_blob(blob)
    return content_hash_bytes(raw) if raw is not None else None


def _chunk_payload_equal(blob_a: bytes, blob_b: bytes) -> bool:
    """True if two chunk blobs hold byte-identical uncompressed NBT."""
    from .hashing import decompress_chunk_blob
    raw_a = decompress_chunk_blob(blob_a)
    return raw_a is not None and raw_a == decompress_chunk_blob(blob_b)


def _append_diff(store: BackupStoreV2, path: str, base_version: int, data: bytes,
                 diff_threshold: float) -> Optional[bytes]:
    """An append diff of data against a stored version of the same file, if data is that
    version with bytes added at the end (a growing log) and the diff is small enough."""
    if store.files.is_large_version(path, base_version):
        return None
    base_size = store.files.get_size(path, base_version)
    if base_size is None:
        # A version stored before format 8: compare its bytes.
        base = _resolve_file_diff(store, path, base_version)
        if base is None or len(data) <= len(base) or not data.startswith(base):
            return None
        base_size = len(base)
    elif len(data) <= base_size or content_hash_bytes(data[:base_size]) != store.files.get_content_hash(path, base_version):
        return None
    diff = encode_append(base_version, data[base_size:])
    return diff if len(diff) < len(data) * diff_threshold else None


# An append diff is not based on a version with a chain this long or longer.
MAX_FILE_CHAIN = 1024


def _file_diff_base(path: str, diff_data: bytes) -> Optional[Tuple[str, int]]:
    """(path, version) of a stored file diff's base: an append diff names it, an NBT diff
    names a version of the same file. Raises ValueError if the diff cannot be read."""
    if is_append(diff_data):
        base_path, base_version, _ = append_base(diff_data, path)
        return base_path, base_version
    from .chunk_diff import deserialize_diff
    base_ref = deserialize_diff(diff_data).base_hash
    if isinstance(base_ref, str) and ':' in base_ref:
        return path, int(base_ref.rsplit(':', 1)[1])
    return None


def _file_chain_length(store: BackupStoreV2, path: str, version: int) -> int:
    """The number of stored versions a restore of a file version reads (MAX_FILE_CHAIN + 1
    if more, or if the chain is broken)."""
    for length in range(1, MAX_FILE_CHAIN + 1):
        if not store.files.is_diff(path, version):
            return length
        data = store.files.get(path, version)
        try:
            base = None if data is None else _file_diff_base(path, data)
        except Exception:
            base = None
        if base is None:
            break
        path, version = base
    return MAX_FILE_CHAIN + 1


def _resolve_file_diff(
    store: BackupStoreV2,
    path: str,
    version: int
) -> Optional[bytes]:
    """
    Resolve a file from diff chain if necessary.
    Returns the fully reconstructed file data.
    """
    data = store.files.get(path, version)
    if data is None:
        return None
    if store.files.is_large_version(path, version):
        raise ValueError(f"{path} v{version} is a large file's: read it with iter_file_version")
    
    if not store.files.is_diff(path, version):
        return data
    
    from .chunk_diff import deserialize_diff, apply_nbt_file_diff
    
    # Collect the chain: NBT diffs, and the bytes append diffs added (an append diff may be
    # based on another file's version).
    diff_chain = []
    current_path, current_version = path, version
    while store.files.is_diff(current_path, current_version):
        diff_data = store.files.get(current_path, current_version)
        if diff_data is None or len(diff_chain) > 100000:
            return None
        if is_append(diff_data):
            current_path, current_version, pos = append_base(diff_data, current_path)
            diff_chain.append(inflate(diff_data[pos:]))
            continue
        diff = deserialize_diff(diff_data)
        diff_chain.append(diff)
        if not (isinstance(diff.base_hash, str) and ':' in diff.base_hash):
            return None
        current_version = int(diff.base_hash.rsplit(':', 1)[1])
    
    # The full version the chain starts from
    if store.files.is_parts(current_path, current_version):
        return None
    base_data = store.files.get(current_path, current_version)
    if base_data is None:
        return None
    
    try:
        # Apply diffs in order (oldest first); appended bytes are joined once, not copied
        # again for every step.
        result = bytearray(base_data)
        for diff in reversed(diff_chain):
            if isinstance(diff, bytes):  # an append diff's bytes
                result += diff
                continue
            applied = apply_nbt_file_diff(bytes(result), diff)
            if applied is None:
                return None
            result = bytearray(applied)
        result_data = bytes(result)
        expected = store.files.get_content_hash(path, version)
        if expected is not None and content_hash_bytes(result_data) != expected:
            return None
        return result_data
        
    except Exception:
        return None


def _other_path_append(store: BackupStoreV2, path: str, data: bytes, candidates: List[Tuple[str, int]],
                       diff_threshold: float) -> Optional[Tuple[bytes, int]]:
    """An append diff of data against another file's version (candidates: the previous
    snapshot's files in the same folder), if data is that version with bytes added: a log
    renamed on a restart. The longest such version is chosen; its hash must match the first
    bytes of data, then its bytes. Returns (diff, base version)."""
    found = []
    for other, other_version in candidates:
        if other == path:
            continue
        size = store.files.get_size(other, other_version)
        if size is not None and MIN_OTHER_APPEND_SIZE <= size <= len(data):
            found.append((-size, other, other_version))
    for negative_size, other, other_version in sorted(found):
        size = -negative_size
        if content_hash_bytes(data[:size]) != store.files.get_content_hash(other, other_version) \
                or _file_chain_length(store, other, other_version) >= MAX_FILE_CHAIN:
            continue
        base = _resolve_file_diff(store, other, other_version)
        if base is None or data[:size] != base:
            continue
        diff = encode_append_other(other, other_version, data[size:])
        return (diff, other_version) if len(diff) < len(data) * diff_threshold else None
    return None


def _large_version_pieces(store: BackupStoreV2, path: str, version: int):
    """A large file's version (BackupStoreV2.FileStore.is_large_version) as pieces: the parts
    of the version its append diffs are based on, then the bytes each added."""
    appended = []
    current = version
    while store.files.is_diff(path, current):
        data = store.files.get(path, current)
        if data is None or not is_append(data) or append_base(data, path)[0] != path or len(appended) > 100000:
            raise ValueError(f"{path} v{version}: missing from the store or its diff chain is broken")
        current, piece = decode_append(data)
        appended.append(piece)
    keys = store.files.get(path, current)
    if keys is None or not store.files.is_parts(path, current):
        raise ValueError(f"{path} v{version}: missing from the store or its diff chain is broken")
    yield from iter_stored(store.files, path, keys)
    yield from reversed(appended)


def iter_file_version(store: BackupStoreV2, path: str, version: int):
    """A stored file version's bytes, piece by piece: a large file's are never held whole, and
    raise ValueError at the end if they do not match the recorded hash. Other files are
    rebuilt whole (_resolve_file_diff)."""
    if not store.files.is_large_version(path, version):
        data = _resolve_file_diff(store, path, version)
        if data is None:
            raise ValueError(f"{path} v{version}: missing from the store or its diff chain is broken")
        yield data
        return
    hasher = PartHasher()
    for piece in _large_version_pieces(store, path, version):
        hasher.update(piece)
        yield piece
    expected = store.files.get_content_hash(path, version)
    if expected is not None and large_content_hash(hasher.finish()) != expected:
        raise ValueError(f"{path} v{version}: rebuilt bytes do not match the recorded hash (damaged)")


def large_version_keys(store: BackupStoreV2, path: str, version: int) -> bytes:
    """A large file version's parts' keys, from its rebuilt bytes (its recorded hash is the
    content_hash of them), for verify --deep."""
    hasher = PartHasher()
    for piece in _large_version_pieces(store, path, version):
        hasher.update(piece)
    return hasher.finish()


def load_snapshot_v2(store: BackupStoreV2, version: int, include_payload: bool = True) -> Dict[str, Any]:
    """Load a snapshot manifest by version number."""
    manifest = _load_snapshot_manifest(store, version)
    if include_payload:
        payload = _load_snapshot_payload(store, manifest)
        payload = _normalize_snapshot_payload_keys(payload, manifest.get('keys_exact') is True)
        manifest["regions"] = payload.get("regions", {})
        manifest["other_files"] = payload.get("other_files", {})
    return manifest


# Metadata that list --json shows for each snapshot (the mods' info command reads it).
LISTED_METADATA = ("note", "initiated_by", "source_size", "linked_environment_snapshot_version",
                   "linked_world_snapshot_version")


def list_snapshots_v2(store: BackupStoreV2, verbose: bool = False) -> List[Dict[str, Any]]:
    """List all snapshots in the store."""
    snapshots = []
    
    for version in store.list_snapshot_versions():
        try:
            manifest = load_snapshot_v2(store, version, include_payload=verbose)
            stats = manifest.get("stats", {})
            
            new_chunks_size = stats.get("added_chunks_size", 0) + stats.get("updated_chunks_size", 0)
            diff_chunks_size = stats.get("diff_chunks_size", 0)
            # Support both old and new stat names
            new_files_size = (stats.get("added_files_size", 0) + stats.get("updated_files_size", 0) +
                              stats.get("new_files_size", 0))  # old name fallback
            diff_files_size = stats.get("diff_files_size", 0)
            manifest_size = stats.get("manifest_size", 0)
            total_new_size = new_chunks_size + diff_chunks_size + new_files_size + diff_files_size + manifest_size
            
            info = {
                "version": version,
                "name": manifest.get("name"),
                "snapshot_kind": manifest.get("snapshot_kind", "world"),
                "world_name": manifest.get("world_name"),
                "created_at": manifest.get("created_at"),
                "minecraft_version": manifest.get("minecraft_version"),
                "enable_diffs": manifest.get("enable_diffs", False),
                "chunks": stats.get("total_chunks", 0),
                "added_chunks": stats.get("added_chunks", 0),
                "updated_chunks": stats.get("updated_chunks", 0),
                "diff_chunks": stats.get("diff_chunks", 0),
                "unchanged_chunks": stats.get("unchanged_chunks", 0),
                "resaved_chunks": stats.get("resaved_chunks", 0),
                "files": stats.get("total_files", 0),
                "added_files": stats.get("added_files", stats.get("new_files", 0)),  # old name fallback
                "updated_files": stats.get("updated_files", 0),
                "diff_files": stats.get("diff_files", 0),
                "unchanged_files": stats.get("unchanged_files", 0),
                "new_chunks_size": new_chunks_size,
                "diff_chunks_size": diff_chunks_size,
                "new_files_size": new_files_size,
                "diff_files_size": diff_files_size,
                "manifest_size": manifest_size,
                "total_new_size": total_new_size,
                "environment_files": None,
                "environment_total_new_size": None,
            }

            metadata = manifest.get("metadata") if isinstance(manifest.get("metadata"), dict) else {}
            for key in LISTED_METADATA:
                info[key] = metadata.get(key)
            info["chunk_range"] = manifest.get("chunk_range")
            environment_store_path = metadata.get("linked_environment_store")
            environment_version = metadata.get("linked_environment_snapshot_version")
            if (
                manifest.get("snapshot_kind", "world") == "world"
                and isinstance(environment_store_path, str)
                and environment_store_path
                and environment_version is not None
            ):
                try:
                    linked_store = BackupStoreV2(Path(environment_store_path))
                    try:
                        linked_manifest = load_snapshot_v2(linked_store, int(environment_version), include_payload=False)
                    finally:
                        linked_store.close()
                    linked_stats = linked_manifest.get("stats", {})
                    linked_total_new_size = (
                        linked_stats.get("added_files_size", 0)
                        + linked_stats.get("updated_files_size", 0)
                        + linked_stats.get("diff_files_size", 0)
                        + linked_stats.get("manifest_size", 0)
                    )
                    info["environment_files"] = linked_stats.get("total_files", 0)
                    info["environment_total_new_size"] = linked_total_new_size
                except Exception:
                    pass
            if verbose:
                info["manifest"] = manifest
            snapshots.append(info)
        except Exception as e:
            snapshots.append({
                "version": version,
                "error": str(e),
            })
    
    return snapshots
