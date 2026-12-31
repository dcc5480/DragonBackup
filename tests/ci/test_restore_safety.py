"""A store can come from someone else (a shared world history): a restore must never write
outside its target folder, whatever paths the snapshot names."""
import gzip
import json

import pytest

from conftest import cli
from test_chunk_restore import VERSION
from test_end_to_end import write_world


@pytest.mark.parametrize('key', ['../escaped.txt', 'sub/../../escaped.txt', '/tmp/escaped.txt', 'C:/escaped.txt'])
def test_restore_refuses_paths_outside_the_target(tmp_path, key):
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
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


def test_a_failed_restore_into_a_new_folder_is_set_aside_as_incomplete(tmp_path):
    """What a failed command-line restore wrote into a new (or empty) folder is renamed
    <folder>.incomplete, so nobody takes it for the restored world; a folder that held files
    before is left as it is."""
    import sqlite3
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, VERSION, 'a')
    assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    conn = sqlite3.connect(store / 'store.db')
    conn.execute("DELETE FROM chunks WHERE region_id = (SELECT region_id FROM regions WHERE path = 'region/r.1.0.mca')")
    conn.commit()
    conn.close()

    def restore(*args):
        proc = cli('--store', str(store), *args)
        assert proc.returncode == 1, proc.stdout + proc.stderr
        return proc.stdout + proc.stderr

    out = restore('restore', '0', str(tmp_path / 'restored'))
    assert not (tmp_path / 'restored').exists()
    assert (tmp_path / 'restored.incomplete' / 'level.dat').exists(), out
    assert 'restored.incomplete' in out and 'only part of the snapshot' in out, out
    restore('restore', '0', str(tmp_path / 'restored'))
    assert (tmp_path / 'restored.incomplete-2' / 'level.dat').exists()

    (tmp_path / 'empty').mkdir()
    restore('restore', '0', str(tmp_path / 'empty'))
    assert (tmp_path / 'empty.incomplete' / 'level.dat').exists() and not (tmp_path / 'empty').exists()

    (tmp_path / 'used').mkdir()
    (tmp_path / 'used' / 'mine.txt').write_text('kept')
    restore('restore', '0', str(tmp_path / 'used'))
    assert (tmp_path / 'used' / 'mine.txt').read_text() == 'kept' and not (tmp_path / 'used.incomplete').exists()

    restore('restore-files', '0', str(tmp_path / 'files'), '--path', 'region/')
    assert not (tmp_path / 'files').exists() and (tmp_path / 'files.incomplete').is_dir()
