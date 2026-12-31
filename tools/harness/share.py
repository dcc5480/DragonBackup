"""Leaves some in-game tests to other machines or to a full run (long_run.py --quick), when
DRAGONBACKUP_TEST_SHARE is "N/M" (this machine takes share N of M).

A test that runs on several versions or loaders is dealt out: each machine takes every M-th of
its variants, so that together the machines run all of them. Game folder restores on every
version are dealt out over twice as many shares, so half of them run: how such a restore works
hardly depends on the version, and the world restore, which does depend on it, runs on each. The
newest Minecraft version and tests without variants run on every machine.
"""
import os
import re

HALVED = ('test_environment_restore', 'test_environment_restore_on_dedicated_server')
MANY = 20  # a test with this many variants runs on every version of its loaders


def parse(text: str) -> tuple:
    m = re.fullmatch(r'\s*(\d+)\s*/\s*(\d+)\s*', text)
    if not m or not 1 <= int(m.group(1)) <= int(m.group(2)):
        raise ValueError(f'a share is N/M with N from 1 to M, such as 1/3 (not {text!r})')
    return int(m.group(1)), int(m.group(2))


def chosen(ids: list, share: int, of: int) -> set:
    """The test ids ("file.py::test_x[variant]") share takes."""
    groups = {}
    for i in ids:
        groups.setdefault(i.split('[', 1)[0], []).append(i)
    out = set()
    for test, variants in groups.items():
        if len(variants) == 1:
            out.update(variants)
            continue
        many = len(variants) >= MANY
        halved = many and test.rsplit('::', 1)[-1] in HALVED
        shares = of * 2 if halved else of
        # One on, so that a machine restores the game folder on other versions than the world.
        offset = share if halved else share - 1
        out.update(v for n, v in enumerate(variants) if n % shares == offset)
        if many:
            newest = max(versions(v) for v in variants)
            out.update(v for v in variants if versions(v) == newest)
    return out


def versions(test_id: str) -> tuple:
    """The Minecraft version in a test's variant ("[forge-1.21.1]"), as numbers."""
    found = re.findall(r'\d+(?:\.\d+)+', test_id.split('[', 1)[1])
    return tuple(int(p) for p in found[0].split('.')) if found else ()


def apply(config, items: list) -> None:
    """pytest_collection_modifyitems: deselects what is not this machine's."""
    text = os.environ.get('DRAGONBACKUP_TEST_SHARE')
    if not text or config.getoption('lf', False):  # a rerun of what failed: this machine's already
        return
    keep = chosen([i.nodeid for i in items], *parse(text))
    left = [i for i in items if i.nodeid not in keep]
    if left:
        config.hook.pytest_deselected(items=left)
        items[:] = [i for i in items if i.nodeid in keep]
