#!/usr/bin/env python3
"""Extract a small, committed test corpus of real chunks from the sample test worlds.

For each version it keeps a spread of chunk sizes plus chunks with entities, block
entities and many palette entries, and for world series it keeps chunk pairs
(same coordinates, consecutive snapshots) that actually changed. Output goes to
tests/fixtures/corpus/<label>/ and is used by the CI tests in tests/ci/.

Sources: the worlds Sample Worlds/samples.json names under "corpus" (label -> snapshot folders,
tools/samples.py), and for every other version with a generated series its last two snapshots.
The committed corpus was built from the maintainer's own throwaway vanilla test worlds for
1.12.2, 1.14.1, 1.16.5, 1.17.1 and 1.21.11; without them those versions come from the
generated series. Only throwaway test worlds should be used here: fixtures end up in git.

    python3 tools/build_test_corpus.py          # every version
    python3 tools/build_test_corpus.py 26.3     # only these versions
"""
import shutil
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / 'tools'))

from mcdata.chunks import decompress_chunk_blob  # noqa: E402
from mcdata.nbt import parse_nbt  # noqa: E402
from mcdata.region import RegionFile  # noqa: E402
import samples  # noqa: E402

OUT = REPO / 'tests' / 'fixtures' / 'corpus'

# label -> list of world snapshot directories (a series when more than one)
SOURCES = samples.corpus()
# Region folders kept: the overworld, nether and end, and (from Minecraft 26.1) every
# dimension under dimensions/<namespace>/<name>/.
REGION_PREFIXES = ('region/', 'DIM-1/region/', 'DIM1/region/', 'entities/', 'poi/', 'dimensions/')
SERIES_PREFIXES = ('region/', 'entities/', 'dimensions/minecraft/overworld/region/',
                   'dimensions/minecraft/overworld/entities/')
# Generated 8-snapshot series (tools/harness/generate_series.py): chunks that change in
# several consecutive snapshots are kept across all snapshots so tests exercise
# multi-layer jump-diff chains (diff 3 is based on diff 2, diff 7 on 6 on 4).
GENERATED = REPO / 'Sample Worlds' / 'Generated'
SERIES_CHUNKS_PER_VERSION = 6
CHUNKS_PER_VERSION = 24
PAIRS_PER_SERIES = 16
NBT_FILES = ['level.dat', 'data/raids.dat', 'data/idcounts.dat']


def chunk_features(blob: bytes):
    raw = decompress_chunk_blob(blob)
    _, nbt = parse_nbt(raw, compressed=False)
    level = nbt.get('Level', nbt)
    sections = level.get('Sections', level.get('sections', []))
    palette_max = 0
    if isinstance(sections, list):
        for section in sections:
            if not isinstance(section, dict):
                continue
            palette = section.get('Palette') or (section.get('block_states') or {}).get('palette') or []
            palette_max = max(palette_max, len(palette))
    entities = len(level.get('Entities', []) or [])
    block_entities = len(level.get('TileEntities', level.get('block_entities', [])) or [])
    return len(raw), entities, block_entities, palette_max


def iter_chunks(world: Path):
    for region_path in sorted(list(world.rglob('*.mca')) + list(world.rglob('*.mcr'))):
        region = RegionFile(region_path)
        rel = region_path.relative_to(world).as_posix()
        for x in range(32):
            for z in range(32):
                raw = region.get_chunk_raw(x, z)
                if raw:
                    yield rel, x, z, raw[0] if isinstance(raw, tuple) else raw


def pick_diverse(candidates, limit):
    """candidates: list of (key, blob, features). Keep a spread of interesting chunks."""
    picked = {}

    def take(items, n):
        for key, blob, _ in items[:n]:
            if len(picked) < limit:
                picked.setdefault(key, blob)

    take(sorted(candidates, key=lambda c: -c[2][1]), 4)   # most entities
    take(sorted(candidates, key=lambda c: -c[2][2]), 4)   # most block entities
    take(sorted(candidates, key=lambda c: -c[2][3]), 4)   # largest palettes
    by_size = sorted(candidates, key=lambda c: c[2][0])
    step = max(1, len(by_size) // max(1, limit - len(picked)))
    take(by_size[::step], limit)
    return picked


def world_path(entry) -> Path:
    """SOURCES entries are paths (from samples.json), or 'Generated/...'."""
    return REPO / 'Sample Worlds' / entry if isinstance(entry, str) else entry


def add_generated_only_versions() -> None:
    """Versions with a generated series but no hand-made sample world use the generated one."""
    if not GENERATED.exists():
        return
    for series in sorted(GENERATED.glob('*/series')):
        label = series.parent.name
        snapshots = sorted(series.glob('gen-*'), key=lambda p: int(p.name.split('-')[1]))
        if label not in SOURCES and len(snapshots) >= 2:
            SOURCES[label] = [f'Generated/{label}/series/{snapshots[-2].name}',
                              f'Generated/{label}/series/{snapshots[-1].name}']


def add_generated_series(label: str, dest: Path) -> int:
    """Copy chunks with the most consecutive changes from Generated/<label>/series."""
    series_dir = GENERATED / label / 'series'
    snapshots = sorted(series_dir.glob('gen-*'), key=lambda p: int(p.name.split('-')[1])) if series_dir.exists() else []
    if len(snapshots) < 4:
        return 0
    per_snapshot = [{(rel, x, z): blob for rel, x, z, blob in iter_chunks(s) if rel.startswith(SERIES_PREFIXES)}
                    for s in snapshots]
    common = set.intersection(*(set(chunks) for chunks in per_snapshot))
    scored = []
    for key in common:
        changes = sum(per_snapshot[i][key] != per_snapshot[i + 1][key] for i in range(len(snapshots) - 1))
        if changes >= 3:
            scored.append((changes, key))
    scored.sort(reverse=True)
    out = dest / 'series'
    out.mkdir()
    size = 0
    for _, (rel, x, z) in scored[:SERIES_CHUNKS_PER_VERSION]:
        for i, chunks in enumerate(per_snapshot):
            blob = chunks[(rel, x, z)]
            (out / f"{rel.replace('/', '_')}_{x}_{z}.{i}.bin").write_bytes(blob)
            size += len(blob)
    return size


def main():
    add_generated_only_versions()
    only = set(sys.argv[1:])
    if not only and OUT.exists():
        shutil.rmtree(OUT)
    total = 0
    for label, worlds in SOURCES.items():
        if only and label not in only:
            continue
        dest = OUT / label
        if dest.exists():
            shutil.rmtree(dest)
        (dest / 'chunks').mkdir(parents=True)
        last = world_path(worlds[-1])
        candidates = []
        for rel, x, z, blob in iter_chunks(last):
            if not rel.startswith(REGION_PREFIXES):
                continue
            try:
                candidates.append(((rel, x, z), blob, chunk_features(blob)))
            except Exception:
                continue
        if not candidates:
            # No region chunks (e.g. Alpha's one-file-per-chunk format): covered by the
            # generated series runs instead.
            shutil.rmtree(dest)
            continue
        for (rel, x, z), blob in pick_diverse(candidates, CHUNKS_PER_VERSION).items():
            name = f"{rel.replace('/', '_')}_{x}_{z}.bin"
            (dest / 'chunks' / name).write_bytes(blob)
            total += len(blob)

        if len(worlds) > 1:
            (dest / 'pairs').mkdir()
            kept = 0
            for i in range(len(worlds) - 1):
                before = {(rel, x, z): blob for rel, x, z, blob in iter_chunks(world_path(worlds[i]))}
                for rel, x, z, blob in iter_chunks(world_path(worlds[i + 1])):
                    old = before.get((rel, x, z))
                    if old is None or old == blob or kept >= PAIRS_PER_SERIES * (i + 1):
                        continue
                    base = f"{i}_{rel.replace('/', '_')}_{x}_{z}"
                    (dest / 'pairs' / f'{base}.a.bin').write_bytes(old)
                    (dest / 'pairs' / f'{base}.b.bin').write_bytes(blob)
                    total += len(old) + len(blob)
                    kept += 1

        (dest / 'files').mkdir()
        for world_index, world in enumerate(worlds):
            for rel in NBT_FILES:
                path = world_path(world) / rel
                if path.exists():
                    name = f"{world_index}_{rel.replace('/', '_')}"
                    (dest / 'files' / name).write_bytes(path.read_bytes())
                    total += path.stat().st_size
        total += add_generated_series(label, dest)
        print(f"{label}: {len(list(dest.rglob('*.bin')))} chunk files, {len(list((dest / 'files').iterdir()))} NBT files")
    print(f"corpus size: {total / 1e6:.2f} MB")


if __name__ == '__main__':
    main()
