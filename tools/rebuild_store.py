#!/usr/bin/env python3
"""Rebuild a store with the current engine, snapshot by snapshot, and check it.

Each snapshot of SOURCE (only read) is restored, backed up into a fresh store in the same
order, restored again from that store and compared exactly with the first restore. So a
store written by an older engine (or format) is checked against what the current engine
makes of the same worlds: backup and restore times, the new store's size against the old,
and any snapshot that does not come back byte for byte.

    python3 tools/rebuild_store.py SOURCE_STORE --out tmp/rebuilt/name [--source-cli OLD_CLI_JAR]

A store created before store format 9 is no longer read by the current engine: give
--source-cli the CLI jar of an earlier build (core/build/libs/dragonbackup-cli.jar built at a
commit before the cut, or a mod's config/dragonbackup/cli/ copy) to restore it with that one.

Results: OUT/report.json and OUT/report.txt; the rebuilt store stays in OUT/store unless
--discard-store. Paths the current rules leave out of a backup are not compared.
"""
from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from compare_worlds import compare  # noqa: E402
from java_cli import java_command, java_env  # noqa: E402
import sensitive  # noqa: E402
from storeinfo import manifest, stored_paths  # noqa: E402


def cli(*args, command=None) -> float:
    start = time.monotonic()
    proc = subprocess.run((command or java_command()) + [str(a) for a in args], env=java_env(), capture_output=True, text=True)
    if proc.returncode != 0:
        raise RuntimeError(f'dragonbackup {" ".join(map(str, args))} failed:\n{proc.stdout[-2000:]}\n{proc.stderr[-2000:]}')
    return time.monotonic() - start


def size(path: Path) -> int:
    return sum(p.stat().st_size for p in sensitive.files(path)) if path.exists() else 0


def snapshot_numbers(store: Path) -> list:
    return sorted(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*_*.json'))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('source', type=Path)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--discard-store', action='store_true')
    parser.add_argument('--limit', type=int, help='only the first N snapshots')
    parser.add_argument('--source-cli', type=Path, help="an earlier engine's CLI jar to restore SOURCE with")
    args = parser.parse_args()
    old = None
    if args.source_cli:
        current = java_command()
        old = [current[0], '-jar', str(args.source_cli.resolve())]
    source = args.source.resolve()
    out = args.out.resolve()
    store = out / 'store'
    if store.exists():
        shutil.rmtree(store)
    out.mkdir(parents=True, exist_ok=True)
    rows = []
    numbers = snapshot_numbers(source)[:args.limit]
    with tempfile.TemporaryDirectory(prefix='dragonbackup-rebuild-') as tmp:
        work = Path(tmp)
        for i, n in enumerate(numbers):
            original, again = work / 'original', work / 'again'
            for d in (original, again):
                if d.exists():
                    shutil.rmtree(d)
            restore_old = cli('--store', source, '-q', 'restore', n, original, command=old)
            before = size(store)
            backup = cli('--store', store, '-q', 'backup', original, '--no-environment')
            restore_new = cli('--store', store, '-q', 'restore', i, again)
            stored = stored_paths(store, i)
            left_out = {p.relative_to(original).as_posix() for p in sensitive.files(original)
                        if p.suffix != '.mcc' and p.relative_to(original).as_posix() not in stored}
            problems, _ = compare(original, again, exact=True, skip=lambda p: p.relative_to(original).as_posix() in left_out)
            stats = manifest(store, i).get('stats', {})
            row = {'snapshot': n, 'minecraft': manifest(source, n).get('minecraft_version'), 'world_bytes': size(original),
                   'restore_old_s': round(restore_old, 1), 'backup_s': round(backup, 1), 'restore_new_s': round(restore_new, 1),
                   'store_growth': size(store) - before, 'diff_chunks': stats.get('diff_chunks'),
                   'updated_chunks': stats.get('updated_chunks'), 'added_chunks': stats.get('added_chunks'),
                   'left_out': len(left_out), 'exact': not problems, 'problems': problems[:5]}
            rows.append(row)
            print(json.dumps(row), flush=True)
        verify = cli('--store', store, '-q', 'verify', 'all', '--deep')
    summary = {'source': str(source), 'snapshots': len(rows), 'source_bytes': size(source), 'rebuilt_bytes': size(store),
               'verify_deep_s': round(verify, 1), 'all_exact': all(r['exact'] for r in rows)}
    (out / 'report.json').write_text(json.dumps({'summary': summary, 'rows': rows}, indent=1))
    lines = [json.dumps(summary)] + [
        f"{r['snapshot']:4} {str(r['minecraft']):10} {r['world_bytes'] / 1e6:9.1f} MB  restore {r['restore_old_s']:6.1f} s  "
        f"backup {r['backup_s']:6.1f} s  +{r['store_growth'] / 1e6:8.1f} MB  diff/upd/add {r['diff_chunks']}/{r['updated_chunks']}/"
        f"{r['added_chunks']}  exact {r['exact']}" for r in rows]
    (out / 'report.txt').write_text('\n'.join(lines) + '\n')
    print('\n'.join(lines))
    if args.discard_store:
        shutil.rmtree(store)
    if not summary['all_exact']:
        sys.exit(1)


if __name__ == '__main__':
    main()
