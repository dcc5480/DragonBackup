"""Checks the mods' time-left estimate on long real operations (python3 tools/progress_check.py
[WORLD] [--game-folder DIR]).

Runs a first backup of WORLD (with its check, as the mods do) and a restore of it with the
engine's progress file, as the mods run them, reads that file four times a second, and saves
what it read as traces. Then core's ProgressEstimateTraceTest replays them through the mods'
estimate (ProgressEstimate): from the first minute on (or a quarter of an operation that is
shorter), each estimate must be within a factor of 2 of the time that really remained (2.5
for an operation under 30 s), on a first operation and with the rates measured on it. Default WORLD: the first "large" world
Sample Worlds/samples.json names that is on this machine, with its game folder, else the 3.7 GB
world generate_series.py pregenerates for that role (tools/samples.py). The generated series are
too small to test it (a few seconds). Only reads WORLD.
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from java_cli import java_command, java_env  # noqa: E402
import samples  # noqa: E402

REPO = Path(__file__).resolve().parents[1]
PHASES = ['backup', 'validation', 'restore', 'environment_backup', 'environment_validation']  # ProgressEstimate.WORK_PHASES
GRADLE = REPO / 'core' / ('gradlew.bat' if os.name == 'nt' else 'gradlew')


def record(name: str, plan: list, args: list, progress: Path, out_dir: Path, threads: int) -> float:
    """Runs the engine and samples its progress file; writes NAME.trace.json."""
    progress.unlink(missing_ok=True)
    samples = []
    started = time.monotonic()
    proc = subprocess.Popen([*java_command(), *map(str, args), '--progress-file', str(progress)],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=java_env())
    output = []
    reader = threading.Thread(target=lambda: output.extend(proc.stdout), daemon=True)
    reader.start()
    while proc.poll() is None:
        try:
            state = json.loads(progress.read_text())
        except (OSError, ValueError):
            state = None
        if state is not None:
            t = int((time.monotonic() - started) * 1000)
            samples.append([t, state.get('phase'), [state.get(f'{p}_work_total', -1) for p in PHASES],
                            [state.get(f'{p}_work_completed', 0) for p in PHASES]])
        time.sleep(0.25)
    reader.join(10)
    end = int((time.monotonic() - started) * 1000)
    if proc.returncode != 0:
        raise SystemExit(f'{name} failed (exit {proc.returncode}):\n{"".join(output)[-2000:]}')
    (out_dir / f'{name}.trace.json').write_text(json.dumps({'name': name, 'plan': plan, 'threads': threads, 'end_ms': end,
                                                              'samples': samples}))
    return end / 1000


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('world', nargs='?', type=Path)
    parser.add_argument('--game-folder', dest='environment', type=Path, help='also back up this game folder, as the mods do')
    parser.add_argument('--threads', type=int, help="the engine's threads (default: the mods' default)")
    parser.add_argument('--work', type=Path, default=REPO / 'tmp' / 'progress-check')
    args = parser.parse_args()
    world, environment = args.world, args.environment
    if world is None:
        world, environment = samples.world('large')
        if world is None:
            raise SystemExit('no world to back up: give one (a large one), name one in Sample Worlds/samples.json, '
                             'or make the generated one: python3 tools/harness/generate_series.py '
                             + ' '.join(samples.generate_command('large')))
    work = args.work.resolve()
    shutil.rmtree(work, ignore_errors=True)
    work.mkdir(parents=True, exist_ok=True)
    traces = work / 'traces'
    traces.mkdir()
    count = args.threads or max(1, min(4, ((os.cpu_count() or 2) + 2) // 4))  # as EmbeddedEngine.defaultThreads
    threads = ['--threads', str(count)]
    store, progress = work / 'store', work / 'progress.json'
    backup = [*threads, 'mod-backup', '--world-path', world, '--store-path', store, '--world-name', world.name, '--validate']
    if environment:
        backup += ['--game-folder-path', environment, '--game-folder-name', environment.name,
                   '--game-folder-store-path', work / 'environment-store', '--exclude-path', world.relative_to(environment)]
    seconds = record('first backup', ['environment_backup', 'backup', 'environment_validation', 'validation'], backup, progress,
                     traces, count)
    print(f'first backup of {world.name}{" with its game folder" if environment else ""}: {seconds:.0f} s', flush=True)
    seconds = record('restore', ['restore'], [*threads, '--store', store, 'restore', '0', work / 'restored', '--keep-free', '0'],
                     progress, traces, count)
    print(f'restore: {seconds:.0f} s', flush=True)

    env = dict(os.environ, DRAGONBACKUP_PROGRESS_TRACES=str(traces))
    proc = subprocess.run([str(GRADLE), '--no-daemon', '-q', 'cleanTest', 'test', '--tests', '*ProgressEstimateTraceTest*'],
                          cwd=REPO / 'core', env=env, capture_output=True, text=True)
    report = traces / 'report.txt'
    print(report.read_text() if report.exists() else proc.stdout[-3000:] + proc.stderr[-3000:])
    checked = sum(int(n) for n in re.findall(r'(\d+) checked', report.read_text())) if report.exists() else 0
    if proc.returncode == 0 and checked == 0:
        # Estimates are checked from 5 s in while more than 5 s remain: an operation under about
        # 10 s has none to check, and passing then would say nothing.
        print('NOTHING CHECKED: every operation was too short to check an estimate (under about 10 s); '
              'give a larger world, or one on a slower disk')
        sys.exit(1)
    if proc.returncode == 0:
        shutil.rmtree(work, ignore_errors=True)
        print('OK: every estimate within a factor of 2 (2.5 under 30 s)')
    else:
        print(f'FAILED (traces kept in {traces})')
    sys.exit(proc.returncode)


if __name__ == '__main__':
    main()
