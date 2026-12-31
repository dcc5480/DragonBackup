#!/usr/bin/env python3
"""Compare two world (or game folder) directories at the byte-exact level restores guarantee.

Region files (.mca/.mcr) are compared chunk by chunk on uncompressed NBT bytes plus the
region timestamp table, because restores rewrite the sector layout (--exact compares the
compressed chunk bytes instead, which restores also reproduce). Everything else is
compared byte for byte. Files the backup deliberately skips (session.lock, .DS_Store, ._ files)
are ignored.

    python3 tools/compare_worlds.py ORIGINAL RESTORED
Exit status is 0 when the directories match.
"""
import argparse
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / 'tools'))

from mcdata.chunks import decompress_chunk_blob  # noqa: E402
from mcdata.region import RegionFile  # noqa: E402
import sensitive  # noqa: E402

IGNORED_NAMES = {'session.lock', '.DS_Store', 'Thumbs.db'}
REGION_SUFFIXES = {'.mca', '.mcr'}


def _chunks(path: Path, exact: bool = False):
    region = RegionFile(path)
    result = {}
    for x in range(32):
        for z in range(32):
            raw = region.get_chunk_raw(x, z)
            if raw:
                blob = raw[0] if isinstance(raw, tuple) else raw
                # An oversized chunk's entry points at its .mcc file, compared as a file.
                result[(x, z)] = blob if exact or blob[4] & 0x80 else decompress_chunk_blob(blob)
    return result


def compare_region(a: Path, b: Path, exact: bool = False):
    if RegionFile(a).find_damage():  # backed up and restored as an ordinary file
        return ([] if a.read_bytes() == b.read_bytes() else ['bytes differ']), 0
    problems = []
    head_a, head_b = a.read_bytes()[:8192], b.read_bytes()[:8192]
    if len(head_a) != len(head_b):
        problems.append(f'size class differs ({a.stat().st_size} vs {b.stat().st_size} bytes)')
    elif head_a[4096:8192] != head_b[4096:8192]:
        problems.append('timestamp table differs')
    chunks_a, chunks_b = _chunks(a, exact), _chunks(b, exact)
    for coord in sorted(set(chunks_a) | set(chunks_b)):
        if coord not in chunks_b:
            problems.append(f'chunk {coord} missing')
        elif coord not in chunks_a:
            problems.append(f'chunk {coord} extra')
        elif chunks_a[coord] != chunks_b[coord]:
            problems.append(f'chunk {coord} ' + ('compressed bytes differ' if exact else 'NBT differs'))
    return problems, len(chunks_a)


def compare(original: Path, restored: Path, max_report: int = 20, exact: bool = False, skip=None):
    """skip(path) -> bool leaves out original files the backup excluded on purpose."""
    def files(root, skip=None):
        return {p.relative_to(root) for p in sensitive.files(root)
                if p.name not in IGNORED_NAMES and not p.name.startswith('._') and not (skip and skip(p))}

    files_a, files_b = files(original, skip), files(restored)
    problems = [f'missing: {p}' for p in sorted(files_a - files_b)]
    problems += [f'extra: {p}' for p in sorted(files_b - files_a)]
    chunk_count = region_count = other_count = 0
    for rel in sorted(files_a & files_b):
        a, b = original / rel, restored / rel
        if rel.suffix in REGION_SUFFIXES:
            region_count += 1
            region_problems, n = compare_region(a, b, exact)
            chunk_count += n
            problems += [f'{rel}: {msg}' for msg in region_problems]
        else:
            other_count += 1
            if a.read_bytes() != b.read_bytes():
                problems.append(f'{rel}: bytes differ')
    summary = (f'{region_count} region files ({chunk_count} chunks), {other_count} other files, '
               f'{len(problems)} difference(s)')
    return problems, summary


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('original', type=Path)
    parser.add_argument('restored', type=Path)
    parser.add_argument('--max-report', type=int, default=20)
    parser.add_argument('--exact', action='store_true', help='compare compressed chunk bytes, not uncompressed NBT')
    args = parser.parse_args()
    problems, summary = compare(args.original, args.restored, exact=args.exact)
    for line in problems[:args.max_report]:
        print('  ' + line)
    if len(problems) > args.max_report:
        print(f'  ... {len(problems) - args.max_report} more')
    print(('MATCH: ' if not problems else 'DIFFERENT: ') + summary)
    sys.exit(0 if not problems else 1)


if __name__ == '__main__':
    main()
