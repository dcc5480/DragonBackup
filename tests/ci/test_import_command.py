"""The Java CLI's import command: world folders, archives and URLs become validated snapshots.

Worlds are assembled from the corpus (see test_end_to_end). Sources must be left as they
were, downloads and extracted copies removed, and every snapshot must restore exactly.
"""
import functools
import http.server
import json
import shutil
import tarfile
import threading
import zipfile
from pathlib import Path

import pytest
from conftest import corpus_versions

from compare_worlds import compare
from test_chunk_hashes import _java_cli
from test_end_to_end import write_world

VERSION = corpus_versions()[-1]


def _java_built():
    from java_parity import CLI_JAR
    return CLI_JAR.exists()


pytestmark = pytest.mark.skipif(not _java_built(), reason='Java CLI not built')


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
    return [json.loads(p.read_text())['metadata'] for p in sorted((store / 'snapshots').glob('*.json'),
                                                                   key=lambda p: int(p.stem.rsplit('_', 1)[1]))]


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
        proc = _java_cli('--store', str(store), 'import', str(folder), str(sources / 'daily.1.zip'), url,
                         '--restore-check', '--report', str(report))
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
    records = [json.loads(line) for line in report.read_text().splitlines()]
    assert [r['snapshot'] for r in records] == [0, 1, 2]
    assert all(r['ignored'] == ['backup/'] for r in records)

    listing = _java_cli('--store', str(store), 'list')
    assert [line.split()[-1] for line in listing.stdout.splitlines()] == ['daily.2', 'daily.1', 'daily.0']
    for snapshot, expected in enumerate((folder, staging, staging_c)):
        out = tmp_path / f'restored-{snapshot}'
        proc = _java_cli('--store', str(store), 'restore', str(snapshot), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        shutil.rmtree(expected / 'server' / 'world' / 'backup')
        problems, summary = compare(expected / 'server' / 'world', out, exact=True)
        assert not problems, f'{summary}: {problems[:5]}'


def test_import_resumes_and_stops_when_validation_fails(tmp_path):
    first = _server_dir(tmp_path / 'first', 'a')
    second = _server_dir(tmp_path / 'second', 'b')
    store = tmp_path / 'store'
    proc = _java_cli('--store', str(store), 'import', str(first))
    assert proc.returncode == 0, proc.stdout + proc.stderr

    # Rerunning with one more source imports only that one.
    proc = _java_cli('--store', str(store), 'import', str(first), str(second))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert len(_snapshot_metadata(store)) == 2

    # A snapshot left unvalidated (an interrupted import) is validated again on the next
    # run; when its source no longer matches, the import stops with an error.
    manifest = sorted((store / 'snapshots').glob('*_1.json'))[0]
    data = json.loads(manifest.read_text())
    del data['metadata']['import_validated']
    manifest.write_text(json.dumps(data))
    (second / 'server' / 'world' / 'icon.png').write_bytes(b'\x89PNG changed')
    proc = _java_cli('--store', str(store), 'import', str(first), str(second))
    assert proc.returncode == 1
    assert 'does not match its source' in proc.stderr and 'icon.png' in proc.stderr
    assert len(_snapshot_metadata(store)) == 2


def test_import_refuses_ambiguous_sources(tmp_path):
    source = tmp_path / 'two-worlds'
    write_world(source / 'world', VERSION, 'a')
    write_world(source / 'world_nether', VERSION, 'b')
    proc = _java_cli('--store', str(tmp_path / 'store'), 'import', str(source))
    assert proc.returncode == 1 and 'choose one with --world' in proc.stderr
    proc = _java_cli('--store', str(tmp_path / 'store'), 'import', str(source), '--world', 'world_nether')
    assert proc.returncode == 0, proc.stdout + proc.stderr
