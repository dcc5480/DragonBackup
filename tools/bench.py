#!/usr/bin/env python3
"""Benchmark backup/validate/restore speed and store size on sample world series.

Each series is a list of sequential copies of one world. Every snapshot is backed up
into a fresh store, then the last snapshot is validated and restored. Run it against
two source trees to compare before/after a change:

    python3 tools/bench.py --src src --out tmp/bench-new.json
    python3 tools/bench.py --src /path/to/baseline/src --out tmp/bench-old.json
    python3 tools/bench.py --compare tmp/bench-old.json tmp/bench-new.json
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TESTS = REPO / 'Sample Worlds' / 'Tests'

SERIES = {
    'vanilla-1.14.1': ['vanilla-1.14.1/Test-1_14_1-0', 'vanilla-1.14.1/Test-1_14_1-1', 'vanilla-1.14.1/Test-1_14_1-2'],
    'flat-1.14.1': ['vanilla-1.14.1-flat/Flat-1_14_1-0', 'vanilla-1.14.1-flat/Flat-1_14_1-1', 'vanilla-1.14.1-flat/Flat-1_14_1-2'],
    'vanilla-1.21.11': ['vanilla-1.21.11/ENT-0', 'vanilla-1.21.11/ENT-1'],
    'flat-1.21.11': ['vanilla-1.21.11-flat/Flat-1_21_11-0', 'vanilla-1.21.11-flat/Flat-1_21_11-1', 'vanilla-1.21.11-flat/Flat-1_21_11-2'],
    'lotr-1710': ['lotr-1710/2026RestartForFun-1', 'lotr-1710/2026RestartForFun-2'],
}
# Generated 8-snapshot series (tools/harness/generate_series.py); these exercise
# multi-layer diff chains and are the main measure of incremental diff size.
for _version in ('1.7.10', '1.12.2', '1.14.1', '1.16.5', '1.18.2', '1.21.11'):
    SERIES[f'gen-{_version}'] = [f'../Generated/{_version}/series/gen-{i}' for i in range(8)]
SERIES['gen-long-1.21.11'] = [f'../Generated/1.21.11/long/gen-{i}' for i in range(32)]
DEFAULT_SERIES = ['vanilla-1.14.1', 'vanilla-1.21.11', 'gen-1.7.10', 'gen-1.12.2', 'gen-1.14.1',
                  'gen-1.16.5', 'gen-1.18.2', 'gen-1.21.11']


def dir_size(path: Path) -> int:
    return sum(p.stat().st_size for p in path.rglob('*') if p.is_file())


def run(src: Path, args, log):
    env = dict(os.environ, PYTHONPATH=str(src))
    start = time.perf_counter()
    proc = subprocess.run([sys.executable, '-m', 'dragonbackup', *args], env=env,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    elapsed = time.perf_counter() - start
    log.write(f"$ dragonbackup {' '.join(args)}\n{proc.stdout}\n")
    if proc.returncode != 0:
        raise RuntimeError(f"dragonbackup {args[:3]} failed ({proc.returncode}); see log")
    return elapsed


def bench_series(src: Path, name: str, work: Path, log):
    store = work / f'store-{name}'
    world = work / 'world' / name
    result = {'backup_s': [], 'store_bytes': []}
    for snapshot_dir in SERIES[name]:
        # Back up a clone at a fixed path so the world name stays constant.
        if world.exists():
            shutil.rmtree(world)
        world.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(['cp', '-c', '-R', str(TESTS / snapshot_dir), str(world)], check=True)
        result['backup_s'].append(run(src, ['-q', '--store', str(store), 'backup', str(world), '--no-environment'], log))
        result['store_bytes'].append(dir_size(store))
    last = len(SERIES[name]) - 1
    result['validate_s'] = run(src, ['-q', '--store', str(store), 'validate', str(last), str(world)], log)
    out = work / f'restore-{name}'
    result['restore_s'] = run(src, ['-q', '--store', str(store), 'restore', str(last), str(out)], log)
    shutil.rmtree(out, ignore_errors=True)
    shutil.rmtree(world, ignore_errors=True)
    shutil.rmtree(store, ignore_errors=True)
    return result


def compare(old_path, new_path):
    old, new = json.loads(Path(old_path).read_text()), json.loads(Path(new_path).read_text())
    print('incr. KB = bytes added by snapshots after the first (diff growth, the key size metric)')
    print(f"{'series':18s} {'metric':14s} {'old':>12s} {'new':>12s} {'change':>8s}")
    for name in old['results']:
        if name not in new['results']:
            continue
        o, n = old['results'][name], new['results'][name]
        rows = [('backup total s', sum(o['backup_s']), sum(n['backup_s'])),
                ('validate s', o['validate_s'], n['validate_s']),
                ('restore s', o['restore_s'], n['restore_s']),
                ('store MB', o['store_bytes'][-1] / 1e6, n['store_bytes'][-1] / 1e6),
                ('incr. KB', (o['store_bytes'][-1] - o['store_bytes'][0]) / 1e3,
                 (n['store_bytes'][-1] - n['store_bytes'][0]) / 1e3)]
        for metric, a, b in rows:
            pct = f"{(b - a) / a * 100:+.1f}%" if a else 'n/a'
            print(f"{name:18s} {metric:14s} {a:12.2f} {b:12.2f} {pct:>8s}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--src', default=str(REPO / 'src'), help='Python source tree containing dragonbackup')
    parser.add_argument('--series', nargs='*', default=DEFAULT_SERIES, choices=sorted(SERIES))
    parser.add_argument('--out', help='Write results JSON here')
    parser.add_argument('--compare', nargs=2, metavar=('OLD', 'NEW'))
    args = parser.parse_args()
    if args.compare:
        compare(*args.compare)
        return

    src = Path(args.src).resolve()
    results = {}
    with tempfile.TemporaryDirectory(prefix='dragonbackup-bench-') as tmp:
        work = Path(tmp)
        log_path = Path(args.out).with_suffix('.log') if args.out else work / 'bench.log'
        with open(log_path, 'w') as log:
            for name in args.series:
                results[name] = bench_series(src, name, work, log)
                r = results[name]
                print(f"{name}: backups {['%.1f' % t for t in r['backup_s']]} s, validate {r['validate_s']:.1f} s, "
                      f"restore {r['restore_s']:.1f} s, store {r['store_bytes'][-1] / 1e6:.2f} MB", flush=True)
    if args.out:
        Path(args.out).write_text(json.dumps({'src': str(src), 'results': results}, indent=2))


if __name__ == '__main__':
    main()
