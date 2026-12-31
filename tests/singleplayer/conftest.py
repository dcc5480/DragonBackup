import os
import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / 'tools'))


def pytest_runtest_setup(item):
    """Lean caches (long_run.py --lean): room made before each test, while no game runs. Before
    macOS 11, a client that needs Java 25 is skipped (fetch.old_macos_limit)."""
    from harness import fetch, lean
    mc_version = getattr(getattr(item, 'callspec', None), 'params', {}).get('mc_version')
    if mc_version and (why := fetch.old_macos_limit(mc_version)):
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
    if os.environ.get('DRAGONBACKUP_CLIENT_TESTS'):
        check_portablemc()
        return
    skip = pytest.mark.skip(reason='set DRAGONBACKUP_CLIENT_TESTS=1 to run singleplayer client tests (opens a game window)')
    for item in items:
        item.add_marker(skip)


def check_portablemc():
    """Stops the run at once when portablemc is missing or 5.x (the harness needs 4.4), instead
    of every client failing to start."""
    from importlib import metadata
    try:
        version = metadata.version('portablemc')
    except metadata.PackageNotFoundError:
        version = None
    if version is None or int(version.split('.')[0]) != 4:
        found = f'portablemc {version} is installed' if version else 'portablemc is not installed'
        pytest.exit(f'{found}; the client tests need 4.4: python -m pip install "portablemc>=4.4,<5"', returncode=4)
