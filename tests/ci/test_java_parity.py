"""The Java engine must write exactly what the Python engine writes, and each must restore
the other's stores exactly.

Uses the corpus worlds of test_end_to_end (chunk pairs and 8-snapshot series). Skipped
unless the Java CLI is built (cd core && ./gradlew cliJar); CI builds it first.
"""
import shutil

import pytest
from conftest import CORPUS, corpus_versions

from compare_worlds import compare
from java_parity import CLI_JAR, compare_stores, java_cli, py_cli
from test_end_to_end import series_versions, write_series_world, write_world

pytestmark = pytest.mark.skipif(not CLI_JAR.exists(), reason='Java CLI not built (cd core && ./gradlew cliJar)')


def back_up_both(tmp_path, snapshots):
    """Backs up each world builder's output with both engines; returns the two stores."""
    stores = {'python': tmp_path / 'store-python', 'java': tmp_path / 'store-java'}
    world = tmp_path / 'world'
    for build in snapshots:
        shutil.rmtree(world, ignore_errors=True)
        build(world)
        py_cli(stores['python'], 'backup', str(world), '--no-environment')
        java_cli(stores['java'], 'backup', str(world), '--no-environment', threads=2)
    return stores


def check(tmp_path, stores, expected_last):
    problems = compare_stores(stores['python'], stores['java'], range(len(expected_last)))
    assert not problems, problems[:10]
    last = len(expected_last) - 1
    for reader, store in (('python', stores['java']), ('java', stores['python'])):
        out = tmp_path / f'restored-by-{reader}'
        (py_cli if reader == 'python' else java_cli)(store, 'restore', str(last), str(out))
        expected = tmp_path / 'expected'
        shutil.rmtree(expected, ignore_errors=True)
        expected_last[last](expected)
        diffs, summary = compare(expected, out)
        assert not diffs, f'{reader} restoring the other engine\'s store: {summary}: {diffs[:5]}'
        (py_cli if reader == 'python' else java_cli)(store, 'verify', 'all', '--deep')


@pytest.mark.parametrize('version', corpus_versions())
def test_engines_match_on_chunk_pairs(tmp_path, version):
    builders = [lambda root, side=side: write_world(root, version, side) for side in 'ab']
    stores = back_up_both(tmp_path, builders)
    check(tmp_path, stores, builders)


@pytest.mark.parametrize('version', series_versions())
def test_engines_match_on_series(tmp_path, version):
    count = len({p.name.rsplit('.', 2)[-2] for p in (CORPUS / version / 'series').glob('*.bin')})
    builders = [lambda root, i=i: write_series_world(root, version, i) for i in range(count)]
    stores = back_up_both(tmp_path, builders)
    check(tmp_path, stores, builders)
