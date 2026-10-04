"""Restore a rectangular range of chunks from a snapshot into an existing world, in place.

Chunks outside the range keep their exact bytes (including timestamps); chunks in the
range are replaced by the snapshot's version, or removed if the snapshot has none.
Before any region file is rewritten, the original is copied to a backup folder next to
the world. For 1.17+ worlds the matching entities/ and poi/ chunks are restored too.

Cross-environment safety checks (skipped with force=True):
- a snapshot chunk saved by a newer Minecraft version (higher DataVersion) than the
  target world is refused, because older versions cannot load newer data;
- for 1.7.10-era Forge worlds, the numeric block/item id map (level.dat FML.ItemData)
  must agree on every id both worlds use, otherwise blocks would turn into other blocks.
"""
from __future__ import annotations

import re
import shutil
import struct
import time
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from .hashing import decompress_chunk_blob
from .nbt import decompress_nbt_container, parse_nbt
from .region import RegionFile
from .restore_v2 import RegionFileWriter
from .snapshot_v2 import (
    RegionChunkFinisher,
    _get_chunk_blob_v2,
    _resolve_file_diff,
    load_snapshot_v2,
    parse_chunk_manifest_ref,
    parse_file_manifest_ref,
)
from .store_v2 import BackupStoreV2, normalize_store_key, store_key_to_path

# Folders whose chunks belong together with region/ chunks at the same coordinates.
RELATED_CHUNK_FOLDERS = ('entities', 'poi')


class ChunkRestoreError(RuntimeError):
    pass


class ChunkRestoreRefused(ChunkRestoreError):
    """A safety check failed (newer Minecraft version, conflicting block ids); force=True
    restores anyway. The command line exits with code 3 for these."""


REFUSED_EXIT_CODE = 3


# Region folders of the vanilla dimensions: before Minecraft 26.1, and from 26.1.
DIMENSION_REGION_FOLDERS = {
    'overworld': ('region', 'dimensions/minecraft/overworld/region'),
    'the_nether': ('DIM-1/region', 'dimensions/minecraft/the_nether/region'),
    'the_end': ('DIM1/region', 'dimensions/minecraft/the_end/region'),
}
DIMENSION_ALIASES = {'nether': 'the_nether', 'end': 'the_end'}


def dimension_region_folders(dimension: str) -> Tuple[str, ...]:
    """Region folders (relative to a save folder) that hold a dimension: overworld,
    the_nether, the_end, or a namespaced id such as mymod:mining."""
    namespace, _, name = dimension.rpartition(':')
    name = DIMENSION_ALIASES.get(name, name)
    if namespace in ('', 'minecraft') and name in DIMENSION_REGION_FOLDERS:
        return DIMENSION_REGION_FOLDERS[name]
    return (f'dimensions/{namespace or "minecraft"}/{name}/region',)


def _is_save_folder_name(prefix: str) -> bool:
    return '/' not in prefix and re.fullmatch(r'DIM-?\d+', prefix) is None


def resolve_region_dir(regions, world: Path, dimension: str) -> str:
    """The region folder (store key prefix) that restore_chunks_v2 should use.

    A value containing '/' (or plain 'region') is a folder and used as given. Otherwise it
    names a dimension, found in the snapshot either at the top level or inside one save
    folder of a multi-folder snapshot (Bukkit keeps <world>_nether/DIM-1/region before 26.1).
    """
    if '/' in dimension or dimension == 'region':
        return normalize_store_key(dimension).rstrip('/')
    candidates = dimension_region_folders(dimension)

    def matches(folder: str) -> bool:
        # A prefix is one save folder of a multi-folder snapshot; DIM<n> folders are
        # dimensions of a single save (DIM-1/region is the nether, not an overworld).
        return any(folder == c or (folder.endswith('/' + c) and _is_save_folder_name(folder[:-len(c) - 1]))
                   for c in candidates)

    found = sorted({k.rsplit('/', 1)[0] for k in (normalize_store_key(k) for k in regions) if matches(k.rsplit('/', 1)[0])})
    if not found:
        found = [c for c in candidates if (Path(world) / c).is_dir()]
    if len(found) == 1:
        return found[0]
    if not found:
        raise ChunkRestoreError(f'The snapshot has no chunks of dimension {dimension} (looked for {", ".join(candidates)}); '
                                'give the region folder instead')
    raise ChunkRestoreError(f'Dimension {dimension} is in several world folders ({", ".join(found)}); '
                            'give the region folder instead')


def _level_dat_key(region_dir: str, other_files) -> str:
    """level.dat of the save folder holding region_dir (in a multi-folder snapshot, the
    save folder's own level.dat rather than one at the top)."""
    parts = region_dir.split('/')[:-1]
    keys = {normalize_store_key(k) for k in other_files}
    for i in range(len(parts), 0, -1):
        key = '/'.join(parts[:i] + ['level.dat'])
        if key in keys:
            return key
    return 'level.dat'


def _read_level(data: Optional[bytes]) -> Optional[dict]:
    if not data:
        return None
    raw, _ = decompress_nbt_container(data)
    return parse_nbt(raw, compressed=False)[1]


def _fml_id_map(level: Optional[dict]) -> Dict[int, str]:
    """{numeric id: name} from a Forge 1.7.10 level.dat, or {} for other worlds."""
    items = ((level or {}).get('FML') or {}).get('ItemData') or []
    return {int(entry['V']): str(entry['K']) for entry in items if isinstance(entry, dict) and 'K' in entry and 'V' in entry}


def _data_version(level: Optional[dict]) -> Optional[int]:
    data = (level or {}).get('Data') or {}
    value = data.get('DataVersion')
    return int(value) if value is not None else None


def _chunk_data_version(blob: bytes) -> Optional[int]:
    raw = decompress_chunk_blob(blob)
    if raw is None:
        return None
    value = parse_nbt(raw, compressed=False)[1].get('DataVersion')
    return int(value) if value is not None else None


def _region_keys_for(region_dir: str, chunks: List[Tuple[int, int]], related: bool) -> Dict[str, List[Tuple[int, int]]]:
    """{region store key: [(local x, local z), ...]} for the requested chunk coordinates."""
    base = region_dir.rstrip('/')
    folders = [base]
    if related and base.endswith('region'):
        parent = base[:-len('region')]
        folders += [f'{parent}{name}' for name in RELATED_CHUNK_FOLDERS]
    keys: Dict[str, List[Tuple[int, int]]] = {}
    for folder in folders:
        for cx, cz in chunks:
            key = normalize_store_key(f'{folder}/r.{cx >> 5}.{cz >> 5}.mca')
            keys.setdefault(key, []).append((cx & 31, cz & 31))
    return keys


# A chunk too large for its region file lives in c.<x>.<z>.mcc beside it; its entry's
# compression byte has this bit.
EXTERNAL_CHUNK_FLAG = 0x80
_REGION_NAME = re.compile(r'r\.(-?\d+)\.(-?\d+)\.mc[ar]$')


def _is_external(blob: Optional[bytes]) -> bool:
    return blob is not None and len(blob) > 4 and bool(blob[4] & EXTERNAL_CHUNK_FLAG)


def external_chunk_key(region_key: str, lx: int, lz: int) -> Optional[str]:
    """The store key of the .mcc file for local chunk (lx, lz) of a region, or None."""
    folder, _, name = region_key.rpartition('/')
    m = _REGION_NAME.match(name)
    if not m:
        return None
    cx, cz = int(m.group(1)) * 32 + lx, int(m.group(2)) * 32 + lz
    return (folder + '/' if folder else '') + f'c.{cx}.{cz}.mcc'


def _file_ref_data(store: BackupStoreV2, key: str, ref) -> Optional[bytes]:
    if ref is None:
        return None
    file_version, is_diff, removed, _, _, _ = parse_file_manifest_ref(ref)
    if file_version is None or removed:
        return None
    return _resolve_file_diff(store, key, file_version) if is_diff else store.files.get(key, file_version)


def restore_chunks_v2(
    store: BackupStoreV2,
    version: int,
    world: Path,
    corner1: Tuple[int, int],
    corner2: Tuple[int, int],
    region_dir: str = 'region',
    include_related: bool = True,
    force: bool = False,
    dry_run: bool = False,
    backup_root: Optional[Path] = None,
) -> Dict:
    """Restore chunks corner1..corner2 (chunk coordinates, inclusive) of region_dir.

    Returns a report dict. Raises ChunkRestoreError when a safety check fails.
    """
    world = Path(world)
    manifest = load_snapshot_v2(store, version)
    regions = manifest.get('regions', {})
    x1, x2 = sorted((corner1[0], corner2[0]))
    z1, z2 = sorted((corner1[1], corner2[1]))
    wanted = [(cx, cz) for cx in range(x1, x2 + 1) for cz in range(z1, z2 + 1)]

    # --- safety checks -------------------------------------------------------
    level_key = _level_dat_key(region_dir.rstrip('/'), manifest.get('other_files', {}))
    target_level_path = world / store_key_to_path(level_key)
    target_level = _read_level(target_level_path.read_bytes() if target_level_path.exists() else None)
    snapshot_level = None
    level_ref = manifest.get('other_files', {}).get(level_key)
    if level_ref is not None:
        level_version, is_diff, removed, _, _, _ = parse_file_manifest_ref(level_ref)
        if level_version is not None and not removed:
            data = _resolve_file_diff(store, level_key, level_version) if is_diff else store.files.get(level_key, level_version)
            snapshot_level = _read_level(data)
    problems = []
    target_ids, snapshot_ids = _fml_id_map(target_level), _fml_id_map(snapshot_level)
    conflicts = [(i, snapshot_ids[i], target_ids[i]) for i in snapshot_ids.keys() & target_ids.keys()
                 if snapshot_ids[i] != target_ids[i]]
    if conflicts:
        sample = ', '.join(f'{i}: {a} vs {b}' for i, a, b in conflicts[:5])
        problems.append(f'block/item id maps differ for {len(conflicts)} ids ({sample})')
    target_data_version = _data_version(target_level)

    plan: Dict[str, Dict[Tuple[int, int], Optional[bytes]]] = {}
    # Contents of the .mcc files of oversized chunks stored as chunks (store format 5).
    mcc_plan: Dict[str, Dict[Tuple[int, int], bytes]] = {}
    for key, locals_ in _region_keys_for(region_dir, wanted, include_related).items():
        entry = next((v for k, v in regions.items() if normalize_store_key(k) == key), None)
        if entry is None:  # McRegion worlds (Beta 1.3 - 1.1) use .mcr
            mcr_key = key[:-4] + '.mcr'
            mcr_entry = next((v for k, v in regions.items() if normalize_store_key(k) == mcr_key), None)
            if mcr_entry is not None or (world / store_key_to_path(mcr_key)).exists():
                key, entry = mcr_key, mcr_entry
        region_plan = {}
        finisher = RegionChunkFinisher(store, key, entry)
        for lx, lz in locals_:
            blob = None
            ref = entry.get(f'{lx},{lz}') if isinstance(entry, dict) else None
            if ref is not None:
                chunk_version, _, removed, _, _ = parse_chunk_manifest_ref(ref)
                if chunk_version is not None and not removed:
                    blob = _get_chunk_blob_v2(store, key, lx, lz, chunk_version)
                    if blob is None:
                        raise ChunkRestoreError(f'Could not rebuild {key}:{lx},{lz} from the store')
                    try:
                        blob, mcc_data = finisher.finish(f'{lx},{lz}', blob)
                    except ValueError as e:
                        raise ChunkRestoreError(f'Could not rebuild {key}:{lx},{lz}: {e}') from e
                    if mcc_data is not None:
                        mcc_plan.setdefault(key, {})[(lx, lz)] = mcc_data
                    elif _is_external(blob):
                        mcc_key = external_chunk_key(key, lx, lz)
                        mcc_ref = manifest.get('other_files', {}).get(mcc_key) if mcc_key else None
                        if mcc_ref is None or parse_file_manifest_ref(mcc_ref)[0] is None or parse_file_manifest_ref(mcc_ref)[2]:
                            raise ChunkRestoreError(f'Chunk {key}:{lx},{lz} is stored in an external .mcc file '
                                                    'the snapshot does not have')
                    chunk_dv = _chunk_data_version(blob if mcc_data is None else
                                                   struct.pack('>I', len(mcc_data) + 1) + bytes((blob[4] & 0x7F,)) + mcc_data)
                    if target_data_version is not None and chunk_dv is not None and chunk_dv > target_data_version:
                        problems.append(f'{key}:{lx},{lz} was saved by a newer Minecraft version '
                                        f'(DataVersion {chunk_dv} > world {target_data_version})')
            region_plan[(lx, lz)] = blob
        plan[key] = region_plan
    if problems and not force:
        raise ChunkRestoreRefused('Refusing chunk restore (use --force to override): ' + '; '.join(problems[:10]))

    report = {'chunks_restored': 0, 'chunks_removed': 0, 'regions_written': [], 'warnings': problems,
              'backup_dir': None}
    if dry_run:
        report['chunks_restored'] = sum(1 for p in plan.values() for b in p.values() if b is not None)
        report['chunks_removed'] = sum(1 for p in plan.values() for b in p.values() if b is None)
        return report

    # --- apply ---------------------------------------------------------------
    backup_dir = backup_root or world.parent / f'{world.name}.chunk-restore-backup-{time.strftime("%Y%m%d-%H%M%S")}'
    for key, region_plan in plan.items():
        path = world / store_key_to_path(key)
        timestamps = _snapshot_timestamps(store, regions, key)
        existing: Dict[Tuple[int, int], Tuple[bytes, int]] = {}
        if path.exists():
            (backup_dir / store_key_to_path(key)).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, backup_dir / store_key_to_path(key))
            report['backup_dir'] = str(backup_dir)
            region = RegionFile(path)
            for x in range(32):
                for z in range(32):
                    raw = region.get_chunk_raw(x, z)
                    if raw:
                        existing[(x, z)] = (raw[0] if isinstance(raw, tuple) else raw, region.timestamps[x + z * 32])
        if not existing and all(blob is None for blob in region_plan.values()):
            continue
        writer = RegionFileWriter(path.with_name(path.name + '.tmp'))
        for (x, z), (blob, stamp) in existing.items():
            if (x, z) not in region_plan:
                writer.add_chunk(x, z, blob, timestamp=stamp)
        for (x, z), blob in region_plan.items():
            if blob is None:
                report['chunks_removed'] += (x, z) in existing
                continue
            writer.add_chunk(x, z, blob, timestamp=timestamps[x + z * 32] if timestamps else 0)
            report['chunks_restored'] += 1
        writer.finalize()
        path.with_name(path.name + '.tmp').replace(path)
        _sync_external_chunks(store, world, key, region_plan, manifest.get('other_files', {}), backup_dir, report,
                              mcc_plan.get(key, {}))
        report['regions_written'].append(key)
    return report


def _sync_external_chunks(store, world: Path, key: str, region_plan, other_files, backup_dir: Path, report,
                          mcc_data: Dict[Tuple[int, int], bytes]) -> None:
    """Put each restored chunk's .mcc file in place, or remove a stale one (as Minecraft does
    when it writes a chunk back into the region file). Existing files are backed up. The
    contents come from the chunk itself (store format 5) or, in older stores, from the
    snapshot's copy of the file."""
    for (lx, lz), blob in region_plan.items():
        mcc_key = external_chunk_key(key, lx, lz)
        if mcc_key is None:
            return
        mcc = world / store_key_to_path(mcc_key)
        external = _is_external(blob)
        if mcc.exists():
            (backup_dir / store_key_to_path(mcc_key)).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(mcc, backup_dir / store_key_to_path(mcc_key))
            report['backup_dir'] = str(backup_dir)
            if not external:
                mcc.unlink()
        if external:
            data = mcc_data.get((lx, lz))
            if data is None:
                data = _file_ref_data(store, mcc_key, other_files.get(mcc_key))
            tmp = mcc.with_name(mcc.name + '.tmp')
            tmp.write_bytes(data)
            tmp.replace(mcc)


def _snapshot_timestamps(store: BackupStoreV2, regions: dict, key: str):
    entry = next((v for k, v in regions.items() if normalize_store_key(k) == key), None)
    ref = entry.get('_ts') if isinstance(entry, dict) else None
    table = store.region_timestamps.get(key, ref) if isinstance(ref, int) else None
    return struct.unpack('>1024I', table) if table else None
