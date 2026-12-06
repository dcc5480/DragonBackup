"""tools/ingest_series.py's archive handling, on machines without 7-Zip or bsdtar, or with
one too old for an archive."""
import sys
import zipfile
import zlib

import pytest

import ingest_series


@pytest.fixture
def no_archivers(monkeypatch):
    """As on Linux with only GNU tar: zip archives go through Python's zipfile."""
    which = ingest_series.shutil.which
    monkeypatch.setattr(ingest_series.shutil, 'which', lambda name: None if name in ('7z', '7zz', 'bsdtar', 'tar') else which(name))


def test_zips_extract_without_7zip_or_bsdtar(tmp_path, no_archivers):
    archive = tmp_path / 'world.zip'
    with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('world/level.dat', b'level')
        z.writestr('world\\region\\r.0.0.mca', b'region')  # as some Windows zip tools store it
    assert ingest_series.extract(archive, tmp_path / 'out') == []
    assert (tmp_path / 'out' / 'world' / 'level.dat').read_bytes() == b'level'
    assert (tmp_path / 'out' / 'world' / 'region' / 'r.0.0.mca').read_bytes() == b'region'


def test_a_damaged_zip_member_is_kept_only_when_accepted(tmp_path, no_archivers):
    archive = tmp_path / 'world.zip'
    with zipfile.ZipFile(archive, 'w', zipfile.ZIP_STORED) as z:
        z.writestr('world/level.dat', b'level-data')
    data = archive.read_bytes()
    archive.write_bytes(data.replace(b'level-data', b'level-dama', 1))  # same length, wrong CRC
    with pytest.raises(RuntimeError, match='CRC'):
        ingest_series.extract(archive, tmp_path / 'out')
    assert ingest_series.extract(archive, tmp_path / 'out', accept_damaged=True) == ['world/level.dat']
    assert (tmp_path / 'out' / 'world' / 'level.dat').read_bytes() == b'level-dama'


def test_other_archives_say_what_to_install(tmp_path, no_archivers):
    archive = tmp_path / 'world.rar'
    archive.write_bytes(b'Rar!\x1a\x07\x01\x00')
    with pytest.raises(RuntimeError, match='libarchive-tools'):
        ingest_series.extract(archive, tmp_path / 'out')


@pytest.fixture
def failing_bsdtar(tmp_path, monkeypatch):
    """An older bsdtar (macOS 10.15's libarchive 3.3): it reads no RAR 5, and failed a zip
    newer ones read. No 7-Zip."""
    fake = tmp_path / 'bin' / 'bsdtar'
    fake.parent.mkdir()
    fake.write_text('#!/bin/sh\necho "bsdtar: Error opening archive: Unrecognized archive format" >&2\nexit 1\n')
    fake.chmod(0o755)
    which = ingest_series.shutil.which
    monkeypatch.setattr(ingest_series.shutil, 'which', lambda name: str(fake) if name == 'bsdtar'
                        else None if name in ('7z', '7zz', 'tar') else which(name))


@pytest.mark.skipif(sys.platform == 'win32', reason='the stand-in bsdtar is a shell script')
def test_a_zip_an_old_bsdtar_fails_extracts_in_python(tmp_path, failing_bsdtar):
    archive = tmp_path / 'world.zip'
    with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('world/level.dat', b'level')
    assert ingest_series.extract(archive, tmp_path / 'out') == []
    assert (tmp_path / 'out' / 'world' / 'level.dat').read_bytes() == b'level'


@pytest.mark.skipif(sys.platform == 'win32', reason='the stand-in bsdtar is a shell script')
def test_a_rar_an_old_bsdtar_fails_says_what_reads_it(tmp_path, failing_bsdtar):
    archive = tmp_path / 'world.rar'
    archive.write_bytes(b'Rar!\x1a\x07\x01\x00')
    with pytest.raises(RuntimeError, match='7-zip.org'):
        ingest_series.extract(archive, tmp_path / 'out')


def test_a_zip_member_whose_data_breaks_off_keeps_what_decompresses(tmp_path, no_archivers):
    """As 7-Zip's "Data Error": the deflate stream itself is broken (zlib's error -3), not
    just the checksum: with accept_damaged the member keeps what came before the break."""
    archive = tmp_path / 'world.zip'
    payload = b''.join(b'block %d of the region; ' % i for i in range(20000))
    with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('world/level.dat', b'level')
        z.writestr('world/region/r.0.0.mca', payload)
    with zipfile.ZipFile(archive) as z:
        info = z.getinfo('world/region/r.0.0.mca')
    # The first half deflated and flushed to a byte boundary, then a block of the reserved
    # type 3 ("invalid block type"), padded to the member's compressed size.
    deflate = zlib.compressobj(9, zlib.DEFLATED, -15)
    broken = deflate.compress(payload[:len(payload) // 2]) + deflate.flush(zlib.Z_FULL_FLUSH) + b'\x07'
    assert len(broken) < info.compress_size
    broken += bytes(info.compress_size - len(broken))
    data = bytearray(archive.read_bytes())
    start = info.header_offset + 30 + len(info.filename.encode()) + len(info.extra)
    data[start:start + info.compress_size] = broken
    archive.write_bytes(bytes(data))
    with zipfile.ZipFile(archive) as z, pytest.raises(zlib.error):
        z.read('world/region/r.0.0.mca')
    with pytest.raises(RuntimeError, match='failed'):
        ingest_series.extract(archive, tmp_path / 'out')
    assert ingest_series.extract(archive, tmp_path / 'out', accept_damaged=True) == ['world/region/r.0.0.mca']
    assert (tmp_path / 'out' / 'world' / 'level.dat').read_bytes() == b'level'
    kept = (tmp_path / 'out' / 'world' / 'region' / 'r.0.0.mca').read_bytes()
    assert len(kept) > 0 and payload.startswith(kept)
