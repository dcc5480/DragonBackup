"""Reading a store's snapshot manifests (plain JSON; docs/java-engine.md) from tests and tools."""
import gzip
import json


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
    """Every path a snapshot holds, in the store itself and in its private part."""
    paths = set()
    part = manifest(store, version).get('metadata', {}).get('private_snapshot')
    for where, number in ((store, version), (store / 'private' / 'store', part)):
        if number is not None:
            entries = payload(where, number)
            paths |= set(entries['regions']) | set(entries['other_files'])
    return paths
