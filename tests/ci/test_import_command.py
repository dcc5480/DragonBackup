"""The import command: world folders, archives and URLs become validated snapshots.

Worlds are assembled from the corpus (see test_end_to_end). Sources must be left as they
were, downloads and extracted copies removed, and every snapshot must restore exactly.
"""
import functools
import http.server
import json
import os
import shutil
import tarfile
import threading
import zipfile
from pathlib import Path

import pytest
from conftest import CORPUS, cli, corpus_versions

from compare_worlds import compare
from test_end_to_end import THRESHOLD, write_world

VERSION = corpus_versions()[-1]


def _server_dir(root: Path, side: str) -> Path:
    """A server folder holding the world (with a mod's backup folder the rules leave out)."""
    write_world(root / 'server' / 'world', VERSION, side)
    (root / 'server' / 'server.properties').write_text('level-name=world\n')
    (root / 'server' / 'world' / 'backup').mkdir()
    (root / 'server' / 'world' / 'backup' / 'old.dat').write_bytes(b'old')
    return root


def _cut_last_chunk(region: Path):
    data = region.read_bytes()
    ends = []
    for i in range(1024):
        sector = int.from_bytes(data[i * 4:i * 4 + 3], 'big')
        if sector:
            ends.append(sector * 4096 + 4 + int.from_bytes(data[sector * 4096:sector * 4096 + 4], 'big'))
    region.write_bytes(data[:max(ends) - 1])


def _serve(directory: Path):
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(directory))
    handler.log_message = lambda *a: None
    server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def _snapshot_metadata(store: Path):
    """Each snapshot's metadata with its private data (where it was imported from)."""
    from storeinfo import metadata
    versions = sorted(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*.json'))
    return [metadata(store, v) for v in versions]


def test_import_folders_archives_and_urls(tmp_path):
    sources = tmp_path / 'sources'
    # A folder, a zip written with Windows separators, and a tar.gz fetched over HTTP.
    folder = _server_dir(sources / 'daily.2', 'a')
    staging = _server_dir(tmp_path / 'staging-b', 'b')
    with zipfile.ZipFile(sources / 'daily.1.zip', 'w', zipfile.ZIP_DEFLATED) as z:
        for f in sorted(staging.rglob('*')):
            if f.is_file():
                z.write(f, str(f.relative_to(staging)).replace('/', '\\'))
    staging_c = _server_dir(tmp_path / 'staging-c', 'a')
    (staging_c / 'server' / 'world' / 'icon.png').write_bytes(b'\x89PNG third')
    _cut_last_chunk(staging_c / 'server' / 'world' / 'region' / 'r.1.0.mca')  # as a crash can leave it
    with tarfile.open(sources / 'daily.0.tar.gz', 'w:gz') as t:
        t.add(staging_c / 'server', arcname='server')
    before = {p: p.stat().st_mtime_ns for p in sources.rglob('*')}

    server = _serve(sources)
    try:
        url = f'http://127.0.0.1:{server.server_address[1]}/daily.0.tar.gz'
        store, report = tmp_path / 'store', tmp_path / 'report.jsonl'
        proc = cli('--store', str(store), 'import', str(folder), str(sources / 'daily.1.zip'), url,
                         '--restore-check', '--report', str(report), '--sort', 'given')
    finally:
        server.shutdown()
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'left out by the ignore rules: backup/' in proc.stderr
    assert 'daily.0: region/r.1.0.mca could not be read as a region file' in proc.stderr

    assert {p: p.stat().st_mtime_ns for p in sources.rglob('*')} == before, 'sources must be left untouched'
    assert not (tmp_path / '.store-import').exists(), 'downloads and extracted copies must be removed'
    meta = _snapshot_metadata(store)
    assert [m['import_validated'] for m in meta] == [True, True, True]
    assert meta[2]['import_source'] == url
    assert 'import_source' not in json.loads(next((store / 'snapshots').glob('*_2.json')).read_text())['metadata'], \
        'where a snapshot came from is private'
    records = [json.loads(line) for line in report.read_text().splitlines()]
    assert [r['snapshot'] for r in records] == [0, 1, 2]
    assert all(r['ignored'] == ['backup/'] for r in records)

    listing = cli('--store', str(store), 'list')
    assert [line.split()[-1] for line in listing.stdout.splitlines()] == ['daily.2', 'daily.1', 'daily.0']
    for snapshot, expected in enumerate((folder, staging, staging_c)):
        out = tmp_path / f'restored-{snapshot}'
        proc = cli('--store', str(store), 'restore', str(snapshot), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        shutil.rmtree(expected / 'server' / 'world' / 'backup')
        problems, summary = compare(expected / 'server' / 'world', out, exact=True)
        assert not problems, f'{summary}: {problems[:5]}'


def test_import_resumes_and_stops_when_validation_fails(tmp_path):
    first = _server_dir(tmp_path / 'first', 'a')
    second = _server_dir(tmp_path / 'second', 'b')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'import', str(first))
    assert proc.returncode == 0, proc.stdout + proc.stderr

    # Rerunning with one more source imports only that one.
    proc = cli('--store', str(store), 'import', str(first), str(second))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert len(_snapshot_metadata(store)) == 2

    # A snapshot left unvalidated (an interrupted import) is validated again on the next
    # run; when its source no longer matches, the import stops with an error.
    manifest = sorted((store / 'snapshots').glob('*_1.json'))[0]
    data = json.loads(manifest.read_text())
    del data['metadata']['import_validated']
    manifest.write_text(json.dumps(data))
    (second / 'server' / 'world' / 'icon.png').write_bytes(b'\x89PNG changed')
    proc = cli('--store', str(store), 'import', str(first), str(second))
    assert proc.returncode == 1
    assert 'does not match its source' in proc.stderr and 'icon.png' in proc.stderr
    assert len(_snapshot_metadata(store)) == 2


def test_import_reads_files_changed_with_the_same_size_and_time(tmp_path):
    """Copies of a world can hold a file whose content differs while its size and time do not
    (written through a memory map on Windows). A backup reads such a file in its turn; an
    import reads every file of every copy, so each snapshot is exact, a repeat adds nothing."""
    sources, contents = [], (300_000, 700_000, None)
    for n, at in enumerate(contents):
        source = _server_dir(tmp_path / f'copy-{n}', 'a')
        world = source / 'server' / 'world'
        mapped = world / 'data' / 'mapped.dat'
        mapped.parent.mkdir(exist_ok=True)
        data = bytearray(2 << 20)
        data[contents[n - 1] if at is None else at] = 1  # outside the sample; the third repeats the second
        mapped.write_bytes(data)
        (mapped.parent / 'first.dat').write_bytes(bytes(3 << 20))  # the rolling read's first, not mapped.dat
        for p in world.rglob('*'):
            os.utime(p, (1_700_000_000, 1_700_000_000))
        sources.append(world)
    store, report = tmp_path / 'store', tmp_path / 'report.jsonl'
    proc = cli('--store', str(store), 'import', *map(str, sources), '--sort', 'given', '--restore-check',
               '--report', str(report), jvm_args=('-Ddragonbackup.rereadEvery=24',))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert [json.loads(line)['unchanged'] for line in report.read_text().splitlines()] == [False, False, True]
    for n, world in enumerate(sources):
        out = tmp_path / f'restored-{n}'
        proc = cli('--store', str(store), 'restore', str(n), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (out / 'data' / 'mapped.dat').read_bytes() == (world / 'data' / 'mapped.dat').read_bytes()

    # --trust-times: neither read nor checked, so the import goes on with the content as last read.
    trusting = tmp_path / 'trusting'
    proc = cli('--store', str(trusting), 'import', *map(str, sources), '--sort', 'given', '--restore-check', '--trust-times')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    skipped = [json.loads(p.read_text())['stats']['files_not_read_again']
               for p in sorted((trusting / 'snapshots').glob('*.json'), key=lambda p: int(p.stem.rsplit('_', 1)[1]))]
    assert skipped[0] == 0 and skipped[1] > 2 and skipped[2] > 2, skipped
    out = tmp_path / 'restored-trusting'
    assert cli('--store', str(trusting), 'restore', '1', str(out)).returncode == 0
    assert (out / 'data' / 'mapped.dat').read_bytes() == (sources[0] / 'data' / 'mapped.dat').read_bytes()


def test_import_refuses_ambiguous_sources(tmp_path):
    source = tmp_path / 'two-worlds'
    write_world(source / 'world', VERSION, 'a')
    write_world(source / 'world_nether', VERSION, 'b')
    proc = cli('--store', str(tmp_path / 'store'), 'import', str(source))
    assert proc.returncode == 1 and 'choose one with --world' in proc.stderr
    proc = cli('--store', str(tmp_path / 'store'), 'import', str(source), '--world', 'world_nether')
    assert proc.returncode == 0, proc.stdout + proc.stderr


def test_import_names_unreadable_sources(tmp_path):
    """With --no-partial, a zip cut off while it was being written (as a backup copied mid-write
    leaves it) or an empty one is named with the reason before anything is imported;
    --skip-unreadable-sources imports the rest and reports what it left out. (Without it, a cut-off zip
    is a partial snapshot: test_partial_imports.py.)"""
    good = tmp_path / 'good' / 'world'
    write_world(good, VERSION, 'a')
    archive = tmp_path / 'backups' / 'Backup-world-1.zip'
    archive.parent.mkdir()
    shutil.make_archive(str(archive.with_suffix('')), 'zip', good.parent, 'world')
    cut = tmp_path / 'backups' / 'Backup-world-2.zip'
    cut.write_bytes(archive.read_bytes()[:archive.stat().st_size // 2])
    empty = tmp_path / 'backups' / 'Backup-world-3.zip'
    empty.write_bytes(b'')
    store, report = tmp_path / 'store', tmp_path / 'report.jsonl'

    proc = cli('--store', str(store), 'import', str(archive), str(cut), str(empty), str(good), '--no-partial')
    assert proc.returncode == 1
    assert '2 source(s) cannot be read, so nothing was imported' in proc.stderr
    assert f'{cut}: the zip file is cut off' in proc.stderr and f'{empty}: the file is empty' in proc.stderr
    assert '--skip-unreadable-sources' in proc.stderr and not store.exists()

    proc = cli('--store', str(store), 'import', str(cut), str(archive), '--sort', 'given', '--no-partial')
    assert proc.returncode == 1 and f'{cut}: the zip file is cut off' in proc.stderr

    proc = cli('--store', str(store), 'import', str(archive), str(cut), str(empty), str(good),
                     '--skip-unreadable-sources', '--report', str(report), '--no-partial')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert proc.stderr.count('skipped the world, which cannot be read') == 2
    assert len(_snapshot_metadata(store)) == 2
    skipped = [r.get('source') for r in map(json.loads, report.read_text().splitlines()) if 'skipped' in r]
    assert skipped == [str(cut), str(empty)]

    # A world folder given as its own environment is refused before anything is read.
    proc = cli('--store', str(tmp_path / 'store2'), 'import', str(good), '--environments', str(good))
    assert proc.returncode == 2 and 'is the world folder' in proc.stderr


@pytest.mark.parametrize('sort', ['saved', 'given'])
def test_an_archive_with_a_file_name_the_system_refuses_is_an_unreadable_source(tmp_path, sort):
    good = tmp_path / 'good' / 'world'
    write_world(good, VERSION, 'a')
    (good / 'data').mkdir(exist_ok=True)
    (good / 'data' / 'odd_name.dat').write_bytes(b'x')
    archive = tmp_path / 'odd.zip'
    shutil.make_archive(str(archive.with_suffix('')), 'zip', good.parent, 'world')
    archive.write_bytes(archive.read_bytes().replace(b'odd_name.dat', b'odd\0name.dat'))
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'import', str(archive), str(good), '--sort', sort)
    assert proc.returncode == 1 and 'this system does not allow' in proc.stderr, proc.stdout + proc.stderr
    proc = cli('--store', str(store), 'import', str(archive), str(good), '--sort', sort, '--skip-unreadable-sources')
    assert proc.returncode == 0 and 'skipped the world' in proc.stderr, proc.stdout + proc.stderr
    assert len(_snapshot_metadata(store)) == 1


def _java_cli_loud(*args):
    """The CLI without -q (its progress and summary lines)."""
    import subprocess
    from java_cli import java_command, java_env
    return subprocess.run([*java_command(), *args], env=java_env(), capture_output=True, text=True)


def _set_last_played(world: Path, millis: int):
    from mcdata.nbt import parse_nbt, serialize_nbt
    name, root = parse_nbt((world / 'level.dat').read_bytes())
    data = root.get('Data', root)
    data['LastPlayed'] = millis  # above 2^31, so stored as a long
    (world / 'level.dat').write_bytes(serialize_nbt(name, root))


def _copy_world(source: Path, dest: Path):
    shutil.copytree(source, dest, copy_function=shutil.copy2)


def test_import_orders_by_save_time_and_explains_ties(tmp_path):
    """Sources named alike (.../monthly.N/world) given out of order: sorted by LastPlayed;
    ties go by the newest chunk save time, then file times, then the order given (with a
    warning when the tied worlds differ); identical copies are reported as unchanged."""
    import os
    from mcdata.region import RegionFileWriter
    base = tmp_path / 'rsnapshot'
    a = base / 'monthly.4' / 'world'
    write_world(a, VERSION, 'a')
    _set_last_played(a, 1_700_000_000_000)
    b = base / 'monthly.0' / 'world'
    write_world(b, VERSION, 'b')
    _set_last_played(b, 1_700_000_100_000)
    for f in b.rglob('*'):
        os.utime(f, (1_700_000_100, 1_700_000_100))
    c = base / 'monthly.1' / 'world'  # an identical copy of b
    _copy_world(b, c)
    e = base / 'monthly.2' / 'world'  # differs from b, but nothing inside says which is newer
    _copy_world(b, e)
    (e / 'icon.png').write_bytes(b'\x89PNG other')
    os.utime(e / 'icon.png', (1_700_000_100, 1_700_000_100))
    d = base / 'monthly.3' / 'world'  # same LastPlayed, but a chunk saved later
    _copy_world(b, d)
    writer = RegionFileWriter(d / 'region' / 'r.7.7.mca')
    writer.add_chunk(0, 0, sorted((CORPUS / VERSION / 'chunks').glob('*.bin'))[0].read_bytes(), timestamp=1_800_000_000)
    writer.finalize()

    store = tmp_path / 'store'
    proc = _java_cli_loud('--store', str(store), 'import', str(d), str(b), str(c), str(e), str(a), '--restore-check')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'ordered by save time' in proc.stdout
    listing = cli('--store', str(store), 'list')
    assert [line.split()[-1] for line in listing.stdout.splitlines()] == [
        'monthly.4/world', 'monthly.0/world', 'monthly.1/world', 'monthly.2/world', 'monthly.3/world']
    lines = {line.split()[1]: line for line in proc.stdout.splitlines() if line.startswith('[')}
    assert 'unchanged' in lines['monthly.1/world']
    assert 'monthly.2/world: saved at the same time as the previous world' in proc.stderr
    assert 'the order given' in proc.stderr
    assert 'monthly.3/world: saved at the same time' not in proc.stderr  # its chunk times decided


def _server_with_mods(root: Path, side: str, mod_size: int) -> Path:
    server = _server_dir(root, side) / 'server'
    (server / 'mods').mkdir()
    (server / 'mods' / 'somemod.jar').write_bytes(bytes(range(256)) * mod_size)
    (server / 'logs').mkdir()
    (server / 'logs' / 'latest.log').write_text('log\n')
    (server / 'cache').mkdir()
    (server / 'cache' / 'index.bin').write_bytes(b'cached')
    return server


def test_import_with_environments(tmp_path):
    """--environments pairs environment sources with the world sources by position ("-" for
    none); environments left over and --environment ones are standalone snapshots. Paired
    environments leave out their world, link to the world snapshot, and are validated,
    restore-checked and found again on rerun."""
    servers = [_server_with_mods(tmp_path / f'hourly.{2 - i}', side, 10 + i) for i, side in enumerate('aab')]
    extra = tmp_path / 'spare' / 'server'  # an environment with no world of its own
    extra.mkdir(parents=True)
    (extra / 'server.properties').write_text('level-name=other\n')
    store = tmp_path / 'stores' / 'world-store'
    worlds = [str(s / 'world') for s in servers]
    args = ['--store', str(store), 'import', *worlds, '--environments', str(servers[0]), '-', str(servers[2]),
            str(servers[1]), '--environment', str(extra), '--restore-check', '--report', str(tmp_path / 'report.jsonl')]
    proc = cli(*args)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'environment: 1 path(s) left out by the ignore rules: cache/' in proc.stderr  # latest.log is kept
    env_store = tmp_path / 'stores' / '_environments' / 'server'
    meta = _snapshot_metadata(store)
    env_meta = _snapshot_metadata(env_store)
    assert [m.get('linked_environment_snapshot_version') for m in meta] == [0, None, 1]
    linked = {m['import_source']: m.get('linked_world_snapshot_version') for m in env_meta}
    assert linked == {str(servers[0]): 0, str(servers[2]): 2, str(servers[1]): None, str(extra): None}
    assert all(m.get('linked_environment_root') is None for m in meta), 'a restore must not target the source'
    assert all(m['import_restore_checked'] for m in env_meta)
    records = [json.loads(line) for line in (tmp_path / 'report.jsonl').read_text().splitlines()]
    assert len(records) == 5 and sum(1 for r in records if r['source'] is None) == 2

    out = tmp_path / 'restored-env'
    assert cli('--store', str(env_store), 'restore', '1', str(out), '--confirm').returncode == 0
    assert (out / 'mods' / 'somemod.jar').read_bytes() == bytes(range(256)) * 12
    assert (out / 'server.properties').exists()
    assert (out / 'logs' / 'latest.log').read_text() == 'log\n'
    assert not (out / 'world').exists() and not (out / 'cache').exists()

    # Rerunning finds every snapshot again instead of adding new ones.
    proc = cli(*args)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert len(_snapshot_metadata(env_store)) == 4 and len(_snapshot_metadata(store)) == 3


@pytest.mark.parametrize('sort', ['saved', 'given'])
def test_skip_unreadable_keeps_the_readable_half_of_a_pair(tmp_path, sort):
    """With --skip-unreadable-sources (and --no-partial), a world whose zip is cut off still has its environment imported
    on its own, and an environment whose zip is cut off still has its world imported, both
    when ordering reads the sources first and when extraction finds the problem."""
    servers = [_server_with_mods(tmp_path / f'hourly.{1 - i}', side, 10 + i) for i, side in enumerate('ab')]
    cut = []
    for name, folder in (('world-0', servers[0] / 'world'), ('server-1', servers[1])):
        z = Path(shutil.make_archive(str(tmp_path / name), 'zip', folder.parent, folder.name))
        z.write_bytes(z.read_bytes()[:z.stat().st_size // 2])
        cut.append(z)
    store = tmp_path / 'stores' / 'world-store'
    proc = cli('--store', str(store), 'import', str(cut[0]), str(servers[1] / 'world'),
                     '--environments', str(servers[0]), str(cut[1]), '--sort', sort, '--skip-unreadable-sources', '--no-partial')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert f'skipped the world, which cannot be read: {cut[0]}: the zip file is cut off' in proc.stderr
    assert 'its environment is imported on its own' in proc.stderr
    assert f'skipped the environment, which cannot be read: {cut[1]}: the zip file is cut off' in proc.stderr
    assert 'its world is imported without it' in proc.stderr
    meta = _snapshot_metadata(store)
    assert [(m['import_source'], m.get('linked_environment_snapshot_version')) for m in meta] == [
        (str(servers[1] / 'world'), None)]
    env_meta = _snapshot_metadata(tmp_path / 'stores' / '_environments' / 'server')
    assert [(m['import_source'], m.get('linked_world_snapshot_version')) for m in env_meta] == [(str(servers[0]), None)]


def test_import_large_environment_file(tmp_path):
    """A large file in an environment (an old world archive left in the server folder) is
    stored in parts, validated and restore-checked part by part, and reported."""
    import os
    server = _server_dir(tmp_path / 'hourly.0', 'a') / 'server'
    big = os.urandom(THRESHOLD + 12345)
    (server / 'world-20190426.zip').write_bytes(big)
    store = tmp_path / 'stores' / 'world-store'
    proc = _java_cli_loud('--store', str(store), 'import', str(server / 'world'), '--environments', str(server),
                          '--restore-check')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'world-20190426.zip (0.07 GB) is backed up in parts' in proc.stderr
    out = tmp_path / 'restored'
    assert cli('--store', str(tmp_path / 'stores' / '_environments' / 'server'), 'restore', '0', str(out), '--confirm').returncode == 0
    assert (out / 'world-20190426.zip').read_bytes() == big


def test_import_environment_from_the_worlds_archive(tmp_path):
    """An environment source naming the world's own archive is the archive's top folder,
    without the world; an environment sources file can have gaps ("-" or empty lines)."""
    zips = []
    for i, side in enumerate('ab'):
        server = _server_with_mods(tmp_path / f'staging-{i}', side, 10 + i)
        z = tmp_path / f'daily.{1 - i}.zip'
        with zipfile.ZipFile(z, 'w') as out:
            for f in sorted(server.rglob('*')):
                if f.is_file():
                    out.write(f, str(f.relative_to(server.parent)))
        zips.append(z)
    env_list = tmp_path / 'environments.txt'
    env_list.write_text(f'# first world without one\n-\n{zips[1]}\n\n')
    store = tmp_path / 'stores' / 'w'
    proc = cli('--store', str(store), 'import', *map(str, zips), '--environment-sources-file', str(env_list))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    env_store = tmp_path / 'stores' / '_environments' / 'server'
    assert [m.get('linked_environment_snapshot_version') for m in _snapshot_metadata(store)] == [None, 0]
    out = tmp_path / 'restored-env'
    assert cli('--store', str(env_store), 'restore', '0', str(out), '--confirm').returncode == 0
    assert (out / 'mods' / 'somemod.jar').read_bytes() == bytes(range(256)) * 11
    assert not (out / 'world').exists()


def _to_zip64(path: Path):
    """Rewrites a small zip the way archives over 4 GB are stored: every central directory
    entry keeps its sizes and offset in a ZIP64 extra field, and a ZIP64 end record and
    locator precede the end of central directory record."""
    import struct
    data = path.read_bytes()
    eocd = data.rindex(b'PK\x05\x06')
    entries, cd_size, cd_offset = struct.unpack('<HII', data[eocd + 10:eocd + 20])
    cd, p, new = data[cd_offset:cd_offset + cd_size], 0, bytearray()
    for _ in range(entries):
        head = bytearray(cd[p:p + 46])
        csize, usize = struct.unpack('<II', head[20:28])
        nlen, xlen, clen = struct.unpack('<HHH', head[28:34])
        offset = struct.unpack('<I', head[42:46])[0]
        name, extra, comment = cd[p + 46:p + 46 + nlen], cd[p + 46 + nlen:p + 46 + nlen + xlen], cd[p + 46 + nlen + xlen:p + 46 + nlen + xlen + clen]
        z64 = struct.pack('<HHQQQ', 1, 24, usize, csize, offset)
        head[20:28] = struct.pack('<II', 0xFFFFFFFF, 0xFFFFFFFF)
        head[42:46] = struct.pack('<I', 0xFFFFFFFF)
        head[30:32] = struct.pack('<H', xlen + len(z64))
        new += head + name + z64 + extra + comment
        p += 46 + nlen + xlen + clen
    body = data[:cd_offset]
    eocd64_at = len(body) + len(new)
    eocd64 = struct.pack('<IQHHIIQQQQ', 0x06064b50, 44, 45, 45, 0, 0, entries, entries, len(new), cd_offset)
    locator = struct.pack('<IIQI', 0x07064b50, 0, eocd64_at, 1)
    end = struct.pack('<IHHHHIIH', 0x06054b50, 0, 0, 0xFFFF, 0xFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0)
    path.write_bytes(body + new + eocd64 + locator + end)


class _RangeHandler(http.server.SimpleHTTPRequestHandler):
    """Serves byte ranges (bytes=a-b and bytes=-n), as most web servers do."""

    def log_message(self, *args):
        pass

    def send_head(self):
        rng = self.headers.get('Range')
        path = Path(self.translate_path(self.path))
        if not rng or not path.is_file():
            return super().send_head()
        data = path.read_bytes()
        spec = rng.split('=', 1)[1]
        start, end = spec.split('-')
        if start == '':
            start, end = len(data) - int(end), len(data) - 1
        else:
            start, end = int(start), int(end) if end else len(data) - 1
        end = min(end, len(data) - 1)
        self.send_response(206)
        self.send_header('Content-Range', f'bytes {start}-{end}/{len(data)}')
        self.send_header('Content-Length', str(end - start + 1))
        self.end_headers()
        import io
        return io.BytesIO(data[start:end + 1])


def test_import_orders_zip_links_by_save_time(tmp_path):
    """Zip links are ordered by their worlds' LastPlayed, read with byte ranges (the zip's
    directory and level.dat only, ZIP64 included); without range support the import asks
    for --sort given."""
    sources = tmp_path / 'sources'
    sources.mkdir()
    for name, side, played in (('b.zip', 'b', 1_700_000_200_000), ('a.zip', 'a', 1_700_000_100_000)):
        world = tmp_path / f'staging-{name}' / 'world'
        write_world(world, VERSION, side)
        _set_last_played(world, played)
        with zipfile.ZipFile(sources / name, 'w', zipfile.ZIP_DEFLATED) as z:
            for f in sorted(world.rglob('*')):
                if f.is_file():
                    z.write(f, str(f.relative_to(world.parent)))
    _to_zip64(sources / 'a.zip')
    handler = functools.partial(_RangeHandler, directory=str(sources))
    server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    plain = _serve(sources)
    try:
        base = f'http://127.0.0.1:{server.server_address[1]}'
        store = tmp_path / 'store'
        proc = cli('--store', str(store), 'import', f'{base}/b.zip', f'{base}/a.zip')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        listing = cli('--store', str(store), 'list')
        assert [line.split()[-1] for line in listing.stdout.splitlines()] == ['a', 'b']
        proc = cli('--store', str(tmp_path / 'other'), 'import', f'http://127.0.0.1:{plain.server_address[1]}/b.zip')
        assert proc.returncode != 0 and '--sort given' in proc.stderr
    finally:
        server.shutdown()
        plain.shutdown()


def test_import_zip_names_of_old_programs(tmp_path):
    """Names in a zip without the UTF-8 mark: DOS's code page, on every Java."""
    world = tmp_path / 'world'
    write_world(world, VERSION, 'a')
    (world / 'data').mkdir(exist_ok=True)
    (world / 'data' / 'x.txt').write_text('hi')
    archive = tmp_path / 'old.zip'

    class Dos(zipfile.ZipInfo):
        def _encodeFilenameFlags(self):
            return self.filename.encode('cp437'), 0

    with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as z:
        for p in sorted(world.rglob('*')):
            if p.is_file():
                info = Dos('Überwelt/' + p.relative_to(world).as_posix().replace('data/x.txt', 'data/ä.txt'), (2024, 1, 1, 0, 0, 0))
                z.writestr(info, p.read_bytes(), zipfile.ZIP_DEFLATED)
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'import', str(archive))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '0', str(out)).returncode == 0
    import unicodedata
    assert 'ä.txt' in {unicodedata.normalize('NFC', p.name) for p in (out / 'data').iterdir()}


def test_import_tar_links(tmp_path):
    """tar stores a file it has already as a hard link to it: it has that file's content. Links to elsewhere are named, not followed."""
    import io
    world = tmp_path / 'world'
    write_world(world, VERSION, 'a')
    (world / 'data').mkdir(exist_ok=True)
    (world / 'data' / 'a.txt').write_text('hello')
    archive = tmp_path / 'w.tar.gz'
    with tarfile.open(archive, 'w:gz') as t:
        t.add(world, 'world')
        for name, kind, target in (('world/data/hard.txt', tarfile.LNKTYPE, 'world/data/a.txt'), ('world/data/soft.txt', tarfile.SYMTYPE, '/etc/hosts')):
            info = tarfile.TarInfo(name)
            info.type, info.linkname = kind, target
            t.addfile(info, io.BytesIO())
    store = tmp_path / 'store'
    proc = _java_cli_loud('--store', str(store), 'import', str(archive))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'soft.txt' in proc.stdout + proc.stderr
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '0', str(out)).returncode == 0
    assert (out / 'data' / 'hard.txt').read_text() == 'hello' and not (out / 'data' / 'soft.txt').exists()


def test_import_keeps_space_free_and_reads_lists_with_a_byte_order_mark(tmp_path):
    world = tmp_path / 'world'
    write_world(world, VERSION, 'a')
    listed = tmp_path / 'list.txt'
    listed.write_text(str(world) + '\n', encoding='utf-8-sig')  # as Notepad saves it
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'import', '--sources-file', str(listed), '--keep-free', '1000000TB')
    assert proc.returncode != 0 and '--keep-free' in proc.stdout + proc.stderr
    proc = cli('--store', str(store), 'import', '--sources-file', str(listed), '--keep-free', '0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
