"""Snapshot payloads in store format 4: a payload may be a delta against the most recent
full payload (never against another delta), kept only while it is small; every snapshot
still loads, verifies and restores exactly, in both engines."""
import gzip
import json

import pytest

from dragonbackup.snapshot_v2 import PAYLOAD_DELTA_MAX_RATIO, apply_payload_delta, payload_delta
from test_chunk_hashes import _cli, _engines
from test_diff_dictionaries import write_pairs_world

BASE = {
    'regions': {
        'region/r.0.0.mca': {'0,0': 0, '1,0': 0, '_ts': [1, 2]},
        'region/r.1.0.mca': {'0,0': 0},
    },
    'other_files': {'level.dat': 0, 'data/raids.dat': {'ref': 0, 'mode': 420}},
}


def test_delta_round_trips_changes_additions_and_removals():
    new = {
        'regions': {
            'region/r.0.0.mca': {'0,0': 'D:1:0', '_ts': [1, 3], '2,0': 1},  # changed, added, '1,0' removed
            'region/r.2.0.mca': {'5,5': 1},                                # new region; r.1.0 removed
        },
        'other_files': {'level.dat': 'D:1:0', 'stats/x.json': 1},          # raids.dat removed
    }
    delta = payload_delta(BASE, new)
    assert delta['regions']['region/r.0.0.mca'] == {'0,0': 'D:1:0', '_ts': [1, 3], '2,0': 1, '1,0': None}
    assert delta['regions']['region/r.1.0.mca'] is None
    assert apply_payload_delta(BASE, delta) == new
    assert payload_delta(BASE, BASE) == {'regions': {}, 'other_files': {}}


def test_values_a_delta_cannot_express_keep_the_payload_full():
    assert payload_delta(BASE, {'regions': {'region/r.0.0.mca': {'0,0': None}}, 'other_files': {}}) is None
    assert payload_delta(BASE, {'regions': {}, 'other_files': {'level.dat': None}}) is None
    assert payload_delta({'regions': {'r': [1]}}, {'regions': {'r': [2]}}) is None


def _payload_files(store):
    out = []
    for path in sorted((store / 'snapshots').glob('*_*.json'), key=lambda p: int(p.stem.rsplit('_', 1)[1])):
        manifest = json.loads(path.read_text())
        with gzip.open(store / 'snapshots' / manifest['payload_file'], 'rt') as handle:
            raw = json.load(handle)
        out.append((manifest, raw))
    return out


@pytest.mark.parametrize('engine', _engines())
def test_unchanged_snapshots_store_small_deltas_against_the_last_full_payload(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    sides = 'aabb'  # one file changes, then every chunk, then one file again
    for index, side in enumerate(sides):
        write_pairs_world(world, side)
        (world / 'note.txt').write_text(str(index))  # (an unchanged world would share the payload file)
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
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
    # Every snapshot restores exactly, whichever engine reads the store.
    from compare_worlds import compare
    from java_parity import CLI_JAR
    for reader in ['python'] + (['java'] if CLI_JAR.exists() else []):
        for index, side in enumerate(sides):
            out, expected = tmp_path / f'restored-{reader}-{index}', tmp_path / f'expected-{index}'
            proc = _cli(reader)('--store', str(store), 'restore', str(index), str(out))
            assert proc.returncode == 0, proc.stdout + proc.stderr
            if not expected.exists():
                write_pairs_world(expected, side)
                (expected / 'note.txt').write_text(str(index))
            problems, summary = compare(expected, out)
            assert not problems, f'{reader} reading snapshot {index}: {summary}'


@pytest.mark.parametrize('engine', _engines())
def test_a_missing_base_payload_is_reported(tmp_path, engine):
    cli = _cli(engine)
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_pairs_world(world, 'a')
    for index in range(2):
        (world / 'note.txt').write_text(str(index))
        assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    base = _payload_files(store)[1][1]['delta_of']
    (store / 'snapshots' / base).unlink()
    proc = cli('--store', str(store), 'restore', '1', str(tmp_path / 'out'))
    assert proc.returncode != 0
    assert 'payload' in (proc.stdout + proc.stderr).lower()
