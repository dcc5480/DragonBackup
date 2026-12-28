"""Jars stored by entries (store format 13): each entry once, new versions as diffs, and every
jar restored byte for byte, whatever kind of zip it is."""
import contextlib
import hashlib
import io
import json
import os
import random
import sqlite3
import struct
import subprocess
import zipfile
import zlib
from pathlib import Path

import pytest
from conftest import cli
from java_cli import java_command, java_env
from make_store_fixture import write_world


def noise(seed: int, size: int) -> bytes:
    return random.Random(seed).randbytes(size)


def text(seed: int, size: int) -> bytes:
    r = random.Random(seed)
    words = [b'minecraft:stone', b'public static final', b'java/lang/Object', b'ResourceLocation', b'getBlockState', b'{"parent":']
    out = bytearray()
    while len(out) < size:
        out += r.choice(words) + b' ' + str(r.randrange(1000)).encode() + b'\n'
    return bytes(out[:size])


def _standard_zlib() -> bool:
    """Whether this Python's zlib writes standard zlib's bytes (Windows builds use zlib-ng,
    whose entries the engine keeps compressed as they are, as it should)."""
    h = hashlib.sha256()
    for level in (1, 6, 9):
        c = zlib.compressobj(level, zlib.DEFLATED, -15)
        h.update(c.compress(text(1, 70000)) + c.flush())
    return h.hexdigest() == 'e415078be968d5574c4e9875f9c5b54afd7acb43543932060e0309d6fb67c270'


STANDARD_ZLIB = _standard_zlib()
# For tests about what the groups hold: entries the engine decompresses on any platform.
DECOMPRESSIBLE = zipfile.ZIP_DEFLATED if STANDARD_ZLIB else zipfile.ZIP_STORED


def jar(entries: dict, method=zipfile.ZIP_DEFLATED, level=6, comment=b'') -> bytes:
    out = io.BytesIO()
    with zipfile.ZipFile(out, 'w') as z:
        z.comment = comment
        for name, data in entries.items():
            info = zipfile.ZipInfo(name, (2026, 1, 2, 3, 4, 6))
            info.compress_type = method
            z.writestr(info, data, compresslevel=level)
    return out.getvalue()


def mod(version: int) -> dict:
    """A mod's jar contents: most classes the same from version to version, one edited, one new."""
    entries = {'META-INF/MANIFEST.MF': b'Manifest-Version: 1.0\nImplementation-Version: %d\n' % version}
    for i in range(40):
        entries[f'com/example/mod/Class{i}.class'] = text(i, 3000)
    edited = bytearray(text(100, 40000))
    edited[20000:20010] = b'version%03d' % version
    entries['com/example/mod/Edited.class'] = bytes(edited)
    entries[f'com/example/mod/New{version}.class'] = text(1000 + version, 2000)
    return entries


def backup(store, world):
    p = cli('--store', store, 'backup', world, '--no-environment')
    assert p.returncode == 0, p.stdout + p.stderr


def hashes(root: Path) -> dict:
    return {p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(root.rglob('*')) if p.is_file()}


def check_all(tmp_path, store, expected: list, label='r', versions=None):
    p = cli('--store', store, 'verify', 'all', '--deep')
    assert p.returncode == 0, p.stdout + p.stderr
    for i, want in enumerate(expected):
        if want is None:
            continue
        out = tmp_path / f'{label}{i}'
        p = cli('--store', store, 'restore', i if versions is None else versions[i], out)
        assert p.returncode == 0, p.stdout + p.stderr
        assert hashes(out) == want, f'snapshot {i} restored differently'


@contextlib.contextmanager
def db(store):
    """The store read-only, closed after (Windows will not replace a file still open)."""
    c = sqlite3.connect(f'file:{Path(store) / "store.db"}?mode=ro', uri=True)
    try:
        yield c
    finally:
        c.close()


def recompress(store, *extra) -> dict:
    """Runs recompress-jars, which stores the content of entries backups kept as in the jar."""
    p = cli('--store', store, 'recompress-jars', '--json', *extra)
    assert p.returncode == 0, p.stdout + p.stderr
    return json.loads(p.stdout.strip().splitlines()[-1])


def held_bytes(store) -> bytes:
    """Everything the store's jar groups hold, inflated."""
    with db(store) as c:
        return b''.join(zlib.decompress(d, -15) for (d,) in c.execute('SELECT data FROM jar_groups'))


def test_versions_of_a_renamed_jar_share_entries_and_restore_exactly(tmp_path):
    world = tmp_path / 'world'
    (world / 'mods').mkdir(parents=True)
    (world / 'level.dat').write_bytes(b'a world')
    store = tmp_path / 'store'
    expected = []
    for version in range(4):
        for old in (world / 'mods').glob('*'):
            old.unlink()
        (world / 'mods' / f'example-1.{version}.jar').write_bytes(jar(mod(version), method=DECOMPRESSIBLE))
        backup(store, world)
        expected.append(hashes(world))
    check_all(tmp_path, store, expected, label='kept')
    recompress(store)
    with db(store) as c:
        assert c.execute('SELECT value FROM store_meta WHERE key = "format_version"').fetchone()[0] == '13'
        assert c.execute('SELECT count(*) FROM files WHERE encoding = 3').fetchone()[0] == 4
        assert c.execute('SELECT count(*) FROM files WHERE path LIKE "%.jar" AND encoding != 3').fetchone()[0] == 0
        stored = c.execute('SELECT sum(length(meta)) + sum(length(data)) FROM jar_groups').fetchone()[0]
        recipes = c.execute('SELECT sum(length(data)) FROM files WHERE encoding = 3').fetchone()[0]
    one = len(jar(mod(0), method=DECOMPRESSIBLE))
    assert stored + recipes < one * 1.35, 'later versions should cost a small part of a whole jar'
    # The edited class, 40 KB, was diffed: the groups hold it whole once.
    held = held_bytes(store)
    assert held.count(text(100, 40000)[:15000]) == 1
    check_all(tmp_path, store, expected)


@pytest.mark.parametrize('level', [1, 6, 9])
def test_any_deflate_level_rebuilds_exactly(tmp_path, level):
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'a.jar').write_bytes(jar({f'f{i}': text(i, 70000) for i in range(3)}, level=level))
    store = tmp_path / 'store'
    backup(store, world)
    assert text(1, 70000) not in held_bytes(store), 'a first backup keeps entries as the jar has them'
    check_all(tmp_path, store, [hashes(world)], label='kept')
    done = recompress(store)
    if STANDARD_ZLIB:  # else kept as compressed, and still rebuilt exactly
        assert done['entries'] == 3 and done['verbatim'] == 0, done
        assert text(1, 70000) in held_bytes(store), 'the entry is held decompressed'
    check_all(tmp_path, store, [hashes(world)])


def zlib_ng_like(entries: dict) -> bytes:
    """A zip whose deflate streams standard zlib at no level writes (another memLevel)."""
    out = io.BytesIO()
    offsets = []
    for name, data in entries.items():
        c = zlib.compressobj(6, zlib.DEFLATED, -15, 9)
        body = c.compress(data) + c.flush()
        n = name.encode()
        offsets.append((n, out.tell(), zlib.crc32(data), len(body), len(data)))
        out.write(struct.pack('<IHHHHHIIIHH', 0x04034b50, 20, 0, 8, 0, 0, zlib.crc32(data), len(body), len(data), len(n), 0) + n + body)
    start = out.tell()
    for n, off, crc, cs, us in offsets:
        out.write(struct.pack('<IHHHHHHIIIHHHHHII', 0x02014b50, 20, 20, 0, 8, 0, 0, crc, cs, us, len(n), 0, 0, 0, 0, 0, off) + n)
    size = out.tell() - start
    out.write(struct.pack('<IHHHHIIH', 0x06054b50, 0, 0, len(offsets), len(offsets), size, start, 0))
    return out.getvalue()


def with_data_descriptors() -> bytes:
    class Unseekable(io.RawIOBase):
        def __init__(self):
            self.data = bytearray()

        def writable(self):
            return True

        def write(self, b):
            self.data += bytes(b)
            return len(b)
    target = Unseekable()
    with zipfile.ZipFile(target, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('a.class', text(1, 5000))
        z.writestr('b.class', text(2, 5000))
    return bytes(target.data)


def overlapping() -> bytes:
    """Two central directory records naming the same bytes."""
    data = bytearray(jar({'a.txt': text(5, 2000)}))
    end = data.rfind(b'PK\x05\x06')
    cd = struct.unpack('<I', data[end + 16:end + 20])[0]
    record = bytes(data[cd:end])
    copy = record.replace(b'a.txt', b'b.txt')
    tail = bytearray(data[end:])
    tail[8:10] = struct.pack('<H', 2)
    tail[10:12] = struct.pack('<H', 2)
    tail[12:16] = struct.pack('<I', len(record) * 2)
    return bytes(data[:end]) + copy + bytes(tail)


def encrypted_flag() -> bytes:
    data = bytearray(jar({'a.txt': text(6, 1000)}))
    data[6] |= 1
    cd = data.rfind(b'PK\x01\x02')
    data[cd + 8] |= 1
    return bytes(data)


def zip64() -> bytes:
    out = io.BytesIO()
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        with z.open('big.txt', 'w', force_zip64=True) as f:
            f.write(text(7, 5000))
    # A zip64 end record, as very large or many-entry jars have.
    data = out.getvalue()
    end = data.rfind(b'PK\x05\x06')
    z64 = struct.pack('<IQHHIIQQQQ', 0x06064b50, 44, 45, 45, 0, 0, 1, 1, end - data.rfind(b'PK\x01\x02'), data.rfind(b'PK\x01\x02'))
    locator = struct.pack('<IIQI', 0x07064b50, 0, end, 1)
    return data[:end] + z64 + locator + data[end:]


ODD_JARS = {
    'stored': lambda: jar({'a.png': noise(1, 9000), 'b.txt': text(2, 9000)}, method=zipfile.ZIP_STORED),
    'mixed levels': lambda: jar({'a': text(3, 9000)}, level=1)[:0] + jar({'a': text(3, 9000), 'b': text(4, 80000)}, level=9),
    'comment': lambda: jar({'a': text(5, 3000)}, comment=b'a jar comment'),
    'prefix before the zip': lambda: b'#!/bin/sh\nexec java -jar "$0"\n' + jar({'a': text(6, 3000)}),
    'another deflate': lambda: zlib_ng_like({'a.class': text(7, 90000), 'b.class': text(8, 1000)}),
    'data descriptors': with_data_descriptors,
    'overlapping entries': overlapping,
    'encrypted flag': encrypted_flag,
    'zip64': zip64,
    'empty entries': lambda: jar({'empty': b'', 'folder/': b'', 'a': text(9, 100)}),
    'duplicate names': lambda: _duplicates(),
    'not a zip': lambda: b'PK\x03\x04 not really a zip' * 100,
    'cut off': lambda: jar({'a': text(10, 9000)})[:5000],
    'empty file': lambda: b'',
    'trailing bytes': lambda: jar({'a': text(11, 3000)}) + b'trailing',
}


def _duplicates() -> bytes:
    out = io.BytesIO()
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        import warnings
        with warnings.catch_warnings():
            warnings.simplefilter('ignore')
            z.writestr('same.txt', text(12, 2000))
            z.writestr('same.txt', text(13, 2000))
    return out.getvalue()


@pytest.mark.parametrize('kind', sorted(ODD_JARS))
def test_odd_jars_restore_byte_for_byte(tmp_path, kind):
    world = tmp_path / 'world'
    world.mkdir()
    data = ODD_JARS[kind]()
    (world / 'odd.jar').write_bytes(data)
    (world / 'plain.txt').write_bytes(b'x')
    store = tmp_path / 'store'
    backup(store, world)
    first = hashes(world)
    (world / 'odd.jar').write_bytes(data + b'' if kind in ('not a zip', 'empty file', 'cut off') else data)
    (world / 'plain.txt').write_bytes(b'y')
    backup(store, world)
    check_all(tmp_path, store, [first, hashes(world)])


def test_a_jar_over_the_large_file_size_is_split_and_restored(tmp_path):
    world = tmp_path / 'world'
    world.mkdir()
    entries = {f'assets/f{i}.bin': noise(i, 1 << 20) for i in range(70)}
    entries['code.class'] = text(1, 50000)
    big = jar(entries, method=zipfile.ZIP_STORED)
    assert len(big) > 64 << 20
    (world / 'big.jar').write_bytes(big)
    store = tmp_path / 'store'
    backup(store, world)
    first = hashes(world)
    entries['code.class'] = text(2, 50000)
    (world / 'big.jar').write_bytes(jar(entries, method=zipfile.ZIP_STORED))
    backup(store, world)
    with db(store) as c:
        assert [r[0] for r in c.execute('SELECT encoding FROM files WHERE path = "big.jar" ORDER BY version')] == [3, 3]
        assert c.execute('SELECT count(*) FROM file_parts').fetchone()[0] == 0
        stored = c.execute('SELECT sum(length(data)) FROM jar_groups').fetchone()[0]
    assert stored < len(big) * 1.05, 'the second version shares the first one\'s entries'
    check_all(tmp_path, store, [first, hashes(world)])


def test_a_jar_larger_than_memory_allows_is_split_as_it_is_read(tmp_path):
    """A jar of 64 MB or more is split as it is read,
    holding one entry at a time: with a 192 MB heap, versions of a 100 MB jar share entries.
    An entry too large to hold leaves the jar to be stored in parts."""
    world = tmp_path / 'world'
    world.mkdir()
    entries = {f'assets/f{i}.bin': noise(i, 1 << 20) for i in range(100)}
    entries['code.class'] = text(1, 50000)
    (world / 'big.jar').write_bytes(jar(entries, method=zipfile.ZIP_STORED))
    store = tmp_path / 'store'
    small = java_command(['-Xmx192m'])

    def backup_small():
        p = subprocess.run(small + ['--store', str(store), 'backup', str(world), '--no-environment'],
                           env=java_env(), capture_output=True, text=True)
        assert p.returncode == 0, p.stdout + p.stderr
        assert 'stored whole' not in p.stdout + p.stderr

    backup_small()
    first = hashes(world)
    entries['code.class'] = text(2, 50000)
    (world / 'big.jar').write_bytes(jar(entries, method=zipfile.ZIP_STORED))
    backup_small()
    second = hashes(world)
    with db(store) as c:
        assert [r[0] for r in c.execute('SELECT encoding FROM files WHERE path = "big.jar" ORDER BY version')] == [3, 3]
        assert c.execute('SELECT count(*) FROM file_parts').fetchone()[0] == 0
        stored = c.execute('SELECT sum(length(data)) FROM jar_groups').fetchone()[0]
    assert stored < (100 << 20) * 1.05, 'the second version shares the first one\'s entries'
    (world / 'big.jar').write_bytes(jar({'one.bin': noise(7, 30 << 20), 'two.bin': noise(8, 40 << 20)}, method=zipfile.ZIP_STORED))
    p = subprocess.run(small + ['--store', str(store), 'backup', str(world), '--no-environment'],
                       env=java_env(), capture_output=True, text=True)
    assert p.returncode == 0, p.stdout + p.stderr
    with db(store) as c:
        assert c.execute('SELECT encoding FROM files WHERE path = "big.jar" AND version = 2').fetchone()[0] != 3
    check_all(tmp_path, store, [first, second, hashes(world)])


def test_jars_are_split_with_many_threads_and_little_memory(tmp_path):
    """A jar just too small to be split as it is read, with 12 threads in a 192 MB heap: held
    once, by the writer, with no more groups under way than fit, so it is stored by entries
    and memory does not run out (it did in about one backup of four)."""
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'big.jar').write_bytes(jar({f'assets/f{i}.bin': noise(i, 1 << 20) for i in range(60)}, method=zipfile.ZIP_STORED))
    for i in range(3):
        (world / f'small{i}.jar').write_bytes(jar({'x.bin': noise(100 + i, 900_000)}, method=zipfile.ZIP_STORED))
    for i in range(4):
        store = tmp_path / f'store{i}'
        p = subprocess.run(java_command(['-Xmx192m']) + ['--store', str(store), '--threads', '12', 'backup', str(world), '--no-environment'],
                           env=java_env(), capture_output=True, text=True)
        assert p.returncode == 0, p.stdout + p.stderr
        with db(store) as c:
            assert [r[0] for r in c.execute('SELECT encoding FROM files')] == [3] * 4, p.stdout + p.stderr
    check_all(tmp_path, store, [hashes(world)])


def test_deleted_jars_leave_nothing_behind(tmp_path):
    world = tmp_path / 'world'
    world.mkdir()
    secret = b'THE-DELETED-ENTRY-' + text(50, 5000)
    keep = text(51, 5000)
    (world / 'a.jar').write_bytes(jar({'keep.class': keep, 'secret.class': secret}, method=DECOMPRESSIBLE))
    store = tmp_path / 'store'
    backup(store, world)
    recompress(store)
    assert b'THE-DELETED-ENTRY-' in held_bytes(store)
    (world / 'a.jar').write_bytes(jar({'keep.class': keep, 'other.class': text(52, 800)}, method=DECOMPRESSIBLE))
    backup(store, world)
    last = hashes(world)
    p = cli('--store', store, 'delete', '0', '--no-compact')
    assert p.returncode == 0, p.stdout + p.stderr
    with db(store) as c:  # without compacting, the freed pages still go back to the disk
        assert c.execute('PRAGMA freelist_count').fetchone()[0] == 0
    held = held_bytes(store)
    assert b'THE-DELETED-ENTRY-' not in held, 'a deleted entry\'s bytes stay nowhere'
    assert keep in held
    p = cli('--store', store, 'verify', 'all', '--deep')
    assert p.returncode == 0, p.stdout + p.stderr
    out = tmp_path / 'after'
    assert cli('--store', store, 'restore', '1', out).returncode == 0
    assert hashes(out) == last
    # A backup after the delete goes on from what is left.
    (world / 'a.jar').write_bytes(jar({'keep.class': keep, 'third.class': text(53, 900)}, method=DECOMPRESSIBLE))
    backup(store, world)
    out = tmp_path / 'third'
    assert cli('--store', store, 'restore', '2', out).returncode == 0
    assert hashes(out) == hashes(world)


def test_a_delete_whose_compaction_cannot_take_the_stores_place_keeps_it(tmp_path):
    """On Windows a database another process has open (a mirror sync) cannot be replaced: the
    delete still succeeds, warns, keeps the database it compacted from and leaves no copy."""
    world = tmp_path / 'world'
    world.mkdir()
    store = tmp_path / 'store'
    for version in range(2):
        (world / 'a.jar').write_bytes(jar(mod(version), method=DECOMPRESSIBLE))
        backup(store, world)
    last = hashes(world)
    p = subprocess.run(java_command(['-Ddragonbackup.testCompactSwapFails=true']) + ['--store', str(store), 'delete', '0'],
                       env=java_env(), capture_output=True, text=True)
    assert p.returncode == 0, p.stdout + p.stderr
    assert 'Did not compact the store: the store is open in another process' in p.stdout + p.stderr
    assert not (store / 'store.db.compacting').exists()
    check_all(tmp_path, store, [last], versions=[1])
    backup(store, world)


def test_new_entries_are_kept_as_in_the_jar_until_recompressed(tmp_path):
    """A first backup keeps entries as the jar has them (nothing compressed on the backup or
    a restore); a new version's changed entries are diffed against their content all the
    same; recompress-jars then stores the content, every version still restores exactly, and
    a second run has nothing to do."""
    world = tmp_path / 'world'
    world.mkdir()
    store = tmp_path / 'store'
    expected = []
    for version in range(3):
        (world / 'a.jar').write_bytes(jar(mod(version), method=DECOMPRESSIBLE))
        (world / 'b.jar').write_bytes(jar({f'x/{i}.json': text(500 + i, 4000) for i in range(30)}, method=DECOMPRESSIBLE))
        backup(store, world)
        expected.append(hashes(world))
    edited = text(100, 40000)[:15000]
    if STANDARD_ZLIB:  # (else stored entries: content already)
        assert edited not in held_bytes(store)
    with db(store) as c:  # the edited class's later versions are diffs against the first, kept as in the jar
        stored = c.execute('SELECT sum(length(data)) FROM jar_groups').fetchone()[0]
    assert stored < 3 * len(jar(mod(0), method=DECOMPRESSIBLE)) + 3 * 120000
    check_all(tmp_path, store, expected, label='kept')
    done = recompress(store)
    assert done['groups_left'] == 0 and done['stopped_by'] is None, done
    if STANDARD_ZLIB:
        assert done['groups'] >= 1 and done['verbatim'] == 0, done
        assert done['bytes_after'] < done['bytes_before'], done
        assert held_bytes(store).count(edited) == 1, 'held once, its later versions diffs'
    check_all(tmp_path, store, expected)
    again = recompress(store)
    assert again['groups'] == 0 and again['groups_left'] == 0, again
    # Backups go on from recompressed groups.
    (world / 'a.jar').write_bytes(jar(mod(3), method=DECOMPRESSIBLE))
    backup(store, world)
    expected.append(hashes(world))
    check_all(tmp_path, store, expected, label='after')



def test_recompression_undone_keeps_entries_as_in_the_jar_again(tmp_path):
    """recompress-jars --undo compresses entries stored whole again and keeps them as the jar
    has them (about the room a backup gave them), diffs staying diffs; every version restores
    exactly at each step, an interrupted undo goes on, and recompressing works again after."""
    world = tmp_path / 'world'
    world.mkdir()
    store = tmp_path / 'store'
    expected = []
    for version in range(3):
        (world / 'a.jar').write_bytes(jar(mod(version), method=DECOMPRESSIBLE))
        backup(store, world)
        expected.append(hashes(world))
    many_jars(world, 6)
    backup(store, world)
    expected.append(hashes(world))

    def stored():
        with db(store) as c:
            return c.execute('SELECT sum(length(data)) FROM jar_groups').fetchone()[0]

    kept = stored()
    edited = text(100, 40000)[:15000]
    done = recompress(store)
    assert done['groups_left'] == 0, done
    if STANDARD_ZLIB:
        assert stored() < kept and held_bytes(store).count(edited) == 1
    nothing = recompress(store, '--undo', '--seconds', '0')
    assert nothing['groups'] == 0 and nothing['stopped_by'] == 'stopped', nothing
    if STANDARD_ZLIB:
        assert nothing['groups_left'] >= 2, nothing
        p = subprocess.Popen(java_command() + ['--store', str(store), 'recompress-jars', '--undo'], env=java_env(),
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            p.wait(timeout=0.8)
        except subprocess.TimeoutExpired:
            p.kill()
            p.wait()
    left = recompress(store, '--undo', '--seconds', '0')['groups_left']  # (the killed run may have finished)
    undone = recompress(store, '--undo')
    assert undone['groups_left'] == 0 and undone['stopped_by'] is None, undone
    assert undone['groups'] == left, (undone, left)
    if STANDARD_ZLIB and left:
        assert undone['entries'] > 0, undone
    if STANDARD_ZLIB:
        assert edited not in held_bytes(store), 'its first version is kept compressed again'
        assert abs(stored() - kept) < kept * 0.02, (stored(), kept)  # the diffs of its later versions stay
    assert recompress(store, '--undo')['groups'] == 0
    check_all(tmp_path, store, expected, label='undone')
    again = recompress(store)
    assert again['groups_left'] == 0, again
    if STANDARD_ZLIB:
        assert again["groups"] >= undone["groups"] and stored() < kept, again  # (the killed run did some or all)
    check_all(tmp_path, store, expected, label='again')
    with db(store) as c:
        assert c.execute('PRAGMA freelist_count').fetchone()[0] == 0

def test_a_partly_recompressed_store_undoes_and_recompresses_whole(tmp_path):
    """A store with some groups recompressed and some kept as in the jar (what a stopped run of
    either direction leaves, or a backup after one) is undone or recompressed whole, each run
    rewriting only the groups it has to; every version restores exactly throughout."""
    world = tmp_path / 'world'
    world.mkdir()
    store = tmp_path / 'store'
    many_jars(world, 4)
    backup(store, world)
    expected = [hashes(world)]
    first = recompress(store)
    assert first['groups_left'] == 0, first

    def add_jars(seed):
        # Content like no other entry (random hex), so it is stored whole, not as diffs of
        # the first jars' entries (diffs stay diffs either way).
        more = world / f'more{seed}'
        more.mkdir()
        for j in range(3):
            r = random.Random(seed + j)
            (more / f'n{j}.jar').write_bytes(jar({f'q/{i}.class': r.randbytes(15000).hex().encode() for i in range(20)}))
        backup(store, world)
        expected.append(hashes(world))

    add_jars(1_000_000)  # mixed: the first backup's groups recompressed, these (new content) as in the jar
    undone = recompress(store, '--undo')
    assert undone['groups_left'] == 0, undone
    if STANDARD_ZLIB:  # (elsewhere the entries stay as in the jar: nothing to undo)
        assert undone['groups'] == first['groups'], (undone, first)
    assert recompress(store, '--undo')['groups'] == 0
    check_all(tmp_path, store, expected, label='undone')

    again = recompress(store)
    assert again['groups_left'] == 0, again
    if STANDARD_ZLIB:
        assert again['groups'] > first['groups'], (again, first)  # the added jars' too
    assert recompress(store)['groups'] == 0
    check_all(tmp_path, store, expected, label='recompressed')


def many_jars(world: Path, count: int, seed: int = 0):
    for j in range(count):
        (world / f'm{j}.jar').write_bytes(jar({f'p/{i}.class': text(seed + 1000 * j + i, 30000) for i in range(60)}))


def test_recompression_stopped_or_killed_goes_on_next_time(tmp_path):
    """Recompression stopped by its time limit, or killed partway (as a game closing does),
    leaves every version restorable, and the next run finishes it."""
    world = tmp_path / 'world'
    world.mkdir()
    store = tmp_path / 'store'
    many_jars(world, 12)
    backup(store, world)
    expected = [hashes(world)]
    none = recompress(store, '--seconds', '0')
    assert none['groups'] == 0 and none['groups_left'] > 0 and none['stopped_by'] == 'stopped', none
    for attempt in range(3):
        p = subprocess.Popen(java_command() + ['--store', str(store), 'recompress-jars'], env=java_env(),
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            p.wait(timeout=0.6 + attempt * 0.4)
        except subprocess.TimeoutExpired:
            p.kill()
            p.wait()
        check_all(tmp_path, store, expected, label=f'k{attempt}')
    rest = recompress(store)
    assert rest['groups_left'] == 0, rest
    assert recompress(store)['groups'] == 0
    with db(store) as c:  # the old groups' space is given back to the disk
        assert c.execute('PRAGMA freelist_count').fetchone()[0] == 0
    check_all(tmp_path, store, expected)


@pytest.mark.skipif(os.name == 'nt', reason='the lock is taken with fcntl')
def test_recompression_steps_aside_while_the_store_is_in_use(tmp_path):
    import fcntl
    world = tmp_path / 'world'
    world.mkdir()
    store = tmp_path / 'store'
    many_jars(world, 3)
    backup(store, world)
    with open(store / 'write.lock', 'a+b') as f:
        fcntl.lockf(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        busy = recompress(store)
        fcntl.lockf(f, fcntl.LOCK_UN)
    assert busy['groups'] == 0 and busy['stopped_by'] == 'busy' and busy['groups_left'] > 0, busy
    assert recompress(store)['groups_left'] == 0
    check_all(tmp_path, store, [hashes(world)])


def test_removing_every_jar_removes_its_groups(tmp_path):
    world = tmp_path / 'world'
    (world / 'mods').mkdir(parents=True)
    (world / 'level.dat').write_bytes(b'a world')
    (world / 'mods' / 'a.jar').write_bytes(jar({'a.class': text(1, 9000)}))
    store = tmp_path / 'store'
    backup(store, world)
    p = cli('--store', store, 'remove', '--path', 'mods/')
    assert p.returncode == 0, p.stdout + p.stderr
    with db(store) as c:
        assert c.execute('SELECT count(*) FROM jar_groups').fetchone()[0] == 0


def test_a_diff_base_stays_while_a_later_version_needs_it(tmp_path):
    world = tmp_path / 'world'
    world.mkdir()
    store = tmp_path / 'store'
    expected = []
    for version in range(6):
        (world / 'm.jar').write_bytes(jar(mod(version)))
        backup(store, world)
        expected.append(hashes(world))
    assert cli('--store', store, 'delete', '1,2,4').returncode == 0
    p = cli('--store', store, 'verify', 'all', '--deep')
    assert p.returncode == 0, p.stdout + p.stderr
    for shown, kept in enumerate((0, 3, 5)):
        out = tmp_path / f'k{kept}'
        p = cli('--store', store, 'restore', kept, out)
        assert p.returncode == 0, p.stdout + p.stderr
        assert hashes(out) == expected[kept], f'snapshot {kept}'


def test_damage_in_a_group_is_reported_not_restored(tmp_path):
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'a.jar').write_bytes(jar({'a.class': text(1, 30000)}))
    store = tmp_path / 'store'
    backup(store, world)
    with sqlite3.connect(store / 'store.db') as c:
        g, data = c.execute('SELECT id, data FROM jar_groups').fetchone()
        broken = bytearray(data)
        broken[len(broken) // 2] ^= 0x55
        c.execute('UPDATE jar_groups SET data = ? WHERE id = ?', (bytes(broken), g))
    assert cli('--store', store, 'verify', 'all', '--deep').returncode != 0
    out = tmp_path / 'r'
    assert cli('--store', store, 'restore', '0', out).returncode != 0
    assert not (out / 'a.jar').exists() or hashes(out).get('a.jar') != hashes(world)['a.jar']


def test_jars_move_between_the_store_and_its_private_section(tmp_path):
    world = tmp_path / 'world'
    (world / 'mods').mkdir(parents=True)
    (world / 'level.dat').write_bytes(b'a world')
    (world / 'mods' / 'a.jar').write_bytes(jar({'a.class': text(1, 9000), 'b.class': text(2, 9000)}))
    (world / 'mods' / 'b.jar').write_bytes(jar({'a.class': text(1, 9000), 'c.class': text(3, 9000)}))
    store = tmp_path / 'store'
    backup(store, world)
    want = hashes(world)
    p = cli('--store', store, 'move-private', '--path', 'mods/a.jar')
    assert p.returncode == 0, p.stdout + p.stderr
    p = cli('--store', store, 'verify', 'all', '--deep')
    assert p.returncode == 0, p.stdout + p.stderr
    out = tmp_path / 'r1'
    assert cli('--store', store, 'restore', '0', out).returncode == 0
    assert hashes(out) == want
    p = cli('--store', store, 'move-main', '--path', 'mods/a.jar')
    assert p.returncode == 0, p.stdout + p.stderr
    out = tmp_path / 'r2'
    assert cli('--store', store, 'restore', '0', out).returncode == 0
    assert hashes(out) == want


def test_a_mirror_holds_the_jar_groups_and_can_restore(tmp_path):
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'a.jar').write_bytes(jar(mod(0)))
    store = tmp_path / 'store'
    mirror = tmp_path / 'mirror'
    p = cli('--store', store, 'backup', world, '--no-environment', '--mirror', mirror)
    assert p.returncode == 0, p.stdout + p.stderr
    (world / 'a.jar').write_bytes(jar(mod(1)))
    p = cli('--store', store, 'backup', world, '--no-environment', '--mirror', mirror)
    assert p.returncode == 0, p.stdout + p.stderr
    p = cli('--store', mirror / 'store', 'verify', 'all', '--deep')
    assert p.returncode == 0, p.stdout + p.stderr
    out = tmp_path / 'r'
    assert cli('--store', mirror / 'store', 'restore', '1', out).returncode == 0
    assert hashes(out) == hashes(world)


def test_an_older_store_goes_on_with_its_jars_as_they_are(tmp_path):
    """Rows of format 12 stay readable; new versions go by entries."""
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'a.jar').write_bytes(jar(mod(0)))
    store = tmp_path / 'store'
    backup(store, world)
    first = hashes(world)
    # The first version as format 12 stored it: whole, deflated or not.
    data = (world / 'a.jar').read_bytes()
    with sqlite3.connect(store / 'store.db') as c:
        c.execute('UPDATE files SET data = ?, encoding = 0 WHERE path = "a.jar"', (data,))
        c.execute('DELETE FROM jar_groups')
        c.execute('UPDATE store_meta SET value = "12" WHERE key = "format_version"')
    (world / 'a.jar').write_bytes(jar(mod(1)))
    backup(store, world)
    with db(store) as c:
        assert [r[0] for r in c.execute('SELECT encoding FROM files WHERE path = "a.jar" ORDER BY version')] == [0, 3]
    check_all(tmp_path, store, [first, hashes(world)])


def test_chunks_restore_the_same_with_the_engines_own_deflate(tmp_path):
    """The fallback for a Java whose zlib writes other bytes: restored chunks are the same."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    for index in range(3):
        write_world(world, index)
        backup(store, world)
    for version in range(3):
        usual, ported = tmp_path / f'usual{version}', tmp_path / f'ported{version}'
        assert cli('--store', store, 'restore', version, usual).returncode == 0
        p = subprocess.run([*java_command(['-Ddragonbackup.zlib=port']), '--store', str(store), 'restore', str(version), str(ported)],
                           capture_output=True, text=True, env=java_env())
        assert p.returncode == 0, p.stdout + p.stderr
        assert hashes(ported) == hashes(usual)


def test_validation_tells_a_jar_compressed_differently_from_the_one_stored(tmp_path):
    """It compares without recompressing, but the jar's bytes must still be the stored ones."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    entries = {f'a{i}.class': text(i, 20000) for i in range(3)}
    (world / 'a.jar').write_bytes(jar(entries, level=6))
    backup(store, world)
    assert cli('--store', store, 'validate', '0', world).returncode == 0
    assert cli('--store', store, 'validate', '0', world, '--full-validate').returncode == 0
    same_content = jar(entries, level=1)
    assert same_content != (world / 'a.jar').read_bytes()
    (world / 'a.jar').write_bytes(same_content)
    assert cli('--store', store, 'validate', '0', world).returncode != 0
    (world / 'a.jar').write_bytes(jar({**entries, 'a1.class': text(50, 20000)}, level=6))
    assert cli('--store', store, 'validate', '0', world).returncode != 0


def test_a_new_version_of_a_jar_with_a_name_twice_is_diffed(tmp_path):
    def build(version):
        out = io.BytesIO()
        with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
            import warnings
            with warnings.catch_warnings():
                warnings.simplefilter('ignore')
                for i in range(20):
                    z.writestr(f'com/twice/C{i}.class', text(i, 2000))
                z.writestr('com/twice/Same.class', text(70, 30000))
                z.writestr('com/twice/Same.class', text(71, 30000) + b'v%d' % version)
        return out.getvalue()
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    expected = []
    for version in range(3):
        for old in world.glob('*.jar'):
            old.unlink()
        (world / f'twice-{version}.jar').write_bytes(build(version))
        p = cli('--store', store, 'backup', world, '--no-environment')
        assert p.returncode == 0 and 'stored whole' not in p.stdout + p.stderr, p.stdout + p.stderr
        expected.append(hashes(world))
    with db(store) as c:
        assert c.execute('SELECT count(*) FROM files WHERE encoding = 3').fetchone()[0] == 3
    check_all(tmp_path, store, expected)


def test_the_store_total_a_mod_backup_reports_counts_jar_entries(tmp_path):
    """The total a mod backup reports for the environment's store includes its jars' entries
    (jar_groups), which are most of a pack's game folder."""
    from test_end_to_end import write_world
    from conftest import corpus_versions
    root = tmp_path / 'game'
    (root / 'mods').mkdir(parents=True)
    many_jars(root / 'mods', 4)
    write_world(root / 'saves' / 'World', corpus_versions()[0], 'a')
    notify = tmp_path / 'notify.json'
    backups = tmp_path / 'backups'
    p = cli('mod-backup', '--world-path', root / 'saves' / 'World', '--store-path', backups / 'World',
            '--environment-path', root, '--environment-store-path', backups / '_environments' / 'game',
            '--environment-name', 'game', '--notify-failure-path', notify)
    assert p.returncode == 0, p.stdout + p.stderr
    n = json.loads(notify.read_text())
    with db(backups / '_environments' / 'game') as c:
        jar_bytes = c.execute('SELECT sum(length(data)) FROM jar_groups').fetchone()[0]
    assert jar_bytes and n['environment_store_total_size'] >= jar_bytes, (n, jar_bytes)
    assert n['environment_store_total_size'] <= jar_bytes + (4 << 20), n  # pages, manifests, logs: a few MB at most

    # Each snapshot records it (info shows it), and recompression brings the latest one up to date.
    env = backups / '_environments' / 'game'

    def listed(store):
        proc = cli('--store', store, 'list', '--json')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return json.loads(proc.stdout)

    def recorded(store):
        return json.loads(next((store / 'snapshots').glob('*_0.json')).read_text())['stats']['store_total_size']

    before = recorded(env)
    assert jar_bytes <= before <= n['environment_store_total_size'] * 1.1, (before, n)
    assert listed(env)[0]['store_total_size'] == before
    world_listing = listed(backups / 'World')[0]
    assert world_listing['store_total_size'] > 0 and world_listing['environment_store_total_size'] == before, world_listing
    done = recompress(env)
    assert done['groups'] > 0, done
    after = recorded(env)  # (a store this small frees no whole page: it need not shrink)
    files = sum(f.stat().st_size for f in env.rglob('*') if f.is_file() and not f.name.startswith('store.db'))
    used = 0
    for store in (env, env / 'private' / 'store'):  # the database's pages in use, the private section's too
        if (store / 'store.db').exists():
            with db(store) as c:
                used += (c.execute('PRAGMA page_count').fetchone()[0] - c.execute('PRAGMA freelist_count').fetchone()[0]) \
                    * c.execute('PRAGMA page_size').fetchone()[0]
    assert abs(after - (used + files)) < 64 * 1024 + 4096, (after, used, files)
