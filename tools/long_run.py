#!/usr/bin/env python3
"""Run the long tests one after another (overnight, or before a release) on macOS, Linux or
Windows, and keep a record of the results.

    python3 tools/long_run.py                       # every step, in order
    python3 tools/long_run.py --list                # the steps and their groups
    python3 tools/long_run.py soak server           # only these groups or steps
    python3 tools/long_run.py my-own-steps          # every step, and these opt-in ones too
    python3 tools/long_run.py --skip client         # all but these (no display: no game windows)
    python3 tools/long_run.py --quick               # about a third of the time (see below)
    python3 tools/long_run.py --rerun-failed tmp/overnight/2026-10-27-2200
                                                    # only what failed there, or was stopped
                                                    # or never reached (the in-game test
                                                    # steps: only their failed tests)

A rerun or a chosen set of steps starts with the build steps (the CLI jar, the generated
series) unless --skip build leaves them out, so it tests the engine of the current checkout.

--quick is for when there is no time for everything, on three machines at once (Linux, macOS and
Windows). It leaves out what GitHub's CI runs on each push (ci, unit), what measures sizes and
time estimates (thresholds, progress-check), the modpacks, and this machine's own steps
(--steps-file) but those with "quick"; the soak runs for half an hour and the kill loops for a
third of their rounds. Of the in-game tests, each machine takes a third of the versions, a
different one by its system (--share N/M for another split), so the three together restore a world
on every version (tools/harness/share.py). Steps named with it run too. A full run still finds
more: do one when there is time.

Steps run one at a time (never two test sessions at once) and the run goes on after a
failure. A failed in-game test step (server, client) is rerun once at the end of the step
with only its failed tests, and reported as "passed on rerun" if they pass then: those are
worth a look, but often the game or the machine rather than Dragon Backup. A step whose
inputs are missing (a sample world not copied to this machine, say) is skipped and says
which. The machine and display are kept awake while it runs (caffeinate on macOS,
SetThreadExecutionState on Windows, systemd-inhibit on Linux where present).

The run keeps 2 GB free (--keep-free-gb) on each disk the steps write to: the checkout, the
temporary folder, the harness's cache ($DRAGONBACKUP_HARNESS_CACHE) and Gradle's
($GRADLE_USER_HOME). A step that writes several GB of its own at once is skipped when they
would not fit, and a step that brings free space below that (downloads, game and loader
caches, which the first run on a machine fills: about 50 GB for every step) is stopped, so
the disk never fills. Moving those caches to another disk takes the two variables; --lean
deletes cached games, servers and loaders, oldest first, whenever less than 6 GB is free
(tools/harness/lean.py), at the cost of downloading and building them again.

Each run writes one log per step, summary.txt and summary.json into OUT (default
tmp/overnight/<date>-<time>) and appends the summary and the steps' reports to --record
(default tmp/test-results.md, gitignored). Ctrl-C stops the running step and still writes
both.

More steps for one machine only (for worlds of your own, say) can be
added in a Python file you create: --steps-file FILE, or tmp/overnight/local_steps.py (tmp/ is
gitignored) if it exists. It defines STEPS, a list of dicts with "name", "group", "cmd" (a list; "{python}",
"{out}" and "{repo}" are filled in), and optionally "inputs" (paths that must exist) and
"env", "platforms" (sys.platform values it runs on), "disk_gb" (GB it writes of its own at
once, beyond the free space kept; skipped without them) and "optional" (run only when named:
naming only such steps or their groups runs them after all the others, while naming any
other step or group runs just what is named) and "quick" (--quick runs it too).
The groups "rebuild" and "ingest" have their places in the order for such steps.
"""
from __future__ import annotations

import argparse
import importlib.util
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from harness import lean, share  # noqa: E402
import samples  # noqa: E402

GENERATED = REPO / 'Sample Worlds' / 'Generated'
LOCAL_STEPS = REPO / 'tmp' / 'overnight' / 'local_steps.py'
GROUP_ORDER = ['build', 'ci', 'unit', 'os', 'rebuild', 'upgrades', 'thresholds', 'own', 'large', 'disk', 'kill', 'soak', 'server',
               'client', 'ingest']
WINDOWS = os.name == 'nt'
QUICK_LEAVES_OUT = {'ci', 'unit', 'upgrade-own-12111', 'thresholds-gen-12111', 'thresholds-gen-1710', 'generate-large', 'progress-check'}
QUICK_SHARES = {'win32': '1/3', 'darwin': '2/3', 'linux': '3/3'}  # the last is the smallest
GRADLE = REPO / 'core' / ('gradlew.bat' if WINDOWS else 'gradlew')  # a full path: Windows looks up commands elsewhere


def builtin_steps(args) -> list:
    py = '{python}'
    thresholds = ['--thresholds', 'off', '0.3', '0.5', '0.7', '0.9', '1.0']
    gen12111 = [GENERATED / '1.21.11' / 'series' / f'gen-{i}' for i in range(8)]
    gen1710 = [GENERATED / '1.7.10' / 'series' / f'gen-{i}' for i in range(8)]
    # [(world, game folder)]: a world of your own on this machine, else the generated one, which a
    # generate-* step makes first if it is missing (tools/samples.py).
    medium = [samples.first('medium-1.21.11')]
    large = [samples.first('large')]
    own_medium = [(w, e) for w, e in medium if w != samples.generated('medium-1.21.11')]
    make = {role: [dict(name=f'generate-{role.split("-")[0]}', group=group, disk_gb=gb,
                        cmd=[py, 'tools/harness/generate_series.py', *samples.generate_command(role)])]
                  if samples.first(role)[0] == samples.generated(role) else []
            for role, group, gb in (('medium-1.21.11', 'build', 1), ('large', 'large', 5))}
    rounds = {name: str(n // 3 if args.quick else n) for name, n in
              (('engine', 150), ('power', 150), ('server', 30), ('singleplayer', 12))}
    soak = [py, 'tools/soak.py', '--hours', str(args.soak_hours), '--players', str(args.soak_players), '--out', '{out}/soak',
            '--lag-log', '{out}/soak-lag.log']  # beside summary.txt: soak/ is large
    return [
        dict(name='build-cli', group='build', cmd=[GRADLE, '--no-daemon', '-q', 'cliJar'], cwd=REPO / 'core'),
        # The generated series later steps use, on a machine that has not made them yet.
        dict(name='generate-series', group='build',
             cmd=[py, 'tools/harness/generate_series.py', '1.21.11', '1.7.10', '1.16.5', '--missing']),
        *make['medium-1.21.11'],
        dict(name='ci', group='ci', cmd=[py, '-m', 'pytest', 'tests/ci', '-q', '-rs'], pytest=True),
        dict(name='unit', group='unit', cmd=[GRADLE, '--no-daemon', '-q', 'test'], cwd=REPO / 'core'),
        # Windows behavior the hosted runners cannot show (run without administrator rights, so
        # links the user may not make are tested), and engine speed with Defender as it is.
        dict(name='windows', group='os', platforms=['win32'],
             cmd=[py, '-m', 'pytest', 'tests/ci/test_windows_machine.py', 'tests/ci/test_symlinks.py',
                  'tests/ci/test_backslash_names.py', '-q', '-rs'], pytest=True),
        dict(name='windows-speed', group='os', platforms=['win32'], cmd=[py, 'tools/windows_speed.py']),
        # The engine's zlib port against Java's zlib on this machine (jars, and chunks where Java's is not standard).
        dict(name='zlib-speed', group='os', cmd=[py, 'tools/zlib_speed.py']),
        dict(name='upgrade-gen-12111', group='upgrades', inputs=[gen12111[-1]],
             cmd=[py, 'tools/upgrade_series.py', gen12111[-1], '1.21.11', '26.1.2', '26.3', '26.4.1',
                  '--out', '{out}/upgrade-gen-12111']),
        *[dict(name='upgrade-own-12111', group='upgrades', inputs=[world],
               cmd=[py, 'tools/upgrade_series.py', world, '1.21.11', '26.1.2', '26.3', '26.4.1', '--out', '{out}/upgrade-own-12111'])
          for world, _ in own_medium],
        dict(name='upgrade-gen-1710', group='upgrades', inputs=[GENERATED / '1.7.10' / 'series' / 'gen-7'],
             cmd=[py, 'tools/upgrade_series.py', GENERATED / '1.7.10' / 'series' / 'gen-7', '1.7.10', '1.8.9', '1.12.2',
                  '1.13.2', '1.14.4', '--out', '{out}/upgrade-gen-1710']),
        dict(name='upgrade-gen-1165', group='upgrades', inputs=[GENERATED / '1.16.5' / 'series' / 'gen-7'],
             cmd=[py, 'tools/upgrade_series.py', GENERATED / '1.16.5' / 'series' / 'gen-7', '1.16.5', '1.17.1', '1.18.2',
                  '1.19.4', '1.20.1', '--out', '{out}/upgrade-gen-1165']),
        dict(name='thresholds-gen-12111', group='thresholds', inputs=gen12111,
             cmd=[py, 'tools/threshold_sweep.py', *gen12111, *thresholds, '--out', '{out}/thresholds-gen-12111']),
        dict(name='thresholds-gen-1710', group='thresholds', inputs=gen1710,
             cmd=[py, 'tools/threshold_sweep.py', *gen1710, *thresholds, '--out', '{out}/thresholds-gen-1710']),
        # The series of your own that Sample Worlds/samples.json gives a long_run group (tools/samples.py).
        *[dict(name=f'series-{name}', group=entry['long_run'], inputs=entry['worlds'],
               cmd=[py, 'tools/run_series.py', '--preset', name, '--work', '{out}/series-work',
                    '--report', '{out}/series-report.txt'])
          for name, entry in samples.series().items() if entry['long_run']],
        # Mod jars of a pack's eight releases through the engine (no mod is run): store format 13 on
        # this OS. Downloads about 10 GB from CurseForge (needs its key), so only when named.
        # 4.1 GB at most (measured): one release's download and jars, the store and one restore.
        dict(name='jar-series', group='large', optional=True, curseforge=True, disk_gb=5,
             cmd=[py, 'tools/jar_series.py', '--out', '{out}/jar-series']),
        # Packs run as servers, updated to a newer version, both stores verified and each world
        # snapshot restored exactly: 20 of the 100 most popular (others skip themselves, saying
        # why). Their mods are other people's code, unsandboxed but on macOS, and the packs
        # download from CurseForge (its key), 1-4 GB each, removed as it goes: only when named.
        dict(name='modpack-series', group='large', optional=True, curseforge=True, disk_gb=6,
             cmd=[py, 'tools/modpack_series.py', '--top', '100', '--sample', '20', '--unsandboxed',
                  '--out', '{out}/modpack-series']),
        *[dict(name='full-disk', group='disk', platforms=['darwin'], inputs=[world],
               cmd=[py, 'tools/full_disk.py', '--large', world, '--out', '{out}/full-disk']) for world, _ in medium],
        # --big: a FAT32 disk image a 4 GB file is restored onto (4.1 GB at most, measured).
        dict(name='filesystems', group='disk', platforms=['darwin'], disk_gb=5,
             cmd=[py, 'tools/filesystems.py', '--big', '--work', '{out}/filesystems']),
        *make['large'],  # about 75 minutes, once per machine
        *[dict(name='progress-check', group='large', inputs=[world],
               cmd=[py, 'tools/progress_check.py', world, *(['--game-folder', env] if env else []),
                    '--work', '{out}/progress-check']) for world, env in large],
        dict(name='kill-loop-engine', group='kill', inputs=[gen12111[0]],
             cmd=[py, 'tools/kill_loop.py', 'engine', '--rounds', rounds['engine'], '--work', '{out}/kill-loop-engine']),
        dict(name='power-loss', group='kill', platforms=['darwin'], inputs=[gen12111[0]],
             cmd=[py, 'tools/kill_loop.py', 'engine', '--power', '--rounds', rounds['power'], '--work', '{out}/power-loss']),
        dict(name='kill-loop-server', group='kill',
             cmd=[py, 'tools/kill_loop.py', 'server', '--rounds', rounds['server'], '--work', '{out}/kill-loop-server']),
        dict(name='soak', group='soak', cmd=soak),
        dict(name='server', group='server', cmd=[py, '-m', 'pytest', 'tests/server', '-q', '-rs'], pytest=True,
             env={'DRAGONBACKUP_SERVER_TESTS': '1'}),
        dict(name='client', group='client', cmd=[py, '-m', 'pytest', 'tests/singleplayer', '-q', '-rs'], pytest=True,
             env={'DRAGONBACKUP_CLIENT_TESTS': '1'}),
        # A game window, like the client tests: in their group, so --skip client leaves it out too.
        dict(name='kill-loop-singleplayer', group='client',
             cmd=[py, 'tools/kill_loop.py', 'singleplayer', '--rounds', rounds['singleplayer'], '--work', '{out}/kill-loop-singleplayer']),
    ]


def java_for_builds() -> str:
    """Makes the run's builds find a Java 25 or newer (Minecraft 26 needs it, and so does the
    Forge 1.12.2 project's Gradle plugin): if JAVA_HOME's java (else the PATH's) is older, the
    closest newer JDK installed is set as JAVA_HOME for the run, else Java 25 is downloaded
    into the test cache. Says what it did ('' if nothing needed doing)."""
    sys.path.insert(0, str(REPO / 'tools'))
    from harness import fetch
    home = os.environ.get('JAVA_HOME')
    java = Path(home) / 'bin' / fetch.JAVA if home else shutil.which('java')
    current = fetch._java_major(Path(java)) if java else None
    if current is not None and current >= 25:
        return ''
    found = fetch.java_for(25, exact=False)
    os.environ['JAVA_HOME'] = str(found.parent.parent)
    os.environ['PATH'] = str(found.parent) + os.pathsep + os.environ.get('PATH', '')
    return f'Java {current or "(none found)"} is too old for the builds: using {found.parent.parent} for this run'


def local_steps(path: Path) -> list:
    if not path.exists():
        return []
    spec = importlib.util.spec_from_file_location('local_steps', path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return list(module.STEPS)


def ordered(steps: list) -> list:
    rank = {g: i for i, g in enumerate(GROUP_ORDER)}
    return sorted(steps, key=lambda s: rank.get(s['group'], len(GROUP_ORDER)))  # stable within a group


def long_paths_enabled() -> bool:
    import winreg
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r'SYSTEM\CurrentControlSet\Control\FileSystem') as key:
            return winreg.QueryValueEx(key, 'LongPathsEnabled')[0] == 1
    except OSError:
        return False


class KeepAwake:
    def __enter__(self):
        self.proc = None
        if sys.platform == 'darwin':
            self.proc = subprocess.Popen(['caffeinate', '-dims', '-w', str(os.getpid())])
        elif WINDOWS:
            import ctypes
            # ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED, until reset or exit.
            ctypes.windll.kernel32.SetThreadExecutionState(0x80000000 | 0x00000001 | 0x00000002)
        elif shutil.which('systemd-inhibit'):
            self.proc = subprocess.Popen(['systemd-inhibit', '--what=idle:sleep', '--who=Dragon Backup tests',
                                          '--why=long tests running', 'sleep', 'infinity'],
                                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            time.sleep(1)
            if self.proc.poll() is not None:  # over ssh, often not allowed
                self.proc = None
                print('Note: this session may not keep the machine awake (systemd-inhibit was refused); '
                      'make sure it does not sleep while the run goes on.', flush=True)
        return self

    def __exit__(self, *exc):
        if self.proc:
            self.proc.terminate()
        if WINDOWS:
            import ctypes
            ctypes.windll.kernel32.SetThreadExecutionState(0x80000000)


GB = 1 << 30
DISK_STOP = -1000  # run_command's code for a step stopped because a disk was nearly full
DISK_POLL_S = 10


def watched_folders() -> list:
    """The folders the steps write to, each on the disk it is on."""
    cache = os.environ.get('DRAGONBACKUP_HARNESS_CACHE') or Path.home() / '.cache' / 'dragonbackup-harness'
    gradle = os.environ.get('GRADLE_USER_HOME') or Path.home() / '.gradle'
    return [REPO, Path(tempfile.gettempdir()), Path(cache), Path(gradle)]


def least_free() -> tuple:
    """(bytes free, folder) for the fullest disk of watched_folders()."""
    disks = {}
    for folder in watched_folders():
        existing = folder
        while not existing.exists() and existing.parent != existing:
            existing = existing.parent
        free = shutil.disk_usage(existing).free
        disks.setdefault(existing.stat().st_dev, (free, folder))
    return min(disks.values(), key=lambda d: d[0])


def time_machine_note() -> str:
    """On macOS, '' unless Time Machine's local snapshots are there: they keep the space of files
    deleted after they were taken (each step's downloads and copies) counted as used."""
    if sys.platform != 'darwin':
        return ''
    try:
        out = subprocess.run(['tmutil', 'listlocalsnapshots', '/'], capture_output=True, text=True, timeout=30).stdout
    except (OSError, subprocess.SubprocessError):
        return ''
    count = len(re.findall(r'com\.apple\.TimeMachine\.', out))
    if not count:
        return ''
    return (f'Note: {count} Time Machine local snapshot(s) on this Mac keep the space of files deleted since they '
            'were taken, as the steps\' downloads and copies are, counted as used. To free it: '
            'sudo tmutil thinlocalsnapshots / 999999999999 4 (tmutil listlocalsnapshots / lists them)')


def stop(proc: subprocess.Popen) -> None:
    """Stops proc and what it started, as Ctrl-C would (the harness cleans up on SIGTERM)."""
    if WINDOWS:
        proc.send_signal(signal.CTRL_BREAK_EVENT)
    else:
        os.killpg(proc.pid, signal.SIGTERM)
    try:
        proc.wait(timeout=60)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()


def work_folders(cmd: list, out: Path) -> list:
    """The folders inside the run's folder a step was given to work in (--work FOLDER): what a
    step stopped for disk space leaves there is half made, and the steps after it need the room."""
    return [Path(cmd[i + 1]) for i, c in enumerate(cmd[:-1])
            if c == '--work' and Path(cmd[i + 1]).resolve().is_relative_to(out.resolve()) and Path(cmd[i + 1]).resolve() != out.resolve()]


def run_command(cmd: list, log: Path, cwd: Path, env: dict, keep_free: float = 0) -> int:
    """Runs cmd with its output in log; Ctrl-C stops it (and what it started) and is raised again.
    With keep_free (bytes), it is stopped once a watched disk has less free, returning DISK_STOP."""
    kwargs = {'creationflags': subprocess.CREATE_NEW_PROCESS_GROUP} if WINDOWS else {'start_new_session': True}
    with open(log, 'a', encoding='utf-8', errors='replace') as out:
        out.write(f'$ {" ".join(map(str, cmd))}\n')
        out.flush()
        proc = subprocess.Popen([str(c) for c in cmd], cwd=cwd, env=env, stdout=out, stderr=subprocess.STDOUT,
                                stdin=subprocess.DEVNULL, **kwargs)
        try:
            while True:
                try:
                    return proc.wait(timeout=DISK_POLL_S)
                except subprocess.TimeoutExpired:
                    pass
                free, folder = least_free()
                if free < keep_free:
                    stop(proc)
                    out.write(f'\n==== stopped: only {free / GB:.1f} GB left on the disk holding {folder} '
                              f'(the long run keeps {keep_free / GB:.0f} GB free; --lean deletes cached games as it goes) ====\n')
                    return DISK_STOP
        except KeyboardInterrupt:
            stop(proc)
            raise


def previous_results(run: Path) -> list:
    """The steps of an earlier run and how they ended: from summary.json, or for a run that was
    killed before writing it (its window closed), from summary.txt, where a step that started
    without an ending was interrupted and one that never started did not run."""
    if (run / 'summary.json').exists():
        return json.loads((run / 'summary.json').read_text(encoding='utf-8'))['steps']
    lines = (run / 'summary.txt').read_text(encoding='utf-8', errors='replace').splitlines()
    names = lines[0].split(', steps: ', 1)[1].split()
    status = {}
    current = None
    for line in lines[1:]:
        if line.startswith('== '):
            current = line.split()[-1]
            status[current] = 'interrupted'
        elif current and not line.startswith('   |'):
            ended = re.match(r'   (ok|passed on rerun|failed|interrupted) after |   (skipped):', line)
            if ended:
                status[current] = ended.group(1) or ended.group(2)
    return [{'name': n, 'status': status.get(n, 'not run')} for n in names]


def tail(path: Path, lines: int = 3) -> list:
    try:
        return path.read_text(encoding='utf-8', errors='replace').splitlines()[-lines:]
    except OSError:
        return []


def has_curseforge_key() -> bool:
    """Whether the CurseForge steps have their key (as jar_series.py and modpack_series.py read it), never printing it."""
    if os.environ.get('CURSEFORGE_API_KEY'):
        return True
    env = REPO / 'tmp' / '.env'
    try:
        return any(line.startswith('CURSEFORGE_ORGANIZATION_KEY=') and line.split('=', 1)[1].strip()
                   for line in env.read_text().splitlines())
    except OSError:
        return False


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('only', nargs='*', help='groups or step names to run (default: all)')
    parser.add_argument('--skip', nargs='+', default=[], metavar='STEP', help='groups or steps to leave out')
    parser.add_argument('--list', action='store_true', help='list the steps (or those the other arguments choose) and exit')
    parser.add_argument('--rerun-failed', type=Path, metavar='RUN', help="rerun what failed in an earlier run's folder")
    parser.add_argument('--quick', action='store_true', help='the most telling tests in about a third of the time (see above)')
    parser.add_argument('--share', metavar='N/M', help='with --quick: which part of the versions this machine tests (default: '
                        + ', '.join(f'{s} on {p}' for p, s in QUICK_SHARES.items()) + ')')
    parser.add_argument('--soak-hours', type=float, help='default: 2, or 0.5 with --quick')
    parser.add_argument('--soak-players', type=int, default=3, help='fake players in the soak (0: none)')
    parser.add_argument('--pytest-args', default='', help='extra arguments for the test steps, e.g. "-k forge"')
    parser.add_argument('--out', type=Path)
    parser.add_argument('--keep-free-gb', type=float, default=2, metavar='GB',
                        help='free space to keep on each disk the steps write to (see above)')
    parser.add_argument('--lean', action='store_true',
                        help='delete cached games, servers and loaders, oldest first, when less than 6 GB is free '
                             '(tools/harness/lean.py), before each in-game test and each step')
    parser.add_argument('--record', type=Path, default=REPO / 'tmp' / 'test-results.md')
    parser.add_argument('--steps-file', type=Path, default=LOCAL_STEPS, help='extra steps for this machine (see above)')
    args = parser.parse_args()

    if args.share and not args.quick:
        parser.error('--share goes with --quick')
    if args.quick:
        args.share = args.share or QUICK_SHARES.get(sys.platform, '1/1')
        try:
            share.parse(args.share)
        except ValueError as e:
            parser.error(str(e))
    if args.soak_hours is None:
        args.soak_hours = 0.5 if args.quick else 2
    if args.steps_file != LOCAL_STEPS and not args.steps_file.exists():
        parser.error(f'no such steps file: {args.steps_file}')
    local = local_steps(args.steps_file)
    steps = ordered(builtin_steps(args) + local)
    if args.quick:
        named = set(args.only)
        steps = [s for s in steps if s['name'] in named or s['group'] in named or s.get('optional')
                 or (s.get('quick') if s in local else s['name'] not in QUICK_LEAVES_OUT and not s['name'].startswith('series-'))]
    previous = {}
    if args.rerun_failed:
        previous = {r['name']: r for r in previous_results(args.rerun_failed)
                    if r['status'] in ('failed', 'interrupted', 'not run')}
        steps = [s for s in steps if s['name'] in previous]
    if args.only:
        names = set(args.only)
        unknown = names - {s['name'] for s in steps} - {s['group'] for s in steps}
        if unknown:
            parser.error(f'unknown steps or groups: {", ".join(sorted(unknown))} (see --list)')
        named = [s for s in steps if s['name'] in names or s['group'] in names]
        if (args.quick or all(s.get('optional') for s in named)) and not args.rerun_failed:
            # Opt-in steps alone, or with --quick any: added to the rest.
            steps = [s for s in steps if not s.get('optional') or s in named]
        else:
            steps = named
    elif not args.rerun_failed:
        steps = [s for s in steps if not s.get('optional')]
    if (args.rerun_failed or args.only) and steps:
        # The build steps go first in a rerun or a chosen set too: the CLI jar from an earlier checkout
        # would otherwise test the old engine (a rerun once did, until a later step rebuilt it).
        build = [s for s in ordered(builtin_steps(args)) if s['group'] == 'build' and s not in steps]
        steps = build + steps
    if args.skip:
        unknown = set(args.skip) - {s['name'] for s in steps} - {s['group'] for s in steps}
        if unknown:
            parser.error(f'unknown steps or groups to skip: {", ".join(sorted(unknown))} (see --list)')
        steps = [s for s in steps if s['name'] not in args.skip and s['group'] not in args.skip]
    if args.list:  # what this command would run (with no names: the opt-in steps too, marked)
        shown = steps
        if not args.only and not args.rerun_failed:
            shown = [s for s in ordered(builtin_steps(args) + local)
                     if s in steps or (not args.quick and s.get('optional') and s['name'] not in args.skip and s['group'] not in args.skip)]
        for s in shown:
            print(f"{s['group']:14} {s['name']}{'  (only when named)' if s.get('optional') else ''}")
        return
    missing = [p for p in ('tools/ingest_series.py', 'tests/ci', 'mod-common', 'fabric-mod', 'tests/fixtures')
               if not (REPO / p).exists()]
    if missing:
        parser.error(f'{REPO} is not a whole checkout of the repository (no {", ".join(missing)}): clone it, '
                     'then add your own files (tmp/, Sample Worlds/) to the clone')

    out = args.out
    if out is None:
        out = base = REPO / 'tmp' / 'overnight' / time.strftime('%Y-%m-%d-%H%M')
        n = 2
        while out.exists():  # two runs in one minute
            out, n = base.with_name(f'{base.name}-{n}'), n + 1
    out = out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    summary_txt = out / 'summary.txt'
    results = []

    def note(line: str):
        print(line, flush=True)
        with open(summary_txt, 'a', encoding='utf-8') as f:
            f.write(line + '\n')

    note(f'Long run {time.strftime("%Y-%m-%d %H:%M")} on {sys.platform}, steps: {" ".join(s["name"] for s in steps)}')
    if args.quick:
        note(f'Quick: about a third of the full run; this machine takes share {args.share} of the versions in the in-game tests')
    keep_free = args.keep_free_gb * GB
    free, folder = least_free()
    note(f'{free / GB:.1f} GB free on the fullest disk the steps write to ({folder}); the run keeps {args.keep_free_gb:g} GB free'
         + ('; lean caches' if args.lean else '; --lean deletes cached games as it goes' if free < 40 * GB else ''))
    switched = java_for_builds()
    if switched:
        note(switched)
    if WINDOWS and not long_paths_enabled():
        note('Note: Windows long paths are off, so Python cannot read files whose paths are over 260 characters, as '
             'deeply nested mod data in a world can have. To turn them on (as administrator, once): reg add '
             'HKLM\\SYSTEM\\CurrentControlSet\\Control\\FileSystem /v LongPathsEnabled /t REG_DWORD /d 1 /f')
    if (sys.platform.startswith('linux') and any(str(c).endswith('ingest_series.py') for s in steps for c in s['cmd'])
            and not (shutil.which('7z') or shutil.which('7zz') or shutil.which('bsdtar'))):
        note('Note: neither 7-Zip nor bsdtar is installed, so sources in .7z or .rar archives cannot be extracted (zip '
             'archives still can). To install them: sudo apt install libarchive-tools 7zip (or your system\'s packages)')
    interrupted = False
    space_noted = False

    def note_space():  # once, the first time a step lacks room
        nonlocal space_noted
        if not space_noted:
            space_noted = True
            line = time_machine_note()
            if line:
                note(f'   {line}')

    with KeepAwake():
        for step in steps:
            name = step['name']
            log = out / f'{name}.log'
            missing = [str(p) for p in step.get('inputs', []) if not Path(p).exists()]
            if step.get('platforms') and sys.platform not in step['platforms']:
                missing = [f'a {" or ".join(step["platforms"])} machine']
            if step.get('curseforge') and not has_curseforge_key():
                missing = ['a CurseForge key (CURSEFORGE_API_KEY, or CURSEFORGE_ORGANIZATION_KEY in tmp/.env)']
            if args.lean and not missing:  # room for what the step says it writes, if more than lean's own
                lean.make_room(max(lean.target_free(), keep_free + step.get('disk_gb', 0) * GB + GB),
                               log=lambda line: note(f'   {line}'))
            free, folder = least_free()
            if not missing and free < keep_free + step.get('disk_gb', 0) * GB:
                missing = [f'{keep_free / GB + step.get("disk_gb", 0):.0f} GB free on the disk holding {folder} '
                           f'(it has {free / GB:.1f} GB)']
            note(f'== {time.strftime("%H:%M:%S")} {name}')
            if missing:
                results.append({'name': name, 'group': step['group'], 'status': 'skipped', 'minutes': 0,
                                'reason': 'missing ' + ', '.join(missing[:3])})
                note(f'   skipped: missing {", ".join(missing[:3])}')
                if 'GB free on the disk' in missing[0]:
                    note_space()
                continue
            fill = {'python': sys.executable, 'out': str(out), 'repo': str(REPO)}
            cmd = [str(c).format(**fill) if isinstance(c, str) else c for c in step['cmd']]
            env = {**os.environ, **step.get('env', {}), **({'DRAGONBACKUP_LEAN_CACHE': '1'} if args.lean else {}),
                   **({'DRAGONBACKUP_TEST_SHARE': args.share} if args.quick else {})}
            started = time.monotonic()
            status = 'failed'
            # Test steps get their own temporary folders (deleted after the step; failed tests' logs
            # are kept in failure-logs): pytest's shared one can end the session with a crash on
            # Windows (a file a game held open in it), which hides the failures.
            basetemp = Path(tempfile.gettempdir()) / 'dragonbackup-long-run' / f'{out.name}-{name}'
            basetemp.parent.mkdir(exist_ok=True)  # pytest makes only the last folder
            try:
                if step.get('pytest'):
                    cache = out / 'pytest-cache' / name
                    # A failed test step again: only its failed tests (a stopped one runs whole).
                    if previous.get(name, {}).get('status') == 'failed' and (args.rerun_failed / 'pytest-cache' / name).exists():
                        shutil.copytree(args.rerun_failed / 'pytest-cache' / name, cache, dirs_exist_ok=True)
                        cmd += ['--last-failed', '--last-failed-no-failures', 'none']
                    cmd += ['-o', f'cache_dir={cache}', f'--basetemp={basetemp}', *args.pytest_args.split()]
                    env['DRAGONBACKUP_FAILURE_LOGS'] = str(out / 'failure-logs' / name)
                    code = run_command(cmd, log, step.get('cwd', REPO), env, keep_free)
                    if code == 0:
                        status = 'ok'
                    elif code == 1:
                        # Tests failed (not a crash of pytest itself): once more, only those.
                        with open(log, 'a', encoding='utf-8') as f:
                            f.write('\n==== rerunning the failed tests ====\n')
                        retry = [c for c in cmd if c not in ('--last-failed', '--last-failed-no-failures', 'none')
                                 and not c.startswith('--basetemp=')]
                        retry += ['--last-failed', '--last-failed-no-failures', 'none', f'--basetemp={basetemp}-rerun']
                        env['DRAGONBACKUP_FAILURE_LOGS'] = str(out / 'failure-logs' / f'{name}-rerun')
                        code = run_command(retry, log, step.get('cwd', REPO), env, keep_free)
                        status = 'passed on rerun' if code == 0 else 'failed'
                else:
                    code = run_command(cmd, log, step.get('cwd', REPO), env, keep_free)
                    status = 'ok' if code == 0 else 'failed'
                if code == DISK_STOP:  # its log ends saying so; --rerun-failed runs it whole, as one Ctrl-C stopped
                    status = 'interrupted'
                    for folder in work_folders(cmd, out):  # half-made downloads and copies the next steps need room for
                        shutil.rmtree(folder, ignore_errors=True)
                        note(f'   removed its work folder {folder}')
                    note_space()
            except KeyboardInterrupt:
                status, interrupted = 'interrupted', True
            if step.get('pytest'):
                for folder in (basetemp, Path(f'{basetemp}-rerun')):
                    shutil.rmtree(folder, ignore_errors=True)
            minutes = round((time.monotonic() - started) / 60, 1)
            results.append({'name': name, 'group': step['group'], 'status': status, 'minutes': minutes, 'log': str(log)})
            note(f'   {status} after {minutes} min ({log.name})')
            for line in tail(log):
                note(f'   | {line}')
            if interrupted:
                break
    # Steps a Ctrl-C kept from running: --rerun-failed runs them too.
    done = {r['name'] for r in results}
    results += [{'name': s['name'], 'group': s['group'], 'status': 'not run', 'minutes': 0} for s in steps if s['name'] not in done]
    note(f'{"Interrupted" if interrupted else "Done"} {time.strftime("%Y-%m-%d %H:%M")}: '
         + ', '.join(f'{sum(r["status"] == s for r in results)} {s}'
                     for s in ('ok', 'passed on rerun', 'failed', 'skipped', 'interrupted', 'not run')
                     if any(r['status'] == s for r in results)))
    (out / 'summary.json').write_text(json.dumps({'out': str(out), 'steps': results}, indent=1))
    if args.record:
        args.record.parent.mkdir(parents=True, exist_ok=True)
        reports = sorted(out.glob('*/report.txt')) + sorted(out.glob('*/*/report.txt')) + sorted(out.glob('*-report.txt'))
        with open(args.record, 'a', encoding='utf-8') as f:
            f.write(f'\n## Long run {out.name} ({sys.platform})\n\n```\n{summary_txt.read_text(encoding="utf-8")}')
            for report in reports:
                f.write(f'\n--- {report.relative_to(out).as_posix()}\n{report.read_text(encoding="utf-8", errors="replace")}')
            f.write('```\n')
    sys.exit(0 if all(r['status'] in ('ok', 'skipped') for r in results) else 1)


if __name__ == '__main__':
    main()
