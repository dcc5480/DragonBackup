"""Store format 12: backups record each file's and region file's modification time, and a
macOS Finder alias's flag (the only extended attribute kept); restores set them again."""
import os
import subprocess
import sys

import pytest
from conftest import cli, corpus_versions, payload
from java_cli import java_env, java_executable

from test_end_to_end import write_world

LARGE = 64 << 20  # LargeFiles.THRESHOLD: stored in parts, restored as a stream
BOOKMARK = b'book\0\0\0\0mark'
FINDER_INFO = 'com.apple.FinderInfo'


def backup(store, root):
    proc = cli('--store', str(store), 'backup', str(root), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr


def ms(path):
    return path.stat().st_mtime_ns // 1_000_000


def whole_seconds():
    """Java 8 on macOS reads file times to the second (later versions and other systems, to
    the millisecond or finer); older Minecraft runs on it."""
    if sys.platform != 'darwin':
        return False
    proc = subprocess.run([java_executable(), '-version'], capture_output=True, text=True, env=java_env())
    return 'version "1.8' in proc.stderr


def test_restores_keep_modification_times(tmp_path):
    source, store = tmp_path / 'source', tmp_path / 'store'
    write_world(source, corpus_versions()[-1], 'a')
    (source / 'config').mkdir()
    (source / 'config' / 'settings.txt').write_text('settings')
    with open(source / 'big.bin', 'wb') as f:
        f.truncate(LARGE)
    files = [p for p in sorted(source.rglob('*')) if p.is_file()]
    times = {}
    for i, path in enumerate(files):
        t = 1_600_000_000_123 + i * 86_400_000 + i  # milliseconds, each file its own
        os.utime(path, ns=(t * 1_000_000, t * 1_000_000 + 456_789))
        times[path.relative_to(source).as_posix()] = t // 1000 * 1000 if whole_seconds() else t
    backup(store, source)

    recorded = payload(store, 0)
    assert recorded['regions']['region/r.0.0.mca']['_mtime'] == times['region/r.0.0.mca']
    assert recorded['regions']['poi/r.5.5.mca']['_mtime'] == times['poi/r.5.5.mca']  # no chunks
    assert recorded['other_files']['region/r.9.9.mca']['mtime'] == times['region/r.9.9.mca']  # zero bytes: a file
    assert recorded['other_files']['config/settings.txt']['mtime'] == times['config/settings.txt']
    assert recorded['other_files']['big.bin']['mtime'] == times['big.bin']

    for command in ('restore', 'restore-files'):
        out = tmp_path / command
        extra = [a for key in times for a in ('--path', key)] if command == 'restore-files' else []
        proc = cli('--store', str(store), command, '0', str(out), *extra)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        restored = {p.relative_to(out).as_posix(): ms(p) for p in out.rglob('*') if p.is_file()}
        assert restored == times, command

    # Only the time changed: a new snapshot with it, the old one restored with the old time.
    later = times['config/settings.txt'] + 5_000
    os.utime(source / 'config' / 'settings.txt', ns=(later * 1_000_000, later * 1_000_000))
    backup(store, source)
    assert payload(store, 1)['other_files']['config/settings.txt']['mtime'] == later
    for version, expected in ((0, times['config/settings.txt']), (1, later)):
        out = tmp_path / f'snapshot-{version}'
        proc = cli('--store', str(store), 'restore-files', str(version), str(out), '--path', 'config/settings.txt')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert ms(out / 'config' / 'settings.txt') == expected


def finder_info(type_, creator, flags, rest=b''):
    return (type_ + creator + flags.to_bytes(2, 'big') + rest).ljust(32, b'\0')


def xattr_write(path, value):
    subprocess.run(['/usr/bin/xattr', '-wx', FINDER_INFO, value.hex(), str(path)], check=True)


def xattr_read(path):
    proc = subprocess.run(['/usr/bin/xattr', '-px', FINDER_INFO, str(path)], capture_output=True, text=True)
    return bytes.fromhex(''.join(proc.stdout.split())) if proc.returncode == 0 else None


@pytest.mark.skipif(sys.platform != 'darwin', reason='Finder aliases are macOS only')
def test_a_finder_alias_stays_an_alias(tmp_path):
    source, store, out = tmp_path / 'source', tmp_path / 'store', tmp_path / 'out'
    source.mkdir()
    (source / 'level.dat').write_bytes(b'level')
    # An alias: bookmark data, Finder info with the alias flag (0x8000), a custom icon flag
    # (0x0400), a colour label and a window position, which are not kept.
    alias, labelled, unflagged = source / 'Saves alias', source / 'notes.txt', source / 'bookmark-like'
    alias.write_bytes(BOOKMARK + b'\0' * 52 + b'/Volumes/Games/saves')
    xattr_write(alias, finder_info(b'fdrp', b'MACS', 0x8000 | 0x0400 | 0x000E, b'\x00\x10\x00\x20'))
    labelled.write_text('a document with a colour label')
    xattr_write(labelled, finder_info(b'TEXT', b'ttxt', 0x000C))
    unflagged.write_bytes(BOOKMARK + b'not an alias')
    xattr_write(unflagged, finder_info(b'TEXT', b'ttxt', 0))
    backup(store, source)

    entries = payload(store, 0)['other_files']
    kept = finder_info(b'fdrp', b'MACS', 0x8000)
    assert entries['Saves alias']['attrs'] == {FINDER_INFO: kept.hex()}
    assert 'attrs' not in entries['notes.txt'] and 'attrs' not in entries['bookmark-like']

    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert xattr_read(out / 'Saves alias') == kept
    assert xattr_read(out / 'notes.txt') is None and xattr_read(out / 'bookmark-like') is None
    assert (out / 'Saves alias').read_bytes() == alias.read_bytes()
