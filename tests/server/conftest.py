import os
import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / 'tools'))


@pytest.hookimpl(hookwrapper=True)
def pytest_runtest_makereport(item, call):
    report = (yield).get_result()
    if report.failed:
        from harness import failure_logs
        failure_logs.keep(item, report)


def pytest_collection_modifyitems(config, items):
    if os.environ.get('DRAGONBACKUP_SERVER_TESTS'):
        return
    skip = pytest.mark.skip(reason='set DRAGONBACKUP_SERVER_TESTS=1 to run headless server tests')
    for item in items:
        item.add_marker(skip)
