"""Store format 12: backups record each file's and region file's modification time, a macOS
Finder alias's flag (the only extended attribute kept, the alias going to the private section)
and empty folders; restores set them again. Files unchanged in size and time since the last
backup are not read again, except as the safeguards say."""
import json
import os
import sqlite3
import time
from datetime import datetime
import subprocess
import sys

import pytest
from conftest import cli, corpus_versions, manifest, payload
from java_cli import java_env, java_executable

from test_end_to_end import write_world

LARGE = 64 << 20  # LargeFiles.THRESHOLD: stored in parts, restored as a stream
BOOKMARK = b'book\0\0\0\0mark'
FINDER_INFO = 'com.apple.FinderInfo'


def backup(store, root, *extra, jvm_args=()):
    proc = cli('--store', str(store), 'backup', str(root), '--no-environment', *extra, jvm_args=jvm_args)
    assert proc.returncode == 0, proc.stdout + proc.stderr


def age(root, seconds=3600):
    """Every file's time set seconds back, as files not touched since well before a backup."""
    t = time.time() - seconds
    for p in root.rglob('*'):
        if p.is_file():
            os.utime(p, (t, t))


def not_read(store, version):
    return manifest(store, version)['stats']['files_not_read_again']


def ms(path):
    return path.stat().st_mtime_ns // 1_000_000


def epoch(utc):
    """A manifest's time in seconds. Java leaves out a fraction's last zeros (46.79Z), which
    Python 3.10's fromisoformat does not read."""
    seconds, _, fraction = utc.rstrip('Z').partition('.')
    return datetime.fromisoformat(seconds + '+00:00').timestamp() + float(f'0.{fraction or 0}')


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

    # The alias (its target's full path) and bookmark-like data go to the private section.
    entries = payload(store, 0)['other_files']
    assert 'Saves alias' not in entries and 'bookmark-like' not in entries
    assert 'attrs' not in entries['notes.txt']
    private = payload(store / 'private' / 'store', 0)['other_files']
    kept = finder_info(b'fdrp', b'MACS', 0x8000)
    assert private['Saves alias']['attrs'] == {FINDER_INFO: kept.hex()}
    assert 'attrs' not in private['bookmark-like']

    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert xattr_read(out / 'Saves alias') == kept
    assert xattr_read(out / 'notes.txt') is None and xattr_read(out / 'bookmark-like') is None
    assert (out / 'Saves alias').read_bytes() == alias.read_bytes()


def test_empty_folders_are_kept(tmp_path):
    source, store, out = tmp_path / 'source', tmp_path / 'store', tmp_path / 'out'
    for d in ('empty', 'nested/deeper', 'secret/old', 'only-left-out', 'kept'):
        (source / d).mkdir(parents=True)
    (source / 'level.dat').write_bytes(b'level')
    (source / 'kept' / 'file.txt').write_text('file')
    (source / 'only-left-out' / 'cache.tmp').write_text('left out')
    backup(store, source, '--exclude', '*.tmp', '--private', 'secret/')
    assert manifest(store, 0)['empty_dirs'] == ['empty', 'nested/deeper', 'only-left-out']
    assert manifest(store / 'private' / 'store', 0)['empty_dirs'] == ['secret/old']

    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    dirs = sorted(p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_dir())
    assert dirs == ['empty', 'kept', 'nested', 'nested/deeper', 'only-left-out', 'secret', 'secret/old']
    assert not any((out / 'only-left-out').iterdir())


def test_unchanged_files_are_not_read_again(tmp_path):
    source, store = tmp_path / 'source', tmp_path / 'store'
    write_world(source, corpus_versions()[-1], 'a')
    (source / 'config.txt').write_text('setting=1')
    (source / 'big.bin').write_bytes(os.urandom(17 << 20))
    (source / 'mapped.dat').write_bytes(bytes(1 << 20))  # as Applied Energistics 2's compass files
    age(source)
    backup(store, source)
    assert not_read(store, 0) == 0  # nothing to compare with

    backup(store, source)
    files = [p for p in source.rglob('*') if p.is_file()]
    assert not_read(store, 1) == len(files)
    assert payload(store, 1) == payload(store, 0)

    # A change keeping size and time: a small file is not read again until its turn in the
    # rolling read (off here), nor a larger one changed outside its sample; one changed where
    # its sample reads is read again, and so is a region file whose header changed.
    t = (source / 'config.txt').stat().st_mtime
    flip = lambda at: lambda b: b[:at(b)] + bytes([b[at(b)] ^ 1]) + b[at(b) + 1:]  # noqa: E731
    for path, change in ((source / 'config.txt', lambda b: b.replace(b'1', b'2')),
                         (source / 'big.bin', flip(lambda b: len(b) // 2)),
                         (source / 'mapped.dat', flip(lambda b: 300_000)),
                         (source / 'region' / 'r.0.0.mca', flip(lambda b: 4096))):
        path.write_bytes(change(path.read_bytes()))
        os.utime(path, (t, t))
    backup(store, source)
    assert not_read(store, 2) == len(files) - 2
    files2 = payload(store, 2)
    for name in ('config.txt', 'mapped.dat'):
        assert files2['other_files'][name] == payload(store, 1)['other_files'][name]
    assert files2['other_files']['big.bin'] != payload(store, 1)['other_files']['big.bin']

    backup(store, source, '--read-all')
    assert not_read(store, 3) == 0
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore-files', '3', str(out), '--path', 'config.txt', '--path', 'mapped.dat').returncode == 0
    assert (out / 'config.txt').read_text() == 'setting=2'
    assert (out / 'mapped.dat').read_bytes() == (source / 'mapped.dat').read_bytes()


def test_the_rolling_read_finds_a_change_without_a_new_time(tmp_path):
    """A mod's file of 1 MiB written through a memory map on Windows changes with the same size,
    time and sample: the rolling read finds it within its number of backups, and every backup
    reads it from then on, so its next change is in the next backup."""
    every, source, store = 4, tmp_path / 'source', tmp_path / 'store'
    source.mkdir()
    for name in ('a.dat', 'b.dat', 'c.dat', 'mapped.dat'):  # mapped.dat's turn is not the first
        (source / name).write_bytes(bytes(1 << 20))
    age(source)
    mapped = source / 'mapped.dat'
    t = mapped.stat().st_mtime

    def change(at):
        data = bytearray(mapped.read_bytes())
        data[at] ^= 1
        mapped.write_bytes(bytes(data))
        os.utime(mapped, (t, t))

    def stored(version):
        out = tmp_path / f'out-{version}'
        proc = cli('--store', str(store), 'restore-files', str(version), str(out), '--path', 'mapped.dat')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return (out / 'mapped.dat').read_bytes()

    jvm = (f'-Ddragonbackup.rereadEvery={every}',)
    backup(store, source, jvm_args=jvm)
    change(300_000)
    found = None
    for version in range(1, every + 1):
        backup(store, source, jvm_args=jvm)
        if payload(store, version)['other_files']['mapped.dat'].get('read_always'):
            found = version
            break
    assert found and found > 1, 'found in its turn'
    assert stored(found) == mapped.read_bytes() != stored(found - 1)
    change(400_000)
    backup(store, source, jvm_args=jvm)
    assert stored(found + 1) == mapped.read_bytes()


def test_a_file_changed_without_a_new_time_is_read_by_every_backup_after(tmp_path):
    """A file a backup reading everything finds changed while its time stayed the same (a
    small file written through a memory map on Windows) is read by every backup from then on,
    so its later changes are not missed until the next full read."""
    source, store = tmp_path / 'source', tmp_path / 'store'
    source.mkdir()
    (source / 'level.dat').write_bytes(b'level')
    mapped = source / 'data' / 'mapped.dat'
    mapped.parent.mkdir()
    mapped.write_bytes(bytes(4096))
    age(source)
    t = mapped.stat().st_mtime

    def change(at):
        data = bytearray(mapped.read_bytes())
        data[at] ^= 1
        mapped.write_bytes(bytes(data))
        os.utime(mapped, (t, t))

    backup(store, source)
    change(100)
    backup(store, source)  # trusts its time: not read
    assert not_read(store, 1) == 2
    assert 'read_always' not in json.dumps(payload(store, 1)['other_files']['data/mapped.dat'])
    backup(store, source, '--read-all')  # the full read finds the change
    entry = payload(store, 2)['other_files']['data/mapped.dat']
    assert entry['read_always'] is True and entry['ref'] != payload(store, 1)['other_files']['data/mapped.dat']['ref']
    change(200)
    backup(store, source)
    assert not_read(store, 3) == 1, 'level.dat only'
    entry = payload(store, 3)['other_files']['data/mapped.dat']
    assert entry['read_always'] is True and entry['ref'] != payload(store, 2)['other_files']['data/mapped.dat']['ref']
    backup(store, source)  # unchanged: read, kept, still marked
    assert payload(store, 4)['other_files']['data/mapped.dat']['read_always'] is True
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '3', str(out)).returncode == 0
    assert (out / 'data' / 'mapped.dat').read_bytes() == mapped.read_bytes()


def test_files_modified_just_before_a_backup_are_read_again(tmp_path):
    source, store = tmp_path / 'source', tmp_path / 'store'
    source.mkdir()
    (source / 'level.dat').write_bytes(b'level')
    (source / 'recent.txt').write_text('recent')
    backup(store, source)
    # Modified a second before that backup read them (within the margin): read again.
    read_at = epoch(manifest(store, 0)['read_at'])
    for p in source.iterdir():
        os.utime(p, (read_at - 1, read_at - 1))
    backup(store, source)
    assert not_read(store, 1) == 0


def test_validation_does_not_read_again_what_the_backup_did_not(tmp_path):
    source, store = tmp_path / 'source', tmp_path / 'store'
    source.mkdir()
    (source / 'level.dat').write_bytes(b'level')
    (source / 'config.txt').write_text('setting=1')
    age(source)

    def mod_backup(*extra):
        proc = cli('mod-backup', '--world-path', str(source), '--store-path', str(store), '--validate',
                   '--copied-at', str(int(time.time() * 1000)), *extra)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return proc

    mod_backup()
    # A change keeping size and time: neither the backup nor its validation reads it...
    t = (source / 'config.txt').stat().st_mtime
    (source / 'config.txt').write_text('setting=2')
    os.utime(source / 'config.txt', (t, t))
    mod_backup()
    assert not_read(store, 1) == 2
    assert payload(store, 1)['other_files']['config.txt'] == payload(store, 0)['other_files']['config.txt']
    # ...until a backup reads everything (--read-all, once a day, or after a failed validation).
    mod_backup('--read-all')
    assert not_read(store, 2) == 0
    assert payload(store, 2)['other_files']['config.txt'] != payload(store, 1)['other_files']['config.txt']

    mod_backup()
    assert not_read(store, 3) == 1  # config.txt is read by every backup now: its time missed a change
    assert payload(store, 3)['other_files']['config.txt']['read_always'] is True
    with sqlite3.connect(store / 'store.db') as db:  # as a failed validation leaves it
        db.execute("INSERT INTO store_meta (key, value) VALUES ('read_all_next', '1')")
    mod_backup()
    assert not_read(store, 4) == 0
    mod_backup()
    assert not_read(store, 5) == 1  # once

    # What a backup reads and finds unchanged is not read a second time by its validation.
    def checked():
        lines = [line for p in (store / 'private' / 'logs').glob('*.log')
                 for line in p.read_text(errors='replace').splitlines() if 'validation PASSED' in line]
        return lines[-1]

    mod_backup('--read-all')
    assert not_read(store, 6) == 0 and 'read 0 file(s)' in checked(), checked()
    (source / 'config.txt').write_text('setting=3 changed')
    mod_backup('--read-all')
    assert not_read(store, 7) == 0 and 'read 1 file(s)' in checked(), checked()
