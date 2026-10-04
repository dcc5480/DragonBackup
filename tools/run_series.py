#!/usr/bin/env python3
"""Run a whole world series through backup, deep verification, restore and exact comparison.

Meant for large real-world sequences that are too slow for CI. Prints (and appends to
--report) one line per snapshot with time, bytes added, diff counts and verify-on-write
fallbacks, then the deep-verify, restore and comparison results.

    python3 tools/run_series.py --preset lotr-1710
    python3 tools/run_series.py --preset the-1710-pack
    python3 tools/run_series.py "Sample Worlds/Generated/1.21.11/series/gen-"{0..7}
    python3 tools/run_series.py --environment ENV_DIR WORLD0 WORLD1 ...

Snapshots are cloned to a fixed path before each backup (APFS clones on macOS, so no
extra disk space), which keeps the world name constant like a real world over time.
"""
import argparse
import glob
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TESTS = REPO / 'Sample Worlds' / 'Tests'
sys.path.insert(0, str(REPO / 'src'))
sys.path.insert(0, str(REPO / 'tools'))

PRESETS = {
    # Large heavily-played modded singleplayer world, oldest to newest.
    'lotr-1710': [TESTS / 'lotr-1710' / f'2026RestartForFun-{i}' for i in (1, 2, 3, 4, 5, 7, 8)],
    # Large heavily-modded server world, oldest to newest (rotation names: higher = older).
    'the-1710-pack': [TESTS / 'the-1710-pack' / name for name in (
        'world-monthly.21', 'world-monthly.11', 'world-monthly.7', 'world-monthly.5',
        'world-monthly.1', 'world-hourly.1', 'world-hourly.0')],
}


def clone(src: Path, dest: Path):
    for attempt in range(5):
        if not dest.exists():
            break
        try:
            shutil.rmtree(dest)
        except OSError:  # a file appeared while deleting (e.g. Spotlight); try again
            if attempt == 4:
                raise
            time.sleep(1)
    dest.parent.mkdir(parents=True, exist_ok=True)
    if sys.platform == 'darwin':
        subprocess.run(['cp', '-c', '-R', str(src), str(dest)], check=True)
    else:
        shutil.copytree(src, dest, symlinks=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('worlds', nargs='*', type=Path)
    parser.add_argument('--preset', choices=sorted(PRESETS))
    parser.add_argument('--work', type=Path, default=REPO / 'tmp' / 'series-run')
    parser.add_argument('--environment', type=Path, help='environment directory to back up with each snapshot')
    parser.add_argument('--report', type=Path, default=REPO / 'tmp' / 'series-report.txt')
    parser.add_argument('--keep', action='store_true', help='keep the store and restored world afterwards')
    parser.add_argument('--src', type=Path, default=REPO / 'src', help='Python source tree to test (default: this checkout)')
    parser.add_argument('--engine', choices=['python', 'java'], default='python',
                        help='Engine to run (java uses core/dragonbackup; build it with ./gradlew cliJar)')
    parser.add_argument('--threads', type=int, default=None, help='Java engine worker threads')
    parser.add_argument('--validate', action='store_true',
                        help='time a quick validation (what the mods run) of each snapshot against its world')
    parser.add_argument('--no-compare', action='store_true',
                        help='skip the (slow) independent comparison of the restored world')
    args = parser.parse_args()
    worlds = PRESETS[args.preset] if args.preset else args.worlds
    if not worlds:
        parser.error('give world directories or --preset')
    label = (args.preset or worlds[0].parent.name) + ('' if args.engine == 'python' else f'-{args.engine}')
    if args.engine == 'java' and args.threads:
        label += f'-t{args.threads}'

    work = args.work / label
    if work.exists():
        shutil.rmtree(work)
    store, world = work / 'store', work / 'world' / worlds[-1].name
    env = dict(os.environ, PYTHONPATH=str(args.src.resolve()))

    if args.engine == 'java':
        from java_parity import java_command, java_env
        env = java_env()
        base_cmd = [*java_command(), '-q'] + (['--threads', str(args.threads)] if args.threads else [])
    else:
        base_cmd = [sys.executable, '-m', 'dragonbackup', '-q']

    def cli(*cli_args):
        start = time.perf_counter()
        proc = subprocess.run([*base_cmd, '--store', str(store), *cli_args],
                              env=env, capture_output=True, text=True)
        return proc, time.perf_counter() - start

    report = open(args.report, 'a')

    def out(line=''):
        print(line, flush=True)
        report.write(line + '\n')
        report.flush()

    out(f'=== {label}: {len(worlds)} snapshots, {time.strftime("%Y-%m-%d %H:%M")}')
    out(f'{"snap":>4} {"backup s":>9} {"added MB":>9} {"diff":>6} {"full":>6} {"new":>6} {"unchanged":>9} {"fallbacks":>9}'
        + (f' {"validate s":>10}' if args.validate else ''))
    for index, source in enumerate(worlds):
        clone(source, world)
        extra = ['--environment', str(args.environment)] if args.environment else ['--no-environment']
        proc, seconds = cli('backup', str(world), *extra)
        if proc.returncode != 0:
            out(f'backup {index} FAILED:\n{proc.stdout[-3000:]}{proc.stderr[-3000:]}')
            sys.exit(1)
        stats = json.load(open(glob.glob(str(store / 'snapshots' / f'*_{index}.json'))[0]))['stats']
        added = sum(stats.get(k, 0) for k in ('added_chunks_size', 'updated_chunks_size', 'diff_chunks_size',
                                              'added_files_size', 'updated_files_size', 'diff_files_size'))
        verify = stats.get('diff_verify', {})
        validation = ''
        if args.validate:
            proc, validate_seconds = cli('validate', str(index), str(world))
            if proc.returncode != 0:
                out(f'validate {index} FAILED:\n{proc.stdout[-3000:]}{proc.stderr[-3000:]}')
                sys.exit(1)
            validation = f' {validate_seconds:10.1f}'
        out(f'{index:4d} {seconds:9.1f} {added / 1e6:9.2f} {stats["diff_chunks"]:6d} {stats["updated_chunks"]:6d} '
            f'{stats["added_chunks"]:6d} {stats["unchanged_chunks"]:9d} '
            f'{verify.get("mismatch", 0) + verify.get("error", 0):9d}{validation}')

    if args.validate and args.engine == 'java':
        proc, seconds = cli('validate', str(len(worlds) - 1), str(world), '--full-validate')
        out(f'full validation of the last snapshot: {"OK" if proc.returncode == 0 else "FAILED"} ({seconds:.1f} s)')
    store_mb = sum(p.stat().st_size for p in store.rglob('*') if p.is_file()) / 1e6
    out(f'store size: {store_mb:.1f} MB')
    proc, seconds = cli('verify', 'all', '--deep')
    out(f'verify all --deep: {"OK" if proc.returncode == 0 else "FAILED"} ({seconds:.1f} s)')
    if proc.returncode != 0:
        out(proc.stdout[-3000:] + proc.stderr[-3000:])

    restored = work / 'restored'
    proc, seconds = cli('restore', str(len(worlds) - 1), str(restored))
    out(f'restore newest: {"OK" if proc.returncode == 0 else "FAILED"} ({seconds:.1f} s)')
    if args.no_compare:
        if not args.keep:
            shutil.rmtree(work, ignore_errors=True)
        return
    from compare_worlds import compare
    start = time.perf_counter()
    problems, summary = compare(worlds[-1], restored)
    out(f'compare with {worlds[-1].name}: {"MATCH" if not problems else "DIFFERENT"}: {summary} '
        f'({time.perf_counter() - start:.1f} s)')
    for line in problems[:20]:
        out('   ' + line)
    if not args.keep:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == '__main__':
    main()
