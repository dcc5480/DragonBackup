"""tools/ingest_series.py's archive handling, on machines without 7-Zip or bsdtar."""
import zipfile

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
