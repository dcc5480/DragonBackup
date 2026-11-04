"""Backups and restores with the store, or the world, on other filesystems: case-sensitive
APFS, HFS+ (Mac OS Extended), exFAT and FAT32, each on a small disk image (macOS only;
python3 tools/filesystems.py [--big]).

For each filesystem:
- store there: two backups of a world on the main disk, verify --deep, the second restored
  to the main disk, validated and compared exactly (links, the executable bit, names with
  accents);
- world there: the world copied onto it (what the filesystem can hold of it), backed up to a
  store on the main disk, restored onto it, validated and compared;
- links: a snapshot with a symbolic link restored onto it (FAT32 and exFAT hold no links:
  the restore must name the link and restore the rest).
--big adds a file over 4 GB (zeros, so the store stays small) restored onto FAT32, which
cannot hold it: the restore must fail by name, not quietly cut the file short.
Exits 1 if anything behaves otherwise. Writes only under --work and the images it mounts.
"""
import argparse
import os
import shutil
import stat
import subprocess
import sys
import time
import unicodedata
from pathlib import Path

sys.path[:0] = [str(Path(__file__).resolve().parent), str(Path(__file__).resolve().parents[1] / 'tests' / 'ci')]
from compare_worlds import compare  # noqa: E402
from java_cli import cli  # noqa: E402
from test_chunk_restore import VERSION  # noqa: E402
from test_end_to_end import write_world  # noqa: E402

REPO = Path(__file__).resolve().parents[1]
FILESYSTEMS = [('apfs-case', 'Case-sensitive APFS'), ('hfs', 'HFS+'), ('exfat', 'ExFAT'), ('fat32', 'MS-DOS FAT32')]
ACCENTED = unicodedata.normalize('NFC', 'données')


def make_world(root: Path) -> Path:
    world = root / 'world'
    write_world(world, VERSION, 'a')
    (world / 'data').mkdir(exist_ok=True)
    (world / 'data' / 'notes.txt').write_text('notes')
    (world / 'data' / 'run.sh').write_text('#!/bin/sh\n')
    (world / 'data' / 'run.sh').chmod(0o755)
    (world / ACCENTED).mkdir()
    (world / ACCENTED / 'été.txt').write_text('summer')
    (world / 'data' / ('long-name-' * 20 + '.txt')).write_text('long')
    os.symlink('notes.txt', world / 'data' / 'notes-link.txt')
    return world


def holds_links(folder: Path) -> bool:
    probe = folder / 'link-probe'
    try:
        os.symlink('x', probe)
        os.remove(probe)
        return True
    except OSError:
        return False


def copy_world(src: Path, dest: Path):
    """src copied to dest as far as dest's filesystem can hold it (links it refuses are left out)."""
    for root, dirs, files in os.walk(src):
        target = dest / Path(root).relative_to(src)
        target.mkdir(parents=True, exist_ok=True)
        for name in dirs + files:
            s = Path(root) / name
            if s.is_symlink():
                try:
                    os.symlink(os.readlink(s), target / name)
                except OSError:
                    pass
            elif s.is_file():
                shutil.copy2(s, target / name)


def run_cli(*args) -> tuple:
    proc = cli(*args)
    return proc.returncode, proc.stdout + proc.stderr


class Checks:
    def __init__(self):
        self.rows, self.failed = [], False

    def add(self, fs: str, case: str, ok: bool, note: str, started: float):
        self.rows.append((fs, case, 'ok' if ok else 'FAILED', f'{time.monotonic() - started:.1f}', note))
        self.failed |= not ok

    def print(self):
        for row in self.rows:
            print(f'{row[0]:10} {row[1]:24} {row[2]:7} {row[3]:>6} s  {row[4]}')


def same(world: Path, out: Path, skip_links: bool = False) -> list:
    problems, _ = compare(world, out, exact=True)
    if not skip_links:
        if not os.path.islink(out / 'data' / 'notes-link.txt'):
            problems.append('data/notes-link.txt is not a link')
        if not os.stat(out / 'data' / 'run.sh').st_mode & stat.S_IXUSR:
            problems.append('data/run.sh lost its executable bit')
    return problems


def check_filesystem(name: str, fs: str, world: Path, base: Path, checks: Checks, big: bool):
    image, mount = base / f'{name}.sparseimage', base / name
    subprocess.run(['hdiutil', 'create', '-size', '6g' if big and name == 'fat32' else '300m', '-type', 'SPARSE',
                    '-fs', fs, '-volname', name.upper().replace('-', '')[:11], '-quiet', str(image.with_suffix(''))],
                   check=True)
    mount.mkdir()
    subprocess.run(['hdiutil', 'attach', str(image), '-mountpoint', str(mount), '-nobrowse', '-quiet'], check=True)
    try:
        links = holds_links(mount)
        # The store on it: two backups, verify, the second restored to the main disk.
        started = time.monotonic()
        store = mount / 'store'
        code, text = run_cli('--store', store, 'backup', world, '--no-environment', '--keep-free', '0')
        (world / 'data' / 'notes.txt').write_text('notes, changed')
        (world / 'data' / 'new.txt').write_text('new')
        if code == 0:
            code, text = run_cli('--store', store, 'backup', world, '--no-environment', '--keep-free', '0')
        if code == 0:
            code, text = run_cli('--store', store, 'verify', 'all', '--deep')
        out = base / f'{name}-restored'
        if code == 0:
            code, text = run_cli('--store', store, 'restore', '1', out, '--keep-free', '0')
        if code == 0:
            code, text = run_cli('--store', store, 'validate', '1', out)
        problems = same(world, out) if code == 0 else [text.strip().splitlines()[-1] if text.strip() else f'exit {code}']
        checks.add(name, 'store there', not problems, '; '.join(problems[:3]), started)

        # The world on it: copied there, backed up to the main disk, restored there.
        started = time.monotonic()
        there = mount / 'world'
        copy_world(world, there)
        lost = [] if links else ['no link (the filesystem holds none)']
        local = base / f'{name}-store'
        code, text = run_cli('--store', local, 'backup', there, '--no-environment')
        back = mount / 'restored'
        if code == 0:
            code, text = run_cli('--store', local, 'restore', '0', back, '--keep-free', '0')
        if code == 0:
            code, text = run_cli('--store', local, 'validate', '0', back)
        problems = (compare(there, back, exact=True)[0] if code == 0
                    else [text.strip().splitlines()[-1] if text.strip() else f'exit {code}'])
        if os.stat(there / 'data' / 'notes.txt').st_mode & stat.S_IXUSR:
            lost.append('every file executable there')
        checks.add(name, 'world there', not problems, '; '.join(problems[:3] + lost), started)

        # A snapshot with a link restored onto it.
        started = time.monotonic()
        onto = mount / 'with-link'
        code, text = run_cli('--store', store, 'restore', '1', onto, '--keep-free', '0')
        files_ok = (onto / 'data' / 'notes.txt').exists() and (onto / ACCENTED / 'été.txt').exists()
        if links:
            ok = code == 0 and files_ok and os.path.islink(onto / 'data' / 'notes-link.txt')
            note = '' if ok else text.strip()[-300:]
        else:
            ok = code == 0 and files_ok and 'could not be made again' in text and 'notes-link.txt' in text
            note = 'link named, rest restored' if ok else f'exit {code}: {text.strip()[-300:]}'
        checks.add(name, 'snapshot with a link', ok, note, started)

        if big and name == 'fat32':
            started = time.monotonic()
            bigworld = base / 'big' / 'world'
            write_world(bigworld, VERSION, 'a')
            with open(bigworld / 'huge.dat', 'wb') as f:
                f.truncate((4 << 30) + (64 << 20))  # 4.06 GiB of zeros
            bigstore = base / 'big' / 'store'
            code, text = run_cli('--store', bigstore, 'backup', bigworld, '--no-environment')
            if code == 0:
                code, text = run_cli('--store', bigstore, 'restore', '0', mount / 'big', '--keep-free', '0')
            ok = code != 0 and 'huge.dat' in text
            checks.add(name, 'file over 4 GB', ok, text.strip().splitlines()[-1][:300] if text.strip() else f'exit {code}',
                       started)
    finally:
        subprocess.run(['hdiutil', 'detach', str(mount), '-force', '-quiet'])
        image.unlink(missing_ok=True)
        # The world changed for the store check: back as it was for the next filesystem.
        (world / 'data' / 'notes.txt').write_text('notes')
        (world / 'data' / 'new.txt').unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--work', type=Path, default=REPO / 'tmp' / 'filesystems')
    parser.add_argument('--only', nargs='+', choices=[f[0] for f in FILESYSTEMS])
    parser.add_argument('--big', action='store_true', help='also a file over 4 GB restored onto FAT32')
    args = parser.parse_args()
    if sys.platform != 'darwin':
        raise SystemExit('macOS only (disk images through hdiutil)')
    base = args.work.resolve()
    shutil.rmtree(base, ignore_errors=True)
    base.mkdir(parents=True, exist_ok=True)  # Finder may write .DS_Store while it is removed
    world = make_world(base)
    checks = Checks()
    for name, fs in FILESYSTEMS:
        if not args.only or name in args.only:
            check_filesystem(name, fs, world, base, checks, args.big)
    checks.print()
    shutil.rmtree(base, ignore_errors=True)
    sys.exit(1 if checks.failed else 0)


if __name__ == '__main__':
    main()
