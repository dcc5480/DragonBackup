"""tools/long_run.py keeps free space on the disks its steps write to: a step that would not fit
is skipped, and one that brings free space below what is kept is stopped."""
import os
import subprocess
import sys
import time

import long_run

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
