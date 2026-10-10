import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / 'tools'))

from java_cli import cli  # noqa: E402,F401  (the tests run Dragon Backup's CLI through this)
from storeinfo import manifest, payload  # noqa: E402,F401

CORPUS = REPO / 'tests' / 'fixtures' / 'corpus'


def corpus_versions():
    return sorted(p.name for p in CORPUS.iterdir() if p.is_dir())


def corpus_chunks():
    return sorted(CORPUS.glob('*/chunks/*.bin'))


def corpus_pairs():
    return sorted((a, a.with_name(a.name.replace('.a.bin', '.b.bin'))) for a in CORPUS.glob('*/pairs/*.a.bin'))


def corpus_files():
    return sorted(CORPUS.glob('*/files/*'))


def ids(paths):
    return [str(p[0] if isinstance(p, tuple) else p).split('corpus/')[-1] for p in paths]


@pytest.fixture
def corpus_dir():
    return CORPUS

