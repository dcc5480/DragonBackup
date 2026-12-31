#!/usr/bin/env python3
"""Backups into a store on a nearly full disk (macOS: a small disk image made for the test).

A first world is backed up into a store on a fresh disk image; then a much larger world is
backed up into the same store with only a little space left (each of --free MB in turn,
filled up to with a filler file). However each of those backups ends, the store must still
deep-verify and its newest complete snapshot restore exactly, and a failed one must say the
disk is full; finally, with the filler gone,
the large backup must succeed and restore exactly. Those backups keep no space free
(--keep-free 0); then the space guard, in a second store holding only the first world: by
default a backup there is refused at once (less than 1 GB free), and one keeping some space
free, given half the room it needs above that, stops about when it reaches that space
(within the 40 MB a fast disk's write cache hides), with the store as before. The worlds are only read.

    python3 tools/full_disk.py --large WORLD
    python3 tools/full_disk.py --small WORLD --large WORLD --free 1 5 20 50 --size-mb 400

--large defaults to the "medium-1.21.11" world Sample Worlds/samples.json names, else the one
generate_series.py pregenerates for that role (tools/samples.py): about 90 MB, against the 400 MB
disk image. The generated series are too small for it; --small
defaults to the first generated 1.21.11 snapshot.

Results: OUT/report.json and OUT/report.txt (OUT defaults to tmp/full-disk/<time>).
"""
from __future__ import annotations

import argparse
import errno
import json
import os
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
import samples  # noqa: E402
import sensitive  # noqa: E402
from storeinfo import stored_paths  # noqa: E402

SMALL = REPO / 'Sample Worlds' / 'Generated' / '1.21.11' / 'series' / 'gen-0'
LARGE = samples.world('medium-1.21.11')[0]


def cli(*args) -> subprocess.CompletedProcess:
    return subprocess.run(java_command() + [str(a) for a in args], env=java_env(), capture_output=True, text=True)


def free_bytes(path: Path) -> int:
    st = os.statvfs(path)
    return st.f_bavail * st.f_frsize


def fill_to(volume: Path, free: int) -> None:
    """Fills the volume completely with a filler file, then shortens it by `free` bytes (APFS
    reports free space only roughly, so filling up to a reported amount overshoots)."""
    filler = volume / 'filler.bin'
    block = b'\0' * (1 << 20)
    with open(filler, 'ab') as f:
        try:
            while True:
                f.write(block)
                f.flush()
        except OSError:
            pass
    for size in (4096, 1):  # the last bits
        try:
            with open(filler, 'ab') as f:
                while True:
                    f.write(b'\0' * size)
                    f.flush()
        except OSError:
            pass
    # Shortening a file on a full APFS volume can itself fail for want of space: write it again shorter.
    size = filler.stat().st_size - free
    filler.unlink()
    with reopened(filler) as f:
        try:
            while size > 0:
                f.write(block[:min(size, len(block))])
                size -= len(block)
            f.flush()
        except OSError:
            pass
    settle(volume)


def reopened(path: Path, limit: float = 60):
    """Opens path to write once the volume has room for it: APFS frees a deleted file's space
    a while after the delete (macOS 14: even creating the new file failed for want of space)."""
    deadline = time.monotonic() + limit
    while True:
        try:
            return open(path, 'wb')
        except OSError as e:
            if e.errno != errno.ENOSPC or time.monotonic() > deadline:
                raise
            os.sync()
            time.sleep(0.5)


def settle(volume: Path, limit: float = 30) -> None:
    """Waits for the volume's free space to stop changing: on macOS 10.15, an APFS disk image
    went on freeing (or taking) tens of MB after the filler was rewritten, under the backup."""
    os.sync()
    deadline, last, steady = time.monotonic() + limit, free_bytes(volume), 0
    while steady < 3 and time.monotonic() < deadline:
        time.sleep(0.5)
        now = free_bytes(volume)
        steady, last = (steady + 1 if now == last else 0), now


def dir_size(path: Path) -> int:
    return sum(p.stat().st_size for p in path.rglob('*') if p.is_file())


def snapshots(store: Path) -> list:
    return sorted(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*_*.json')) if store.exists() else []


def restores_exactly(store: Path, number: int, source: Path, work: Path) -> list:
    target = work / f'restored-{number}'
    shutil.rmtree(target, ignore_errors=True)
    proc = cli('--store', store, '-q', 'restore', number, target)
    if proc.returncode != 0:
        return [f'restore failed: {(proc.stdout + proc.stderr)[-500:]}']
    stored = stored_paths(store, number)
    problems, _ = compare(source, target, exact=True,
                          skip=lambda p: p.relative_to(source).as_posix() not in stored and p.suffix != '.mcc')
    shutil.rmtree(target, ignore_errors=True)
    return problems


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--small', type=Path, default=SMALL)
    parser.add_argument('--large', type=Path, default=LARGE)
    parser.add_argument('--free', type=float, nargs='+', default=[0.5, 2, 8, 20, 40], help='MB left free for each attempt')
    parser.add_argument('--size-mb', type=int, default=400, help='size of the disk image')
    parser.add_argument('--out', type=Path)
    args = parser.parse_args()
    if args.large is None:
        parser.error('give --large WORLD (about 90 MB), name a medium-1.21.11 world in Sample Worlds/samples.json, or make '
                     'the generated one: python3 tools/harness/generate_series.py ' + ' '.join(samples.generate_command('medium-1.21.11')))
    if sys.platform != 'darwin':
        sys.exit('full_disk.py makes its disk image with hdiutil (macOS only, for now)')
    out = (args.out or REPO / 'tmp' / 'full-disk' / time.strftime('%Y-%m-%d-%H%M')).resolve()
    out.mkdir(parents=True, exist_ok=True)
    rows = []
    with tempfile.TemporaryDirectory(prefix='dragonbackup-fulldisk-') as tmp:
        work = Path(tmp)
        image, volume = work / 'disk.dmg', work / 'volume'
        subprocess.run(['hdiutil', 'create', '-size', f'{args.size_mb}m', '-fs', 'APFS', '-volname', 'DBFULL',
                        '-type', 'UDIF', str(image)], check=True, capture_output=True)
        volume.mkdir()
        subprocess.run(['hdiutil', 'attach', '-nobrowse', '-mountpoint', str(volume), str(image)], check=True,
                       capture_output=True)
        try:
            store, world = volume / 'store', work / 'world'
            sensitive.copy_tree(args.small.resolve(), world)
            first = cli('--store', store, '-q', 'backup', world, '--no-game-folder', '--keep-free', '0')
            if first.returncode != 0:
                sys.exit(f'the first backup failed: {first.stdout}{first.stderr}')
            good = {0: work / 'source-0'}
            sensitive.copy_tree(world, good[0])
            shutil.rmtree(world)
            sensitive.copy_tree(args.large.resolve(), world)
            for free_mb in args.free:
                fill_to(volume, int(free_mb * 1e6))
                before = snapshots(store)
                free_before = free_bytes(volume)
                started = time.monotonic()
                proc = cli('--store', store, '-q', 'backup', world, '--no-game-folder', '--keep-free', '0')
                row = {'free_mb': free_mb, 'free_at_start': free_before, 'free_at_end': free_bytes(volume),
                       'backup_exit': proc.returncode,
                       'seconds': round(time.monotonic() - started, 1),
                       'message': (proc.stdout + proc.stderr).strip().splitlines()[-1:] if proc.returncode else []}
                (volume / 'filler.bin').unlink()  # room for the checks (verify may write its log)
                after = snapshots(store)
                if proc.returncode == 0:
                    good[after[-1]] = work / f'source-{after[-1]}'
                    sensitive.copy_tree(world, good[after[-1]])
                verify = cli('--store', store, '-q', 'verify', 'all', '--deep')
                newest = max(good)
                row.update({'snapshots_before': len(before), 'snapshots_after': len(after),
                            'verify_deep_ok': verify.returncode == 0,
                            'verify_output': (verify.stdout + verify.stderr).strip().splitlines()[:3] if verify.returncode else [],
                            'newest_restores_exactly': not restores_exactly(store, newest, good[newest], work)})
                rows.append(row)
                print(json.dumps(row), flush=True)
            # The space guard, in a store of its own holding only the small world, so that the
            # large world is new to it however the backups above ended (on macOS 10.15 the one
            # with 40 MB free went through, leaving a guarded backup into the store nothing to
            # write). What the large world adds is measured in a store off the disk image.
            guard, measure, large = volume / 'guard-store', work / 'measure-store', work / 'large'
            world.rename(large)
            sensitive.copy_tree(good[0], world)
            for seeded_store in (guard, measure):
                seeded = cli('--store', seeded_store, '-q', 'backup', world, '--no-game-folder', '--keep-free', '0')
                if seeded.returncode != 0:
                    sys.exit(f'seeding {seeded_store.name} failed: {seeded.stdout}{seeded.stderr}')
            shutil.rmtree(world)
            large.rename(world)
            seeded_size = dir_size(measure)
            measured = cli('--store', measure, '-q', 'backup', world, '--no-game-folder', '--keep-free', '0')
            if measured.returncode != 0:
                sys.exit(f'measuring the large backup failed: {measured.stdout}{measured.stderr}')
            large_adds_mb = (dir_size(measure) - seeded_size) / 1e6
            shutil.rmtree(measure)
            # Refused at once by default (1 GB is never free here); keeping --keep-free free with
            # half of what the backup needs above that, stopped about when less is left, the store
            # as before. About: the guard looks every 20 ms, and the system counts data in its
            # write cache as written only later, tens of MB on a fast disk (21 MB past a 30 MB
            # reserve here), hence a reserve of 100 MB, of which 40 may go.
            guarded = []
            for keep_mb, fill_mb in ((None, 60), (100, round(100 + large_adds_mb / 2, 1))):
                fill_to(volume, int(fill_mb * 1e6))
                before = snapshots(guard)
                free_before = free_bytes(volume)
                proc = cli('--store', guard, '-q', 'backup', world, '--no-game-folder',
                           *(['--keep-free', f'{keep_mb}MB'] if keep_mb else []))
                settle(volume)
                left = free_bytes(volume)
                (volume / 'filler.bin').unlink()
                message = (proc.stdout + proc.stderr).strip().splitlines()[-1:]
                guarded.append({'keep_free_mb': keep_mb, 'free_mb': fill_mb, 'free_mb_before': round(free_before / 1e6, 1),
                                'large_adds_mb': round(large_adds_mb, 1), 'backup_exit': proc.returncode,
                                'free_mb_after': round(left / 1e6, 1), 'message': message,
                                'stopped_in_time': proc.returncode != 0 and 'backups keep at least' in ' '.join(message)
                                and snapshots(guard) == before and left >= min((keep_mb or 0) * 1e6, free_before) - 40e6,
                                'verify_deep_ok': cli('--store', guard, '-q', 'verify', 'all', '--deep').returncode == 0})
                print(json.dumps(guarded[-1]), flush=True)
            final = cli('--store', store, '-q', 'backup', world, '--no-game-folder', '--keep-free', '0')
            newest = snapshots(store)[-1]
            final_row = {'free_mb': None, 'backup_exit': final.returncode,
                         'verify_deep_ok': cli('--store', store, '-q', 'verify', 'all', '--deep').returncode == 0,
                         'newest_restores_exactly': final.returncode == 0 and not restores_exactly(store, newest, world, work)}
            rows.append(final_row)
            print(json.dumps(final_row), flush=True)
        finally:
            subprocess.run(['hdiutil', 'detach', '-force', str(volume)], capture_output=True)
    for r in rows[:-1]:  # a failure says why, in words a player understands
        r['says_disk_full'] = r['backup_exit'] == 0 or ' is full' in ' '.join(r.get('message') or [])
    ok = (all(r['verify_deep_ok'] and r['newest_restores_exactly'] for r in rows) and rows[-1]['backup_exit'] == 0
          and all(r['says_disk_full'] for r in rows[:-1]) and all(g['stopped_in_time'] and g['verify_deep_ok'] for g in guarded))
    lines = ['free MB  backup exit  verify deep  newest exact  message']
    lines += [f"{str(r['free_mb']):>7}  {r['backup_exit']:11}  {str(r['verify_deep_ok']):11}  {str(r['newest_restores_exactly']):12}  "
              f"{' '.join(r.get('message') or [])[:120]}" for r in rows]
    lines += ['', 'keep free MB  free MB  exit  free after  stopped in time  verify deep']
    lines += [f"{str(g['keep_free_mb'] or 'auto'):>12}  {g['free_mb']:7}  {g['backup_exit']:4}  {g['free_mb_after']:10}  "
              f"{str(g['stopped_in_time']):15}  {g['verify_deep_ok']}" for g in guarded]
    (out / 'report.json').write_text(json.dumps({'small': str(args.small), 'large': str(args.large), 'rows': rows,
                                                 'guarded': guarded}, indent=1))
    (out / 'report.txt').write_text('\n'.join(lines) + '\n')
    print('\n'.join(lines))
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()
