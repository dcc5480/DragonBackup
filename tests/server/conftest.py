import os
import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / 'tools'))


def pytest_runtest_setup(item):
    """Lean caches (long_run.py --lean): room made before each test, while no game runs. Before
    macOS 11, a test that loads Java 25's AWT is skipped (fetch.old_macos_limit): a Forge or
    NeoForge mod build (NeoForm's source transformer) or a Paper or Purpur server needing it."""
    from harness import fetch, lean
    params = getattr(getattr(item, 'callspec', None), 'params', {})
    mc_version, loader = params.get('mc_version'), str(params.get('loader', ''))
    what = ('Paper' if loader in ('paper', 'purpur') else 'its Forge or NeoForge mod build'
            if 'forge' in loader or 'forge' in item.path.name else None)
    if mc_version and what and (why := fetch.old_macos_limit(mc_version, what)):
        pytest.skip(why)
    lean.make_room()


@pytest.hookimpl(hookwrapper=True)
def pytest_runtest_makereport(item, call):
    report = (yield).get_result()
    if report.failed:
        from harness import failure_logs
        failure_logs.keep(item, report)
        item.dragonbackup_failed = True
    if report.when == 'teardown':  # its games stopped: its folder can go (lean.drop_test_folder)
        from harness import lean
        lean.drop_test_folder(item, getattr(item, 'dragonbackup_failed', False))


def pytest_collection_modifyitems(config, items):
    from harness import share
    share.apply(config, items)  # long_run.py --quick
    if os.environ.get('DRAGONBACKUP_SERVER_TESTS'):
        return
    skip = pytest.mark.skip(reason='set DRAGONBACKUP_SERVER_TESTS=1 to run headless server tests')
    for item in items:
        item.add_marker(skip)
