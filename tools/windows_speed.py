"""How fast the engine backs up, verifies and restores a world on this Windows machine, and
whether Microsoft Defender's real-time scanning is what slows it (python tools/windows_speed.py).

Times a first backup into a fresh store, a deep verify and a restore of WORLD (default: the
first "large" world Sample Worlds/samples.json names that is on this machine, else the one
generate_series.py pregenerates for that role (tools/samples.py), else the newest generated
1.21.11 series world). With
--exclusion (as an administrator) it runs again as is, then with WORLD and the work folder
excluded from Defender, and removes the exclusion afterwards. Only reads WORLD.
"""
import argparse
import shutil
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from java_cli import cli  # noqa: E402
import samples  # noqa: E402

REPO = Path(__file__).resolve().parents[1]
DEFAULT_WORLDS = [w for w, _ in samples.worlds('large')] + [REPO / 'Sample Worlds' / 'Generated' / '1.21.11' / 'series' / 'gen-7']


def powershell(command: str) -> subprocess.CompletedProcess:
    return subprocess.run(['powershell', '-NoProfile', '-Command', command], capture_output=True, text=True)


def size_of(folder: Path) -> int:
    return sum(p.stat().st_size for p in folder.rglob('*') if p.is_file() and not p.is_symlink())


def timed(label: str, *args) -> float:
    started = time.monotonic()
    proc = cli(*args)
    seconds = time.monotonic() - started
    if proc.returncode != 0:
        raise SystemExit(f'{label} failed:\n{proc.stdout[-2000:]}{proc.stderr[-2000:]}')
    return seconds


def run(world: Path, work: Path, mb: float) -> list:
    shutil.rmtree(work, ignore_errors=True)
    work.mkdir(parents=True)
    store, out = work / 'store', work / 'restored'
    rows = []
    for label, args in [('backup', ('--store', store, 'backup', world, '--no-environment')),
                        ('verify --deep', ('--store', store, 'verify', 'all', '--deep')),
                        ('restore', ('--store', store, 'restore', '0', out, '--keep-free', '0'))]:
        seconds = timed(label, *args)
        rows.append((label, seconds, mb / seconds))
    shutil.rmtree(work, ignore_errors=True)
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('world', nargs='?', type=Path)
    parser.add_argument('--work', type=Path, default=REPO / 'tmp' / 'windows-speed')
    parser.add_argument('--exclusion', action='store_true',
                        help='also run with the world and work folder excluded from Defender (needs an administrator)')
    args = parser.parse_args()
    world = args.world or next((w for w in DEFAULT_WORLDS if w.is_dir()), None)
    if world is None or not world.is_dir():
        raise SystemExit(f'no world to time: give one (looked for {", ".join(map(str, DEFAULT_WORLDS))})')
    work = args.work.resolve()
    mb = size_of(world) / 1e6
    status = powershell('(Get-MpComputerStatus).RealTimeProtectionEnabled').stdout.strip() or 'unknown'
    print(f'world: {world.name}, {mb:.0f} MB; Defender real-time protection: {status}')

    runs = [('as is', run(world, work, mb))]
    if args.exclusion:
        # Again as is first: the world is then in the file cache for both compared runs.
        runs.append(('as is, again', run(world, work, mb)))
        paths = f"'{world.resolve()}','{work}'"
        added = powershell(f'Add-MpPreference -ExclusionPath {paths}')
        if added.returncode != 0:
            raise SystemExit(f'could not add the exclusion (run as an administrator): {added.stderr.strip()}')
        try:
            runs.append(('world and work folder excluded', run(world, work, mb)))
        finally:
            powershell(f'Remove-MpPreference -ExclusionPath {paths}')
    for name, rows in runs:
        print(f'{name}: ' + '; '.join(f'{label} {seconds:.1f} s ({rate:.0f} MB/s)' for label, seconds, rate in rows))


if __name__ == '__main__':
    main()
