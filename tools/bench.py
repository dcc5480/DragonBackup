#!/usr/bin/env python3
"""Benchmark backup/validate/restore speed and store size on sample world series.

Each series is a list of sequential copies of one world. Every snapshot is backed up
into a fresh store, then the last snapshot is validated and restored. Run it against
two source trees (or two Java CLI jars) to compare before/after a change:

    python3 tools/bench.py --src src --out tmp/bench-new.json
    python3 tools/bench.py --src /path/to/baseline/src --out tmp/bench-old.json
    python3 tools/bench.py --engine java --cli-jar /path/to/baseline-cli.jar --out tmp/bench-java-old.json
    python3 tools/bench.py --compare tmp/bench-old.json tmp/bench-new.json

Series named env-* are game folders (mods, configs, logs) rather than worlds: each step is
restored from an existing environment store (--env-source) and backed up with
`backup --environment` next to an empty world; the sizes are the environment store's.
"""
import argparse
import json
import os
import resource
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
# Environment series: snapshot versions of an environment store, replayed in order. The
# default source is a modded 1.7.10 server folder over several months (growing and
# rotating logs, config edits, mod updates).
ENV_SERIES = {'env-1710-server': list(range(43, 88))}
ENV_SOURCE = REPO / 'tmp' / 'large-import-test' / '_environments' / 'Test_1_7_10'
ENGINE = {'name': 'python', 'jar': None}
CPU = [0.0]  # CPU seconds of the engine processes (less sensitive to disk stalls than elapsed time)


def dir_size(path: Path) -> int:
    return sum(p.stat().st_size for p in path.rglob('*') if p.is_file())


def run(src: Path, args, log):
    env = dict(os.environ, PYTHONPATH=str(src))
    if ENGINE['name'] == 'java':
        command = ['java', '--enable-native-access=ALL-UNNAMED', '-jar', str(ENGINE['jar'])]
    else:
        command = [sys.executable, '-m', 'dragonbackup']
    start = time.perf_counter()
    before = resource.getrusage(resource.RUSAGE_CHILDREN)
    proc = subprocess.run([*command, *args], env=env,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    elapsed = time.perf_counter() - start
    after = resource.getrusage(resource.RUSAGE_CHILDREN)
    CPU[0] += (after.ru_utime - before.ru_utime) + (after.ru_stime - before.ru_stime)
    log.write(f"$ dragonbackup {' '.join(args)}\n{proc.stdout}\n")
    if proc.returncode != 0:
        raise RuntimeError(f"dragonbackup {args[:3]} failed ({proc.returncode}); see log")
    return elapsed


def bench_env_series(src: Path, name: str, work: Path, log, source: Path):
    sys.path.insert(0, str(REPO / 'src'))
    from dragonbackup.store_v2 import BackupStoreV2
    from dragonbackup.restore_v2 import restore_snapshot_v2
    world_store, store = work / f'store-{name}', work / f'env-store-{name}'
    world, env = work / 'world' / name, work / 'env' / name
    world.mkdir(parents=True, exist_ok=True)
    (world / 'level.txt').write_text('placeholder world\n')
    result = {'backup_s': [], 'store_bytes': []}
    # Read a clone (APFS: no extra space), so the source store is never upgraded or changed.
    clone = work / f'env-source-{name}'
    shutil.rmtree(clone, ignore_errors=True)
    subprocess.run(['cp', '-c', '-R', str(source), str(clone)], check=True)
    reader = BackupStoreV2(clone)
    for version in ENV_SERIES[name]:
        shutil.rmtree(env, ignore_errors=True)
        if not restore_snapshot_v2(reader, version, env, verbose=False):
            raise RuntimeError(f'could not restore environment snapshot {version} from {source}')
        result['backup_s'].append(run(src, ['-q', '--store', str(world_store), 'backup', str(world),
                                            '--environment', str(env), '--environment-store', str(store)], log))
        result['store_bytes'].append(dir_size(store))
    last = len(ENV_SERIES[name]) - 1
    result['validate_s'] = run(src, ['-q', '--store', str(store), 'validate', str(last), str(env)], log)
    out = work / f'restore-{name}'
    result['restore_s'] = run(src, ['-q', '--store', str(store), 'restore', str(last), str(out)], log)
    reader.close()
    for path in (out, env, world, store, world_store, clone):
        shutil.rmtree(path, ignore_errors=True)
    return result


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
                ('cpu s (all)', o.get('cpu_s', 0.0), n.get('cpu_s', 0.0)),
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
    parser.add_argument('--series', nargs='*', default=DEFAULT_SERIES, choices=sorted(SERIES) + sorted(ENV_SERIES))
    parser.add_argument('--engine', choices=['python', 'java'], default='python')
    parser.add_argument('--cli-jar', default=str(REPO / 'core' / 'build' / 'libs' / 'dragonbackup-cli.jar'),
                        help='the Java CLI jar to run with --engine java')
    parser.add_argument('--env-source', default=str(ENV_SOURCE), help='environment store the env-* series replay')
    parser.add_argument('--out', help='Write results JSON here')
    parser.add_argument('--compare', nargs=2, metavar=('OLD', 'NEW'))
    args = parser.parse_args()
    if args.compare:
        compare(*args.compare)
        return

    src = Path(args.src).resolve()
    ENGINE.update(name=args.engine, jar=Path(args.cli_jar).resolve())
    results = {}
    with tempfile.TemporaryDirectory(prefix='dragonbackup-bench-') as tmp:
        work = Path(tmp)
        log_path = Path(args.out).with_suffix('.log') if args.out else work / 'bench.log'
        with open(log_path, 'w') as log:
            for name in args.series:
                CPU[0] = 0.0
                results[name] = (bench_env_series(src, name, work, log, Path(args.env_source)) if name in ENV_SERIES
                                 else bench_series(src, name, work, log))
                results[name]['cpu_s'] = CPU[0]
                r = results[name]
                print(f"{name}: backups {['%.1f' % t for t in r['backup_s']]} s, validate {r['validate_s']:.1f} s, "
                      f"restore {r['restore_s']:.1f} s, store {r['store_bytes'][-1] / 1e6:.2f} MB", flush=True)
    if args.out:
        Path(args.out).write_text(json.dumps({'src': str(src), 'engine': args.engine, 'cli_jar': str(ENGINE['jar']),
                                              'results': results}, indent=2))


if __name__ == '__main__':
    main()
