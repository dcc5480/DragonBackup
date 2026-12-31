"""Worlds any machine can make for the sample roles (tools/samples.py GENERATED_ROLES): a role
falls back to its generated world when Sample Worlds/samples.json names none on this machine,
tools/long_run.py makes that world first, and generate_series.py --radius asks the server for
every chunk of the area. Making the worlds needs a server, so only the planning is tested here;
the worlds differ from run to run (chunks are generated on several threads), so nothing checks
their bytes."""
import argparse
import json

import long_run
import samples
from harness import generate_series


def _no_file(monkeypatch, tmp_path):
    monkeypatch.setattr(samples, 'FILE', tmp_path / 'samples.json')
    monkeypatch.setattr(samples, 'GENERATED', tmp_path / 'Generated')


def test_a_role_falls_back_to_its_generated_world(monkeypatch, tmp_path):
    _no_file(monkeypatch, tmp_path)
    medium = tmp_path / 'Generated' / '1.21.11' / 'medium' / 'gen-0'
    assert samples.generated('medium-1.21.11') == medium
    assert samples.worlds('medium-1.21.11') == [(medium, None)]
    assert samples.world('medium-1.21.11') == (None, None)  # not made yet
    assert samples.first('medium-1.21.11') == (medium, None)  # for a run that makes it first
    medium.mkdir(parents=True)
    assert samples.world('medium-1.21.11') == (medium, None)
    assert samples.generated('corpus') is None and samples.first('nothing') == (None, None)


def test_a_world_of_your_own_comes_first(monkeypatch, tmp_path):
    _no_file(monkeypatch, tmp_path)
    own = tmp_path / 'own'
    own.mkdir()
    (tmp_path / 'samples.json').write_text(json.dumps({'worlds': {'large': [str(tmp_path / 'gone'), str(own)]}}))
    assert samples.first('large') == (own, None)
    assert samples.worlds('large')[-1] == (samples.generated('large'), None)


def test_the_long_run_makes_a_missing_generated_world_before_the_steps_that_use_it(monkeypatch, tmp_path):
    _no_file(monkeypatch, tmp_path)
    steps = long_run.ordered(long_run.builtin_steps(argparse.Namespace(quick=False, soak_hours=2, soak_players=3)))
    names = [s['name'] for s in steps]
    assert names.index('generate-medium') < names.index('full-disk')
    assert names.index('generate-large') < names.index('progress-check')
    assert 'upgrade-own-12111' not in names  # upgrade-gen-12111 covers a generated world
    make = next(s for s in steps if s['name'] == 'generate-large')['cmd']
    assert make[1:] == ['tools/harness/generate_series.py', '1.21.11', '--snapshots', '1', '--name', 'large',
                        '--radius', '320', '--missing']
    full_disk = next(s for s in steps if s['name'] == 'full-disk')
    assert samples.generated('medium-1.21.11') in full_disk['cmd']


def test_the_long_run_makes_nothing_when_your_own_worlds_are_there(monkeypatch, tmp_path):
    _no_file(monkeypatch, tmp_path)
    own = tmp_path / 'own'
    own.mkdir()
    (tmp_path / 'samples.json').write_text(json.dumps({'worlds': {'large': [str(own)], 'medium-1.21.11': str(own)}}))
    names = [s['name'] for s in long_run.builtin_steps(argparse.Namespace(quick=False, soak_hours=2, soak_players=3))]
    assert 'generate-medium' not in names and 'generate-large' not in names and 'upgrade-own-12111' in names


def test_the_pregeneration_squares_cover_the_area_once():
    for center, radius in (((0, 0), 0), ((0, 0), 20), ((-7, 300), 50)):
        squares = generate_series.pregeneration_squares(center, radius)
        chunks = [(x, z) for x0, z0, x1, z1 in squares for x in range(x0, x1 + 1) for z in range(z0, z1 + 1)]
        assert all((x1 - x0 + 1) * (z1 - z0 + 1) <= 256 for x0, z0, x1, z1 in squares)  # one /forceload each
        assert len(chunks) == len(set(chunks)) == (2 * radius + 1) ** 2
        assert {abs(x - center[0]) for x, _ in chunks} | {abs(z - center[1]) for _, z in chunks} == set(range(radius + 1))


def test_pregeneration_waits_for_every_chunk_and_lets_each_square_go():
    """A server that loads each chunk only some polls after its square was forceloaded."""
    forced, polls, commands = set(), {}, []

    def command(text):
        commands.append(text)
        words = text.split()
        if words[0] == 'save-all':
            return 'Saved the game'
        if words[0] == 'forceload':
            x0, z0, x1, z1 = (int(w) >> 4 for w in words[2:6])
            square = {(x, z) for x in range(x0, x1 + 1) for z in range(z0, z1 + 1)}
            (forced.update if words[1] == 'add' else forced.difference_update)(square)
            return ''
        chunk = (int(words[3]) >> 4, int(words[5]) >> 4)
        assert chunk in forced, 'asked about a chunk not forceloaded'
        polls[chunk] = polls.get(chunk, 0) + 1
        return 'Test passed' if polls[chunk] > (chunk[0] * 7 + chunk[1]) % 3 else 'That position is not loaded'

    generate_series.time.sleep, sleep = (lambda s: None), generate_series.time.sleep
    try:
        assert generate_series.pregenerate(command, (40, -40), 20, in_flight=3, save_every=2) == 41 ** 2
    finally:
        generate_series.time.sleep = sleep
    asked = {c for c, n in polls.items()}
    assert len(asked) == 41 ** 2 and not forced  # every chunk seen loaded, every square let go
    # 9 squares let go, a save after each second one, waiting until it is written
    assert commands.count('save-all flush') == 4
    assert not any(c.startswith(('setblock', 'fill')) for c in commands)  # only tests: the world is not changed
