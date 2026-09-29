#!/usr/bin/env python3
"""Extract a small, committed test corpus of real chunks from the sample test worlds.

For each version it keeps a spread of chunk sizes plus chunks with entities, block
entities and many palette entries, and for world series it keeps chunk pairs
(same coordinates, consecutive snapshots) that actually changed. Output goes to
tests/fixtures/corpus/<label>/ and is used by the CI tests in tests/ci/.

Only throwaway test worlds should be used here: fixtures end up in git.

    python3 tools/build_test_corpus.py
"""
import shutil
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / 'src'))

from mcbackup.hashing import decompress_chunk_blob  # noqa: E402
from mcbackup.nbt import parse_nbt  # noqa: E402
from mcbackup.region import RegionFile  # noqa: E402

TESTS = REPO / 'Sample Worlds' / 'Tests'
OUT = REPO / 'tests' / 'fixtures' / 'corpus'

# label -> list of world snapshot directories (a series when more than one)
SOURCES = {
    '1.12.2': ['1.12.2/Test-1_12_2-0'],
    '1.14.1': ['vanilla-1.14.1/Test-1_14_1-0', 'vanilla-1.14.1/Test-1_14_1-1', 'vanilla-1.14.1/Test-1_14_1-2'],
    '1.16.5': ['1.16.5/Test-1_16_5-0'],
    '1.17.1': ['1.17.1/Test-1_17_1-0'],
    '1.21.11': ['vanilla-1.21.11/ENT-0', 'vanilla-1.21.11/ENT-1'],
}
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
    for region_path in sorted(world.rglob('*.mca')):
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


def main():
    if OUT.exists():
        shutil.rmtree(OUT)
    total = 0
    for label, worlds in SOURCES.items():
        dest = OUT / label
        (dest / 'chunks').mkdir(parents=True)
        last = TESTS / worlds[-1]
        candidates = []
        for rel, x, z, blob in iter_chunks(last):
            if not rel.startswith(('region/', 'DIM-1/region/', 'DIM1/region/', 'entities/', 'poi/')):
                continue
            try:
                candidates.append(((rel, x, z), blob, chunk_features(blob)))
            except Exception:
                continue
        for (rel, x, z), blob in pick_diverse(candidates, CHUNKS_PER_VERSION).items():
            name = f"{rel.replace('/', '_')}_{x}_{z}.bin"
            (dest / 'chunks' / name).write_bytes(blob)
            total += len(blob)

        if len(worlds) > 1:
            (dest / 'pairs').mkdir()
            kept = 0
            for i in range(len(worlds) - 1):
                before = {(rel, x, z): blob for rel, x, z, blob in iter_chunks(TESTS / worlds[i])}
                for rel, x, z, blob in iter_chunks(TESTS / worlds[i + 1]):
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
                path = TESTS / world / rel
                if path.exists():
                    name = f"{world_index}_{rel.replace('/', '_')}"
                    (dest / 'files' / name).write_bytes(path.read_bytes())
                    total += path.stat().st_size
        print(f"{label}: {len(list(dest.rglob('*.bin')))} chunk files, {len(list((dest / 'files').iterdir()))} NBT files")
    print(f"corpus size: {total / 1e6:.2f} MB")


if __name__ == '__main__':
    main()
