"""tools/long_run.py keeps free space on the disks its steps write to: a step that would not fit
is skipped, and one that brings free space below what is kept is stopped."""
import os
import subprocess
import sys
import time
import types

import long_run
import pytest

from harness import share

STEPS = """STEPS = [
    dict(name='sleepy', group='zz', cmd=['{python}', '-c', 'print("ran")']),
    dict(name='big', group='zz', disk_gb=10 ** 9, cmd=['{python}', '-c', 'print("ran")']),
]
"""


def test_a_step_that_would_not_fit_is_skipped(tmp_path):
    (tmp_path / 'steps.py').write_text(STEPS)
    out = tmp_path / 'run'
    subprocess.run([sys.executable, str(long_run.REPO / 'tools' / 'long_run.py'), 'sleepy', 'big', '--skip', 'build',
                    '--steps-file', str(tmp_path / 'steps.py'), '--out', str(out), '--record', str(tmp_path / 'rec.md')],
                   check=True, capture_output=True, timeout=120)
    summary = (out / 'summary.txt').read_text()
    assert 'GB free on the fullest disk the steps write to' in summary
    lines = summary.splitlines()
    sleepy, big = (lines[next(i for i, line in enumerate(lines) if line.startswith('== ') and line.endswith(' ' + name)) + 1]
                   for name in ('sleepy', 'big'))
    assert sleepy.startswith('   ok'), summary
    assert big.startswith('   skipped: missing') and 'GB free on the disk holding' in big, summary


def test_a_step_that_fills_the_disk_is_stopped(tmp_path, monkeypatch):
    monkeypatch.setattr(long_run, 'DISK_POLL_S', 0.2)
    free = long_run.least_free()[0]
    log = tmp_path / 'step.log'
    started = time.monotonic()
    code = long_run.run_command([sys.executable, '-c', 'import time; time.sleep(120)'], log, tmp_path,
                                dict(os.environ), free + 10 * long_run.GB)
    assert code == long_run.DISK_STOP
    assert time.monotonic() - started < 60
    assert '==== stopped: only' in log.read_text()


def test_a_step_stopped_for_space_names_its_work_folder_in_the_run(tmp_path):
    out = tmp_path / 'run'
    cmd = ['python', 'tools/ingest_series.py', '--name', 'x', '--work', str(out / 'ingest' / 'x'), '--report', str(out / 'r.txt')]
    assert long_run.work_folders(cmd, out) == [out / 'ingest' / 'x']
    assert long_run.work_folders(['tool', '--work', str(tmp_path / 'elsewhere')], out) == []  # never outside the run
    assert long_run.work_folders(['tool', '--work', str(out)], out) == []  # nor the run's folder itself
    assert long_run.work_folders(['tool', '--work'], out) == []


def listed(*args):
    proc = subprocess.run([sys.executable, str(long_run.REPO / 'tools' / 'long_run.py'), *args, '--list'], capture_output=True, text=True,
                          timeout=120)
    assert proc.returncode == 0, proc.stderr
    return [line.split()[1] for line in proc.stdout.splitlines()]


def test_a_quick_run_leaves_out_the_long_steps(tmp_path):
    (tmp_path / 'steps.py').write_text("""STEPS = [
    dict(name='mine', group='zz', cmd=['x']),
    dict(name='mine-quick', group='zz', quick=True, cmd=['x']),
    dict(name='mine-opt-in', group='zz', optional=True, cmd=['x']),
]
""")
    steps = ('--steps-file', str(tmp_path / 'steps.py'))
    quick = listed('--quick', *steps)
    assert {'build-cli', 'kill-loop-engine', 'soak', 'server', 'client', 'mine-quick'} <= set(quick)
    assert not {'ci', 'unit', 'progress-check', 'modpack-series', 'mine', 'mine-opt-in'} & set(quick)
    assert set(listed('--quick', 'mine', *steps)) == {*quick, 'mine'}  # named: that one too
    assert set(listed('--quick', 'mine-opt-in', *steps)) == {*quick, 'mine-opt-in'}
    assert not {'server', 'client'} & set(listed('--quick', '--skip', 'server', 'client', *steps))


@pytest.mark.parametrize('of', [1, 2, 3])
def test_the_shares_of_a_quick_run_cover_every_version(of):
    ids = [f't.py::test_restore[fabric-1.{n}]' for n in range(14, 40)] + [f't.py::test_environment_restore[1.{n}]' for n in range(14, 40)]
    ids += [f't.py::test_few[1.{n}]' for n in range(14, 19)] + ['t.py::test_alone']
    shares = [share.chosen(ids, n, of) for n in range(1, of + 1)]
    together = set.union(*shares)
    assert {i for i in ids if 'environment' not in i} <= together
    game_folder = {i for i in together if 'environment' in i}
    assert 13 <= len(game_folder) <= 14  # half of them, and the newest
    for mine in shares:
        assert 't.py::test_alone' in mine and 't.py::test_restore[fabric-1.39]' in mine
        assert len(mine) <= len(ids) / of + 5
    few = [i for mine in shares for i in mine if 'few' in i]
    assert len(few) == len(set(few)) == 5, 'each on one machine'


@pytest.mark.parametrize('rerun', [False, True])
def test_the_rerun_of_what_failed_in_a_quick_run_leaves_none_out(monkeypatch, rerun):
    """--last-failed leaves only this machine's failed tests: they are not shared out again."""
    monkeypatch.setenv('DRAGONBACKUP_TEST_SHARE', '1/3')
    items = [types.SimpleNamespace(nodeid=f'test_a.py::test_x[1.{n}.1]') for n in range(9)]
    config = types.SimpleNamespace(getoption=lambda name, default=None: rerun if name == 'lf' else default,
                                   hook=types.SimpleNamespace(pytest_deselected=lambda items: None))
    share.apply(config, items)
    assert len(items) == (9 if rerun else 3)


def test_a_share_is_checked():
    assert share.parse('2/3') == (2, 3)
    for wrong in ('0/3', '4/3', '1', 'x/y'):
        with pytest.raises(ValueError):
            share.parse(wrong)
