import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / 'tools'))

from java_cli import cli  # noqa: E402,F401  (the tests run Dragon Backup's CLI through this)
import java_cli  # noqa: E402

# The rolling read re-reads a share of the unchanged files at every backup; tests counting the
# files not read again turn it off, and those of the rolling read pass their own number.
java_cli.DEFAULT_JVM_ARGS.append('-Ddragonbackup.rereadEvery=0')
from storeinfo import manifest, payload, unhold  # noqa: E402,F401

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

