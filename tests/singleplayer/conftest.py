import os
import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / 'src'))
sys.path.insert(0, str(REPO / 'tools'))


def pytest_collection_modifyitems(config, items):
    if os.environ.get('DRAGONBACKUP_CLIENT_TESTS'):
        return
    skip = pytest.mark.skip(reason='set DRAGONBACKUP_CLIENT_TESTS=1 to run singleplayer client tests (opens a game window)')
    for item in items:
        item.add_marker(skip)
