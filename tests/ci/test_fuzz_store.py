"""A short, fixed run of tools/fuzz_store.py: damaged and crafted copies of a small store must
be refused cleanly (no crash, hang, or file written outside the restore), and damage that
verify --deep lets through must not change a restore (but for the changes no checksum covers,
which the tool notes instead). The long runs are in testing.md."""
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]


def test_damaged_and_crafted_stores_are_refused_cleanly(tmp_path):
    proc = subprocess.run([sys.executable, str(REPO / 'tools' / 'fuzz_store.py'), '--cases', '40', '--seed', '20261119',
                           '--workers', '2', '--timeout', '120', '--out', str(tmp_path)],
                          capture_output=True, text=True, timeout=1200)
    assert proc.returncode == 0, proc.stdout[-4000:] + proc.stderr[-4000:]
