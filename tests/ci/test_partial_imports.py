"""Store format 12: a zip cut off before its end (a backup copied while it was being written)
is imported as a partial snapshot. What it holds whole is backed up; what it lost is listed
as in the snapshot before, as a chunk range backup lists what is outside its range; a region
file it was cut in keeps its whole chunks; restores refuse it unless --allow-partial."""
import os
import shutil
import struct
import zipfile
from pathlib import Path

from conftest import cli, corpus_versions, manifest, payload

from mcdata.region import RegionFile
from test_end_to_end import write_world
from test_import_command import _set_last_played

VERSION = corpus_versions()[-1]


def world(root, side, played, extra=b''):
    write_world(root, VERSION, side)
    (root / 'data').mkdir(exist_ok=True)
    (root / 'data' / 'extra.txt').write_text(f'extra {side}')
    if extra:
        (root / 'data' / 'big.bin').write_bytes(extra)
    _set_last_played(root, played)
    return root


def cut_zip(source, dest, last, fraction):
    """source zipped as world/..., with last written last but for icon.png and data/extra.txt
    (stored, so what is left of it is its first bytes), cut fraction of the way into last.
    Returns how many of last's bytes are left."""
    names = sorted(p.relative_to(source).as_posix() for p in source.rglob('*') if p.is_file())
    tail = [last, 'icon.png', 'data/extra.txt']
    names = [n for n in names if n not in tail] + tail
    with zipfile.ZipFile(dest, 'w') as z:
        for n in names:
            z.write(source / n, 'world/' + n, compress_type=zipfile.ZIP_STORED if n == last else zipfile.ZIP_DEFLATED)
    with zipfile.ZipFile(dest) as z:
        info = z.getinfo('world/' + last)
    data = dest.read_bytes()
    name_len, extra_len = struct.unpack('<HH', data[info.header_offset + 26:info.header_offset + 30])
    start = info.header_offset + 30 + name_len + extra_len
    left = int(info.file_size * fraction)
    dest.write_bytes(data[:start + left])
    return left


def chunks_left(region_bytes, left):
    """The chunks of a region file wholly within its first left bytes, and those that are not."""
    whole, lost = set(), set()
    for i in range(1024):
        loc = int.from_bytes(region_bytes[i * 4:i * 4 + 4], 'big')
        if not loc:
            continue
        offset = (loc >> 8) * 4096
        length = int.from_bytes(region_bytes[offset:offset + 4], 'big')
        (whole if offset + 4 + length <= left else lost).add((i & 31, i >> 5))
    return whole, lost


def chunk(path, x, z):
    raw = RegionFile(path).get_chunk_raw(x, z)
    return raw[0] if raw else None


def imported(tmp_path, last, fraction, extra_a=b'', extra_b=b''):
    a = world(tmp_path / 'a' / 'world', 'a', 1_700_000_000_000, extra_a)
    b = world(tmp_path / 'b' / 'world', 'b', 1_700_000_100_000, extra_b)
    archive = tmp_path / 'backups' / 'world-b.zip'
    archive.parent.mkdir()
    left = cut_zip(b, archive, last, fraction)
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'import', str(a), str(archive), '--restore-check')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return a, b, store, left, proc.stderr


def test_a_zip_cut_in_a_region_file_keeps_its_whole_chunks(tmp_path):
    a, b, store, left, out = imported(tmp_path, 'region/r.1.0.mca', 0.5)
    assert 'world-b.zip is cut off in region/r.1.0.mca' in out and 'The snapshot is partial' in out, out
    whole, lost = chunks_left((b / 'region' / 'r.1.0.mca').read_bytes(), left)
    assert whole and lost
    m = manifest(store, 1)
    assert m['name'].startswith('Partial: cut-off zip'), m['name']
    from storeinfo import metadata
    info = metadata(store, 1)['partial']
    assert info['reason'] == 'cut-off zip' and info['archive'] == 'world-b.zip'
    assert info['member_cut'] == 'region/r.1.0.mca' and info['member_cut_chunks_lost'] == len(lost), info
    assert info['files_as_before'] >= 2 and info['listed_as_before_from'] == 0, info
    # Files after the cut: as in snapshot 0.
    before, now = payload(store, 0), payload(store, 1)
    for f in ('icon.png', 'data/extra.txt'):
        assert now['other_files'][f] == before['other_files'][f], f

    # Restores refuse it, unless asked; restore-files does not need asking.
    out_dir = tmp_path / 'restored'
    proc = cli('--store', str(store), 'restore', '1', str(out_dir))
    assert proc.returncode == 1 and 'is partial' in proc.stderr and not out_dir.exists(), proc.stderr
    proc = cli('--store', str(store), 'restore-chunks', '1', str(tmp_path / 'any'), '--from', '0,0', '--to', '1,1')
    assert proc.returncode == 1 and 'is partial' in proc.stderr, proc.stderr
    proc = cli('--store', str(store), 'restore', '1', str(out_dir), '--allow-partial')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (out_dir / 'level.dat').read_bytes() == (b / 'level.dat').read_bytes()
    assert (out_dir / 'data' / 'extra.txt').read_text() == 'extra a'
    region = out_dir / 'region' / 'r.1.0.mca'
    for x, z in whole:
        assert chunk(region, x, z) == chunk(b / 'region' / 'r.1.0.mca', x, z), (x, z)
    for x, z in lost:
        assert chunk(region, x, z) == chunk(a / 'region' / 'r.1.0.mca', x, z), (x, z)
    proc = cli('--store', str(store), 'restore-files', '1', str(tmp_path / 'one'), '--path', 'icon.png')
    assert proc.returncode == 0 and (tmp_path / 'one' / 'icon.png').read_bytes() == (a / 'icon.png').read_bytes()

    # The store's log lists what the zip held whole.
    log = ''.join(p.read_text() for p in (store / 'private' / 'logs').glob('*.log'))
    assert 'partial snapshot from world-b.zip: read whole: [' in log and '"level.dat"' in log, log[-2000:]
    assert 'cut in: region/r.1.0.mca' in log

    # The whole world next: stored as after the snapshot before the partial one, not again whole.
    proc = cli('--store', str(store), 'import', str(b))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    reference = tmp_path / 'reference'
    assert cli('--store', str(reference), 'import', str(a), str(b)).returncode == 0
    got, want = manifest(store, 2)['stats'], manifest(reference, 1)['stats']
    assert got['added_chunks'] == want['added_chunks'], (got, want)
    assert got['updated_chunks'] <= want['updated_chunks'], (got, want)


def test_a_zip_cut_in_another_file_keeps_its_start_apart(tmp_path):
    big_a, big_b = os.urandom(200_000), os.urandom(200_000)
    a, b, store, left, out = imported(tmp_path, 'data/big.bin', 0.5, big_a, big_b)
    files = payload(store, 1)['other_files']
    assert files['data/big.bin'] == payload(store, 0)['other_files']['data/big.bin']
    assert '.dragonbackup-partial/data/big.bin' in files
    from storeinfo import metadata
    assert metadata(store, 1)['partial']['member_cut_kept_as'] == '.dragonbackup-partial/data/big.bin'

    # Never in the file's place, nor in a whole restore; only when its folder is named.
    full = tmp_path / 'full'
    assert cli('--store', str(store), 'restore', '1', str(full), '--allow-partial').returncode == 0
    assert (full / 'data' / 'big.bin').read_bytes() == big_a and not (full / '.dragonbackup-partial').exists()
    some = tmp_path / 'some'
    assert cli('--store', str(store), 'restore-files', '1', str(some), '--path', 'big.bin').returncode == 0
    assert (some / 'data' / 'big.bin').read_bytes() == big_a and not (some / '.dragonbackup-partial').exists()
    kept = tmp_path / 'kept'
    assert cli('--store', str(store), 'restore-files', '1', str(kept), '--path', '/.dragonbackup-partial/').returncode == 0
    assert (kept / '.dragonbackup-partial' / 'data' / 'big.bin').read_bytes() == big_b[:left]


def test_a_region_file_cut_in_its_header_is_listed_as_before(tmp_path):
    a, b, store, left, out = imported(tmp_path, 'region/r.1.0.mca', 0.01)
    assert left < 8192
    from storeinfo import metadata
    info = metadata(store, 1)['partial']
    assert info['member_cut'] == 'region/r.1.0.mca' and info['member_cut_chunks_lost'] is None, info
    assert payload(store, 1)['regions']['region/r.1.0.mca'] == payload(store, 0)['regions']['region/r.1.0.mca']


def test_no_partial_refuses_a_cut_off_zip(tmp_path):
    a = world(tmp_path / 'a' / 'world', 'a', 1_700_000_000_000)
    archive = tmp_path / 'world-a.zip'
    cut_zip(a, archive, 'region/r.1.0.mca', 0.5)
    proc = cli('--store', str(tmp_path / 'store'), 'import', str(archive), '--no-partial')
    assert proc.returncode == 1 and 'the zip file is cut off' in proc.stderr, proc.stderr
