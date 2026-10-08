"""Store format 8 (file_encoding.py, FileEncoding.java): how versions of files other than
region files are stored, in both engines.

- Full versions of files not already compressed are kept deflated; archives, jars, images
  and gzip NBT files as they are.
- A file that only grew since its diff base (a log) is stored as an append diff.
- A file of 4 KiB or more with the same content as a stored version (copied, moved,
  changed back) refers to it: by hash for a version of the same path, by hash and bytes
  for another path.

Every snapshot must restore exactly with either engine, validate and pass verify --deep.
"""
import shutil
import sqlite3
import zlib

import pytest

from compare_worlds import compare
from test_chunk_hashes import _engines, _java_cli
from test_end_to_end import dragonbackup

from dragonbackup.file_encoding import (APPEND_TAG, DEFLATE, RAW, SAME_AS, already_compressed, decode_same_as,
                                        encode_full)


def _java_available():
    from java_parity import CLI_JAR
    return CLI_JAR.exists()


def _run(engine, *args):
    return dragonbackup(*args) if engine == 'python' else _java_cli(*args)


def _ok(proc):
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return proc


def _rows(store):
    """{(path, version): (is_diff, encoding, size, data)}"""
    conn = sqlite3.connect(store / 'store.db')
    try:
        return {(p, v): (d, e, s, bytes(x)) for p, v, d, e, s, x in
                conn.execute('SELECT path, version, is_diff, encoding, size, data FROM files')}
    finally:
        conn.close()


def _log_lines(start, count):
    return ''.join(f'[12:{i // 60:02d}:{i % 60:02d}] [Server thread/INFO]: Saving chunks for level {i}\n'
                   for i in range(start, start + count)).encode()


def _check_every_snapshot(engine, store, worlds, tmp_path):
    """Each snapshot restores to its world with both engines, validates, and the store verifies."""
    for version, world in enumerate(worlds):
        for reader in ('python', 'java'):
            if reader == 'java' and not _java_available():
                continue
            out = tmp_path / f'out-{reader}-{version}'
            _ok(_run(reader, '--store', str(store), 'restore', str(version), str(out)))
            problems, summary = compare(world, out, exact=True)
            assert not problems, f'{reader} restoring snapshot {version}: {summary}: {problems[:5]}'
            shutil.rmtree(out)
        _ok(_run(engine, '--store', str(store), 'validate', str(version), str(world)))
    _ok(_run(engine, '--store', str(store), 'verify', 'all', '--deep'))


@pytest.mark.parametrize('data, compressed', [
    (b'PK\x03\x04' + bytes(200), True),       # jar, zip
    (b'\x1f\x8b\x08' + bytes(200), True),     # gzip NBT
    (b'\x78\x9c' + bytes(200), True),         # zlib
    (b'\x89PNG\r\n' + bytes(200), True),
    (b'RIFF\0\0\0\0WEBPVP8 ', True),
    (b'\0\0\0\x20ftypisom' + bytes(20), True),
    (b'x = 1\n' * 50, False),                 # text starting with 'x'
    (b'\x0a\x00\x00' + bytes(200), False),    # uncompressed NBT
])
def test_already_compressed(data, compressed):
    assert already_compressed(data) is compressed


def test_encode_full():
    assert encode_full(b'tiny') == (RAW, b'tiny')
    text = b'option=value\n' * 100
    encoding, stored = encode_full(text)
    assert encoding == DEFLATE and zlib.decompress(stored, -15) == text
    noise = bytes((i * 7919 + 13) % 251 for i in range(4000))
    assert encode_full(noise)[0] in (RAW, DEFLATE)
    jar = b'PK\x03\x04' + b'a' * 1000
    assert encode_full(jar) == (RAW, jar)


@pytest.mark.parametrize('engine', _engines())
def test_logs_configs_and_copies(tmp_path, engine):
    root = tmp_path / 'env'
    (root / 'logs').mkdir(parents=True)
    (root / 'config').mkdir()
    (root / 'mods').mkdir()
    jar = b'PK\x03\x04' + bytes((i * 31 + 7) % 256 for i in range(20000))
    config = b''.join(b'# setting %d\nkey%d=%d\n' % (i, i, i * 3) for i in range(400))
    worlds = []

    def snapshot(name):
        copy = tmp_path / f'state-{len(worlds)}'
        shutil.copytree(root, copy)
        worlds.append(copy)
        _ok(_run(engine, '--store', str(store), 'backup', str(root), '--no-environment', '--name', name))

    store = tmp_path / 'store'
    log = _log_lines(0, 300)
    (root / 'logs' / 'server.log').write_bytes(log)
    (root / 'config' / 'mod.cfg').write_bytes(config)
    (root / 'mods' / 'mod-1.0.jar').write_bytes(jar)
    snapshot('0: first')
    for n in range(1, 4):  # the log grows
        log += _log_lines(300 * n, 300)
        (root / 'logs' / 'server.log').write_bytes(log)
        snapshot(f'{n}: log grew')
    # A restart: the log is rotated (moved, then started again), the config changes and
    # the jar is copied to a second folder; a second copy of the config is new as well.
    (root / 'logs' / 'server-1.log').write_bytes(log)
    log = _log_lines(5000, 200)
    (root / 'logs' / 'server.log').write_bytes(log)
    (root / 'config' / 'mod.cfg').write_bytes(config.replace(b'key5=15', b'key5=16'))
    (root / 'disabled').mkdir()
    (root / 'disabled' / 'mod-1.0.jar').write_bytes(jar)
    (root / 'config' / 'mod-copy.cfg').write_bytes(config)
    snapshot('4: restart')
    # The config is changed back.
    (root / 'config' / 'mod.cfg').write_bytes(config)
    log += _log_lines(5200, 100)
    (root / 'logs' / 'server.log').write_bytes(log)
    snapshot('5: changed back')

    rows = _rows(store)
    _, first_encoding, first_size, _ = rows[("logs/server.log", 0)]
    assert first_encoding == DEFLATE and first_size == len(_log_lines(0, 300))
    assert rows[('mods/mod-1.0.jar', 0)][1] == RAW
    assert rows[('config/mod.cfg', 0)][1] == DEFLATE
    for v in (1, 2, 3):  # appended lines only (in jump chains, those since an older base)
        is_diff, encoding, size, data = rows[('logs/server.log', v)]
        assert is_diff == 1 and data[0] == APPEND_TAG and len(data) < size * 0.1, (v, len(data), size)
    is_diff, encoding, _, _ = rows[('logs/server.log', 4)]
    assert is_diff == 0 and encoding == DEFLATE, 'a rotated log starts a full version'
    assert rows[('logs/server.log', 5)][3][0] == APPEND_TAG
    # The rotated log has the content of server.log's version 3, which is an append diff,
    # not a full version to share: it is stored compressed.
    assert rows[('logs/server-1.log', 4)][:2] == (0, DEFLATE)
    assert rows[('disabled/mod-1.0.jar', 4)][1] == SAME_AS
    assert decode_same_as(rows[('disabled/mod-1.0.jar', 4)][3]) == ('mods/mod-1.0.jar', 0)
    assert decode_same_as(rows[('config/mod-copy.cfg', 4)][3]) == ('config/mod.cfg', 0)
    assert decode_same_as(rows[('config/mod.cfg', 5)][3]) == ('config/mod.cfg', 0), 'changed back'
    _check_every_snapshot(engine, store, worlds, tmp_path)


@pytest.mark.parametrize('engine', _engines())
def test_same_content_in_one_snapshot(tmp_path, engine):
    root, store = tmp_path / 'env', tmp_path / 'store'
    data = b'shared content line\n' * 500
    for folder in ('a', 'b', 'c'):
        (root / folder).mkdir(parents=True)
        (root / folder / 'same.txt').write_bytes(data)
    (root / 'small.txt').write_bytes(b'tiny\n')
    (root / 'small-copy.txt').write_bytes(b'tiny\n')
    _ok(_run(engine, '--store', str(store), 'backup', str(root), '--no-environment'))
    rows = _rows(store)
    assert rows[('a/same.txt', 0)][1] == DEFLATE
    assert decode_same_as(rows[('b/same.txt', 0)][3]) == ('a/same.txt', 0)
    assert decode_same_as(rows[('c/same.txt', 0)][3]) == ('a/same.txt', 0)
    assert rows[('small-copy.txt', 0)][1] != SAME_AS, 'files under 4 KiB are not shared'
    _check_every_snapshot(engine, store, [root], tmp_path)


@pytest.mark.parametrize('engine', _engines())
def test_another_path_needs_equal_bytes(tmp_path, engine):
    """A stored version of another path whose hash matches but whose bytes do not (as a hash
    collision would) is not shared."""
    root, store = tmp_path / 'env', tmp_path / 'store'
    root.mkdir()
    data = b'first file contents\n' * 400
    (root / 'one.txt').write_bytes(data)
    _ok(_run(engine, '--store', str(store), 'backup', str(root), '--no-environment'))
    # Make the stored bytes of one.txt differ while its hash and size stay those of data.
    other = bytearray(data)
    other[5] ^= 1
    encoding, stored = encode_full(bytes(other))
    conn = sqlite3.connect(store / 'store.db')
    conn.execute('UPDATE files SET data = ?, encoding = ? WHERE path = ?', (stored, encoding, 'one.txt'))
    conn.commit()
    conn.close()
    (root / 'two.txt').write_bytes(data)
    _ok(_run(engine, '--store', str(store), 'backup', str(root), '--no-environment'))
    assert _rows(store)[('two.txt', 1)][1] != SAME_AS


@pytest.mark.parametrize('engine', _engines())
def test_damage_is_found(tmp_path, engine):
    root, store = tmp_path / 'env', tmp_path / 'store'
    root.mkdir()
    (root / 'a.txt').write_bytes(b'line of text\n' * 1000)
    (root / 'b.txt').write_bytes(b'line of text\n' * 1000)
    _ok(_run(engine, '--store', str(store), 'backup', str(root), '--no-environment'))
    conn = sqlite3.connect(store / 'store.db')
    data = bytearray(conn.execute("SELECT data FROM files WHERE path = 'a.txt'").fetchone()[0])
    data[len(data) // 2] ^= 0xFF
    conn.execute("UPDATE files SET data = ? WHERE path = 'a.txt'", (bytes(data),))
    conn.commit()
    proc = _run(engine, '--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode != 0, 'a damaged compressed version must fail verify --deep'
    # A version whose shared content is gone is missing, deep or not.
    conn.execute("DELETE FROM files WHERE path = 'a.txt'")
    conn.commit()
    conn.close()
    proc = _run(engine, '--store', str(store), 'verify', 'all')
    assert proc.returncode != 0, proc.stdout + proc.stderr


@pytest.mark.parametrize('engine', _engines())
def test_versions_stored_before_format_8(tmp_path, engine):
    """Versions from older stores (raw, no recorded length) are read as before, and a log
    that grew is stored as an append diff against one by comparing its bytes."""
    root, store = tmp_path / 'env', tmp_path / 'store'
    root.mkdir()
    log = _log_lines(0, 400)
    (root / 'server.log').write_bytes(log)
    (root / 'notes.txt').write_bytes(b'notes\n' * 1000)
    _ok(_run(engine, '--store', str(store), 'backup', str(root), '--no-environment'))
    conn = sqlite3.connect(store / 'store.db')
    for path, data in (('server.log', log), ('notes.txt', b'notes\n' * 1000)):
        conn.execute('UPDATE files SET data = ?, encoding = 0, size = NULL WHERE path = ?', (data, path))
    conn.commit()
    conn.close()
    first = tmp_path / 'state-0'
    shutil.copytree(root, first)
    (root / 'server.log').write_bytes(log + _log_lines(400, 50))
    _ok(_run(engine, '--store', str(store), 'backup', str(root), '--no-environment'))
    is_diff, _, _, data = _rows(store)[('server.log', 1)]
    assert is_diff == 1 and data[0] == APPEND_TAG
    _check_every_snapshot(engine, store, [first, root], tmp_path)
