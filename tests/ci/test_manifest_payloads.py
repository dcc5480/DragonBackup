"""Snapshot payloads in store format 4: a payload may be a delta against the most recent
full payload (never against another delta), kept only while it is small; every snapshot
still loads, verifies and restores exactly. (Making and applying deltas is tested in
StoreFormatsTest.java.)"""
import gzip
import json

from conftest import cli
from test_diff_dictionaries import write_pairs_world

PAYLOAD_DELTA_MAX_RATIO = 0.5  # Manifests.PAYLOAD_DELTA_MAX_RATIO

def _payload_files(store):
    out = []
    for path in sorted((store / 'snapshots').glob('*_*.json'), key=lambda p: int(p.stem.rsplit('_', 1)[1])):
        manifest = json.loads(path.read_text())
        with gzip.open(store / 'snapshots' / manifest['payload_file'], 'rt') as handle:
            raw = json.load(handle)
        out.append((manifest, raw))
    return out


def test_unchanged_snapshots_store_small_deltas_against_the_last_full_payload(tmp_path):
    store, world = tmp_path / 'store', tmp_path / 'world'
    sides = 'aabb'  # one file changes, then every chunk, then one file again
    for index, side in enumerate(sides):
        write_pairs_world(world, side)
        (world / 'note.txt').write_text(str(index))  # (an unchanged world would share the payload file)
        proc = cli('--store', str(store), 'backup', str(world), '--no-game-folder')
        assert proc.returncode == 0, proc.stdout + proc.stderr

    payloads = _payload_files(store)
    kinds = ['delta' if 'delta_of' in raw else 'full' for _, raw in payloads]
    assert kinds == ['full', 'delta', 'full', 'delta'], kinds
    for manifest, raw in payloads:
        assert manifest.get('payload_delta_of') == raw.get('delta_of')
    assert payloads[1][1]['delta_of'] == payloads[0][0]['payload_file']
    assert payloads[3][1]['delta_of'] == payloads[2][0]['payload_file']
    for index in (1, 3):
        full_size = len(json.dumps({k: payloads[index - 1][1][k] for k in ('regions', 'other_files')}))
        assert len(json.dumps(payloads[index][1])) < PAYLOAD_DELTA_MAX_RATIO * full_size

    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    from compare_worlds import compare
    for index, side in enumerate(sides):
        out, expected = tmp_path / f'restored-{index}', tmp_path / f'expected-{index}'
        proc = cli('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        write_pairs_world(expected, side)
        (expected / 'note.txt').write_text(str(index))
        problems, summary = compare(expected, out)
        assert not problems, f'snapshot {index}: {summary}'


def test_a_missing_base_payload_is_reported(tmp_path):
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_pairs_world(world, 'a')
    for index in range(2):
        (world / 'note.txt').write_text(str(index))
        assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    base = _payload_files(store)[1][1]['delta_of']
    (store / 'snapshots' / base).unlink()
    proc = cli('--store', str(store), 'restore', '1', str(tmp_path / 'out'))
    assert proc.returncode != 0
    assert 'payload' in (proc.stdout + proc.stderr).lower()
