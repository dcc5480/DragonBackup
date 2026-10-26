#!/usr/bin/env python3
"""Compare diff thresholds: store size and speed for the same worlds at each.

The diff threshold (--diff-threshold, the mods' diffThreshold, 0.5 by default) keeps a
chunk's or file's diff only if it is smaller than that share of the whole; otherwise the
whole is stored. Higher keeps more diffs (smaller stores, longer chains to rebuild), lower
stores more whole versions. For each threshold, WORLD... (snapshots of one world, oldest
first) are backed up in order into a store of their own; the report gives each store's
size, the backup times, the time to restore the newest snapshot and to deep-verify, and
checks that the newest restores exactly. "off" stores everything whole (--disable-diffs).

    python3 tools/threshold_sweep.py W0 W1 W2 ... --thresholds off 0.3 0.5 0.7 0.9 --out tmp/sweep/name

Results: OUT/report.json and OUT/report.txt. The worlds are only read.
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


def cli(*args) -> float:
    start = time.monotonic()
    proc = subprocess.run(java_command() + [str(a) for a in args], env=java_env(), capture_output=True, text=True)
    if proc.returncode != 0:
        raise RuntimeError(f'dragonbackup {" ".join(map(str, args))} failed:\n{proc.stdout[-2000:]}\n{proc.stderr[-2000:]}')
    return time.monotonic() - start


def size(path: Path) -> int:
    return sum(p.stat().st_size for p in sensitive.files(path)) if path.exists() else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('worlds', nargs='+', type=Path)
    parser.add_argument('--thresholds', nargs='+', default=['off', '0.3', '0.5', '0.7', '0.9'])
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    rows = []
    with tempfile.TemporaryDirectory(prefix='dragonbackup-sweep-') as tmp:
        work = Path(tmp)
        for threshold in args.thresholds:
            store = work / f'store-{threshold}'
            option = ['--disable-diffs'] if threshold == 'off' else ['--diff-threshold', threshold]
            times, diffs, whole = [], 0, 0
            for world in args.worlds:
                times.append(cli('--store', store, '-q', 'backup', world.resolve(), '--no-environment', *option))
                stats = manifest(store, len(times) - 1).get('stats', {})
                diffs += (stats.get('diff_chunks') or 0) + (stats.get('diff_files') or 0)
                whole += (stats.get('updated_chunks') or 0) + (stats.get('updated_files') or 0)
            newest = len(times) - 1
            restored = work / 'restored'
            restore_s = cli('--store', store, '-q', 'restore', newest, restored)
            stored = stored_paths(store, newest)
            source = args.worlds[-1].resolve()
            left_out = {p.relative_to(source).as_posix() for p in sensitive.files(source)
                        if p.relative_to(source).as_posix() not in stored}
            problems, _ = compare(source, restored, exact=True, skip=lambda p: p.relative_to(source).as_posix() in left_out)
            shutil.rmtree(restored)
            verify_s = cli('--store', store, '-q', 'verify', 'all', '--deep')
            row = {'threshold': threshold, 'store_bytes': size(store), 'first_backup_s': round(times[0], 1),
                   'incremental_backup_s': round(sum(times[1:]), 1), 'restore_newest_s': round(restore_s, 1),
                   'verify_deep_s': round(verify_s, 1), 'diffs_kept': diffs, 'changed_stored_whole': whole,
                   'newest_exact': not problems}
            rows.append(row)
            print(json.dumps(row), flush=True)
            shutil.rmtree(store)
    (out / 'report.json').write_text(json.dumps({'worlds': [str(w) for w in args.worlds], 'rows': rows}, indent=1))
    lines = ['threshold  store MB  first s  incrementals s  restore newest s  verify s  diffs kept  changed whole  exact']
    lines += [f"{r['threshold']:9} {r['store_bytes'] / 1e6:9.1f} {r['first_backup_s']:8.1f} {r['incremental_backup_s']:15.1f} "
              f"{r['restore_newest_s']:17.1f} {r['verify_deep_s']:9.1f} {r['diffs_kept']:11} {r['changed_stored_whole']:14}  "
              f"{r['newest_exact']}" for r in rows]
    (out / 'report.txt').write_text('\n'.join(lines) + '\n')
    print('\n'.join(lines))
    sys.exit(0 if all(r['newest_exact'] for r in rows) else 1)


if __name__ == '__main__':
    main()
