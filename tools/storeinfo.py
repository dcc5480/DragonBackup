"""Reading a store's snapshot manifests (plain JSON; docs/java-engine.md) from tests and tools."""
import gzip
import json
import sqlite3


def manifest(store, version):
    """A snapshot's main manifest (snapshots/<time>_<version>.json)."""
    path, = (store / 'snapshots').glob(f'*_{version}.json')
    return json.loads(path.read_text())


def private(store, version):
    """A snapshot's private data (<store>/private/snapshots/<manifest name>), or {}."""
    main, = (store / 'snapshots').glob(f'*_{version}.json')
    path = store / 'private' / 'snapshots' / main.name
    return json.loads(path.read_text()) if path.exists() else {}


def metadata(store, version):
    """A snapshot's metadata as its owner sees it: with its private data (paths as recorded)."""
    return {**manifest(store, version).get('metadata', {}), **private(store, version)}


def payload(store, version):
    """A snapshot's "regions" and "other_files", with a delta payload applied to its base."""
    def read(name):
        return json.loads(gzip.decompress((store / 'snapshots' / name).read_bytes()))
    data = read(manifest(store, version)['payload_file'])
    base = data.get('delta_of')
    if base is None:
        return {'regions': data.get('regions', {}), 'other_files': data.get('other_files', {})}
    full = read(base)
    regions, files = dict(full.get('regions', {})), dict(full.get('other_files', {}))
    for region, entries in data.get('regions', {}).items():
        if entries is None:
            regions.pop(region, None)
            continue
        merged = dict(regions.get(region, {}))
        for key, value in entries.items():
            if value is None:
                merged.pop(key, None)
            else:
                merged[key] = value
        regions[region] = merged
    for key, value in data.get('other_files', {}).items():
        if value is None:
            files.pop(key, None)
        else:
            files[key] = value
    return {'regions': regions, 'other_files': files}


def stored_paths(store, version):
    """Every path a snapshot holds, in the store itself and in its private section."""
    paths = set()
    part = manifest(store, version).get('metadata', {}).get('private_snapshot')
    for where, number in ((store, version), (store / 'private' / 'store', part)):
        if number is not None:
            entries = payload(where, number)
            paths |= set(entries['regions']) | set(entries['other_files'])
    return paths


ADDED_SIZES = ('added_chunks_size', 'updated_chunks_size', 'diff_chunks_size',
               'added_files_size', 'updated_files_size', 'diff_files_size')


def added_bytes(stats):
    """What a snapshot added to its store, from its manifest's stats."""
    return sum(stats.get(k, 0) for k in ADDED_SIZES)


def added_without_diffs(stats):
    """What it would have added with diffs off: its diffs counted as stored whole (None if not recorded)."""
    if 'diff_chunks_whole_size' not in stats:
        return None
    return (added_bytes(stats) - stats.get('diff_chunks_size', 0) - stats.get('diff_files_size', 0)
            + stats['diff_chunks_whole_size'] + stats.get('diff_files_whole_size', 0))


def diff_savings(store):
    """What diffs saved over a store's snapshots after its first (those recording it): bytes added,
    bytes they would have added with diffs off, and the median snapshot's ratio of the two."""
    added = without = 0
    ratios = []
    for path in sorted((store / 'snapshots').glob('*_*.json'), key=lambda p: int(p.stem.rsplit('_', 1)[1]))[1:]:
        stats = json.loads(path.read_text()).get('stats', {})
        whole = added_without_diffs(stats)
        if whole is None:
            continue
        added += added_bytes(stats)
        without += whole
        if whole:
            ratios.append(added_bytes(stats) / whole)
    ratios.sort()
    return {'added_bytes': added, 'added_without_diffs_bytes': without,
            'median_snapshot_ratio': round(ratios[len(ratios) // 2], 3) if ratios else None}


def unhold(store, *versions):
    """Takes snapshots out of the ones a store and its private section hold (store_meta
    'snapshots', ranges as "0-5,7"), as a backup cut off before its manifest was written, or
    a delete cut short after its manifests went, leaves them: tests and tools that make such a
    store by deleting manifests use this, or the store takes them as lost and keeps their rows."""
    for db_path in (store / 'store.db', store / 'private' / 'store' / 'store.db'):
        if not db_path.exists():
            continue
        db = sqlite3.connect(db_path)
        try:
            row = db.execute("SELECT value FROM store_meta WHERE key = 'snapshots'").fetchone()
            if row is None:
                continue
            held = set()
            for part in filter(None, row[0].split(',')):
                low, _, high = part.partition('-')
                held.update(range(int(low), int(high or low) + 1))
            held.difference_update(versions)
            ranges, run = [], []
            for v in sorted(held) + [None]:
                if run and v is not None and v == run[-1] + 1:
                    run.append(v)
                    continue
                if run:
                    ranges.append(str(run[0]) if len(run) == 1 else f'{run[0]}-{run[-1]}')
                run = [v]
            db.execute("UPDATE store_meta SET value = ? WHERE key = 'snapshots'", (','.join(ranges),))
            db.commit()
        finally:
            db.close()  # with no connection left, SQLite removes the -wal and -shm files
