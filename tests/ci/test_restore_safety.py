"""A store can come from someone else (a shared world history): a restore must never write
outside its target folder, whatever paths the snapshot names."""
import gzip
import json

import pytest

from test_chunk_restore import VERSION, _engines, java_cli
from test_end_to_end import dragonbackup as python_cli, write_world


@pytest.mark.parametrize('engine', _engines())
@pytest.mark.parametrize('key', ['../escaped.txt', 'sub/../../escaped.txt', '/tmp/escaped.txt', 'C:/escaped.txt'])
def test_restore_refuses_paths_outside_the_target(tmp_path, engine, key):
    cli = python_cli if engine == 'python' else java_cli
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    manifest = json.loads(next((store / 'snapshots').rglob('*.json')).read_text())
    payload_path = next(p for p in (store / 'snapshots').rglob('*') if p.name == manifest['payload_file'].split('/')[-1])
    payload = json.loads(gzip.decompress(payload_path.read_bytes()))
    payload['other_files'][key] = payload['other_files']['icon.png']  # same content, a path outside the world
    payload_path.write_bytes(gzip.compress(json.dumps(payload).encode()))
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode != 0, proc.stdout + proc.stderr
    assert 'outside the world folder' in proc.stdout + proc.stderr
    assert not (tmp_path / 'out' / 'escaped.txt').exists() and not (tmp_path / 'escaped.txt').exists()
