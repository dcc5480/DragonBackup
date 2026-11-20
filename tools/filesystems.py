"""Backups and restores with the store, or the world, on other filesystems: case-sensitive
APFS, HFS+ (Mac OS Extended), exFAT and FAT32, each on a small disk image (macOS:
python3 tools/filesystems.py [--big]); or on folders already mounted, on any system
(--mounted PATH...: each one's name is its folder's; tools/linux_test_mounts.sh makes FAT32,
exFAT, Btrfs, XFS, ext4, SMB and NFS ones on Linux). --bind WORLD backs up a world with a
filesystem mounted inside it, which is walked into like any folder.

For each filesystem:
- store there: two backups of a world on the main disk, verify --deep, the second restored
  to the main disk, validated and compared exactly (links, the executable bit, names with
  accents);
- world there: the world copied onto it (what the filesystem can hold of it), backed up to a
  store on the main disk, restored onto it, validated and compared;
- world copied as mods do: the world there copied there with the mods' commands before a
  backup (cp -c -a on macOS, cp -a --reflink=auto on Linux, then plain cp -a), exactly and
  with its times, and cloned where the filesystem makes clones (Btrfs, XFS, APFS);
- links: a snapshot with a symbolic link restored onto it (FAT32 and exFAT hold no links:
  the restore must name the link and restore the rest).
--big adds a file over 4 GB (zeros, so the store stays small) restored onto FAT32, which
cannot hold it: the restore must fail by name, not quietly cut the file short.
Exits 1 if anything behaves otherwise. Writes only under --work and the images it mounts.
"""
import argparse
import os
import re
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
    try:
        os.symlink('notes.txt', world / 'data' / 'notes-link.txt')
    except OSError:
        pass  # Windows without developer mode or an administrator: no link to check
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


def mod_copy(src: Path, dest: Path) -> tuple:
    """src's contents copied to dest with the commands the mods run before a backup on this
    system (BackupProcess.copyTree): a clone where the filesystem makes them (cp -c on macOS,
    cp --reflink=auto on Linux), else a plain cp -a. Returns (ok, command used, errors)."""
    attempts = [['cp', '-c', '-a'], ['cp', '-a']] if sys.platform == 'darwin' else [['cp', '-a', '--reflink=auto'], ['cp', '-a']]
    errors = []
    for attempt in attempts:
        shutil.rmtree(dest, ignore_errors=True)
        dest.mkdir()
        proc = subprocess.run(attempt + [f'{src}/.', str(dest)], capture_output=True, text=True)
        if proc.returncode == 0:
            return True, ' '.join(attempt), errors
        errors.append(f"{' '.join(attempt)}: {proc.stderr.strip().splitlines()[-1] if proc.stderr.strip() else proc.returncode}")
    return False, '', errors


def clones(folder: Path) -> bool:
    """Whether a file copied within folder can be a clone (copy on write) there."""
    a, b = folder / 'clone-probe', folder / 'clone-probe-copy'
    try:
        a.write_bytes(os.urandom(1 << 20))
        if sys.platform == 'darwin':
            # clonefile(2) itself: cp -c quietly copies where it cannot clone.
            import ctypes
            libc = ctypes.CDLL(None, use_errno=True)
            return libc.clonefile(os.fsencode(a), os.fsencode(b), 0) == 0
        return subprocess.run(['cp', '--reflink=always', str(a), str(b)], capture_output=True).returncode == 0
    finally:
        a.unlink(missing_ok=True)
        b.unlink(missing_ok=True)


def fs_type(folder: Path) -> str:
    """The filesystem's type (Linux: from /proc/self/mounts, the mount nearest folder), or ''."""
    mounts = Path('/proc/self/mounts')
    if not mounts.exists():
        return ''
    best, kind = '', ''
    target = str(folder.resolve())
    for line in mounts.read_text().splitlines():
        parts = line.split()
        point = re.sub(r'\\([0-7]{3})', lambda m: chr(int(m.group(1), 8)), parts[1])
        if (target == point or target.startswith(point.rstrip('/') + '/')) and len(point) >= len(best):
            best, kind = point, parts[2]
    return kind


def check_mod_copy(name: str, there: Path, mount: Path, checks: 'Checks'):
    """The world on the filesystem copied there as the mods copy it before a backup: exact,
    times kept, and cloned where the filesystem makes clones (Btrfs, XFS, APFS)."""
    started = time.monotonic()
    copy = mount / 'world-copy'
    ok, used, errors = mod_copy(there, copy)
    problems = list(errors) if not ok else compare(there, copy, exact=True)[0]
    kind = fs_type(mount)
    reset = 0
    if ok:
        # As the mods do after every world copy (TreeCopy.keepTimes): sshfs sets a file's time
        # again after cp set it; the times are set once more where they differ.
        for p in there.rglob('*'):
            q = copy / p.relative_to(there)
            if p.is_file() and not p.is_symlink() and q.exists() and int(p.stat().st_mtime) != int(q.stat().st_mtime):
                os.utime(q, ns=(q.stat().st_atime_ns, p.stat().st_mtime_ns))
                reset += 1
        time.sleep(1)  # a late write would change them again
    if ok:
        for p in there.rglob('*'):
            q = copy / p.relative_to(there)
            if p.is_file() and not p.is_symlink() and q.exists() and int(p.stat().st_mtime) != int(q.stat().st_mtime):
                problems.append(f'{p.relative_to(there)}: modification time not kept')
                break
    cloned = clones(mount)
    expected = kind in ('btrfs', 'xfs') or name.startswith('apfs')
    if expected and not cloned:
        problems.append(f'no clones on {kind or name}, which makes them')
    how = (f"{used}, {'cloned' if cloned else 'copied (no clones here)'}" + (f'; first tried {errors[0]}' if ok and errors else '')
           + (f'; {reset} file times set again after cp, as mods do' if reset else ''))
    checks.add(name, 'world copied as mods do', not problems, '; '.join(problems[:3]) or how, started)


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
        if os.path.islink(world / 'data' / 'notes-link.txt') and not os.path.islink(out / 'data' / 'notes-link.txt'):
            problems.append('data/notes-link.txt is not a link')
        if os.name != 'nt' and not os.stat(out / 'data' / 'run.sh').st_mode & stat.S_IXUSR:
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
        check_mounted(name, mount, world, base, checks, big)
    finally:
        subprocess.run(['hdiutil', 'detach', str(mount), '-force', '-quiet'])
        image.unlink(missing_ok=True)


def check_mounted(name: str, mount: Path, world: Path, base: Path, checks: Checks, big: bool):
    """The checks on a filesystem mounted at mount (what they write there is removed after)."""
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
        check_mod_copy(name, there, mount, checks)

        # A snapshot with a link restored onto it.
        started = time.monotonic()
        onto = mount / 'with-link'
        code, text = run_cli('--store', store, 'restore', '1', onto, '--keep-free', '0')
        files_ok = (onto / 'data' / 'notes.txt').exists() and (onto / ACCENTED / 'été.txt').exists()
        if not os.path.islink(world / 'data' / 'notes-link.txt'):
            ok = code == 0 and files_ok
            note = 'no link in the world (this user cannot make links)' if ok else f'exit {code}: {text.strip()[-300:]}'
        elif links:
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
        for made in ('store', 'world', 'restored', 'with-link', 'big', 'links-probe', 'world-copy', 'clone-probe', 'clone-probe-copy'):
            target = mount / made
            if target.is_symlink() or target.is_file():
                target.unlink()
            elif target.exists():
                shutil.rmtree(target, ignore_errors=True)
        # The world changed for the store check: back as it was for the next filesystem.
        (world / 'data' / 'notes.txt').write_text('notes')
        (world / 'data' / 'new.txt').unlink(missing_ok=True)


def is_mount(path: Path) -> bool:
    """Whether a filesystem is mounted at path: on Linux by /proc/self/mounts, as os.path.ismount
    misses a bind mount of a folder of the same filesystem."""
    mounts = Path('/proc/self/mounts')
    if mounts.exists():
        decode = lambda s: re.sub(r'\\([0-7]{3})', lambda m: chr(int(m.group(1), 8)), s)
        return str(path.resolve()) in {decode(line.split()[1]) for line in mounts.read_text().splitlines()}
    return os.path.ismount(path)


def check_bind(world: Path, base: Path, checks: Checks):
    """A filesystem mounted inside the world (a bind mount): backed up as if its files were
    there, unlike a link, and restored as ordinary folders."""
    started = time.monotonic()
    inside = [p for p in world.rglob('*') if p.is_dir() and is_mount(p)]
    if not inside:
        checks.add('bind', 'mounted inside the world', False, f'nothing is mounted inside {world}', started)
        return
    store, out = base / 'bind-store', base / 'bind-restored'
    code, text = run_cli('--store', store, 'backup', world, '--no-environment')
    if code == 0:
        code, text = run_cli('--store', store, 'restore', '0', out)
    problems = compare(world, out, exact=True)[0] if code == 0 else [text.strip()[-300:]]
    if code == 0 and not any((out / p.relative_to(world)).is_dir() and not os.path.islink(out / p.relative_to(world))
                             for p in inside):
        problems.append('the mounted folder was not restored as a folder')
    checks.add('bind', 'mounted inside the world', not problems, '; '.join(problems[:3]), started)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--work', type=Path, default=REPO / 'tmp' / 'filesystems')
    parser.add_argument('--only', nargs='+', choices=[f[0] for f in FILESYSTEMS])
    parser.add_argument('--big', action='store_true', help='also a file over 4 GB restored onto FAT32')
    parser.add_argument('--mounted', nargs='+', type=Path, default=[],
                        help='folders already mounted to check instead of macOS disk images (named after the folder; '
                             'one named fat32 gets the --big check)')
    parser.add_argument('--bind', type=Path, help='a world folder with a filesystem mounted inside it')
    args = parser.parse_args()
    if not args.mounted and not args.bind and sys.platform != 'darwin':
        raise SystemExit('disk images through hdiutil are macOS only: give --mounted folders (tools/linux_test_mounts.sh)')
    base = args.work.resolve()
    shutil.rmtree(base, ignore_errors=True)
    base.mkdir(parents=True, exist_ok=True)  # Finder may write .DS_Store while it is removed
    world = make_world(base)
    checks = Checks()
    if args.mounted or args.bind:
        for mount in args.mounted:
            if not mount.is_dir():
                checks.add(mount.name, 'mounted', False, f'{mount} is not a folder (not mounted?)', time.monotonic())
                continue
            check_mounted(mount.name, mount.resolve(), world, base, checks, args.big)
        if args.bind:
            check_bind(args.bind.resolve(), base, checks)
    else:
        for name, fs in FILESYSTEMS:
            if not args.only or name in args.only:
                check_filesystem(name, fs, world, base, checks, args.big)
    checks.print()
    shutil.rmtree(base, ignore_errors=True)
    sys.exit(1 if checks.failed else 0)


if __name__ == '__main__':
    main()
