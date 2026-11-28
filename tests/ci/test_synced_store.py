"""A store in a folder a sync tool keeps in step between two computers (simulated: no sync
tool runs). A sync tool copies each file on its own, at its own time, so the second computer
can see the store's database from one moment and its snapshot files from another; and when
both computers back up into it, it keeps both sides' new files and makes a conflict copy of a
file both changed (the database). The guide advises against a store in a synced folder; these
check that what the second computer then sees never restores a wrong world without saying so.

A database copied without the journal (store.db-wal) it was written with is the database as
it was before that journal's changes, so the mixes below also stand for a copy made while a
backup was writing. (A journal from another moment left beside it is another matter: SQLite
replays any WAL whose own checksums hold, and old pages over a newer database damage it;
future-work.md "Stores in synced folders".)
"""
import shutil

import pytest

from conftest import cli

from compare_worlds import compare
from test_end_to_end import write_world

VERSION = '1.21.11'


def run(store, *args):
    proc = cli('--store', str(store), *args)
    return proc.returncode, proc.stdout + proc.stderr


def worlds(tmp_path):
    a, b, c = tmp_path / 'world-a', tmp_path / 'world-b', tmp_path / 'world-c'
    write_world(a, VERSION, 'a')
    write_world(b, VERSION, 'b')
    write_world(c, VERSION, 'b')  # the other computer's world: b with its own icon and one more file
    (c / 'icon.png').write_bytes(b'\x89PNG' + b'c' * 100)
    (c / 'other-computer.txt').write_text('written on the second computer')
    return a, b, c


def backup(store, world):
    code, out = run(store, 'backup', str(world), '--no-environment')
    assert code == 0, out


def same(world, restored):
    differences, summary = compare(world, restored)
    return not differences


def stores(tmp_path, a, b):
    """The store after a backup of a (before) and after a second one, of b (after)."""
    before, after = tmp_path / 'before', tmp_path / 'after'
    backup(before, a)
    shutil.copytree(before, after)
    backup(after, b)
    return before, after


def mix(tmp_path, name, database_from, files_from):
    """What the second computer sees: the database from one store, every other file from another."""
    view = tmp_path / name
    shutil.copytree(files_from, view)
    for suffix in ('', '-wal', '-shm'):
        (view / f'store.db{suffix}').unlink(missing_ok=True)
        if (database_from / f'store.db{suffix}').exists():
            shutil.copy2(database_from / f'store.db{suffix}', view / f'store.db{suffix}')
    return view


def merge(tmp_path, name, kept, other):
    """Two computers' copies of a store as a sync tool merges them: kept's files, the other's
    new ones beside them, and a conflict copy of each file both changed."""
    merged = tmp_path / name
    shutil.copytree(kept, merged)
    for f in other.rglob('*'):
        if f.is_file():
            target = merged / f.relative_to(other)
            if not target.exists():
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(f, target)
            elif target.read_bytes() != f.read_bytes():
                shutil.copy2(f, target.with_name(f'{target.stem} (conflicted copy){target.suffix}'))
    return merged


def test_snapshot_files_synced_before_the_database_are_refused(tmp_path):
    """The new snapshot's files arrived, its rows in the database not yet: verify names what
    is missing and the restore fails; the earlier snapshot still restores."""
    a, b, _ = worlds(tmp_path)
    before, after = stores(tmp_path, a, b)
    view = mix(tmp_path, 'second-computer', before, after)
    code, out = run(view, 'verify', 'all', '--deep')
    assert code != 0 and 'missing' in out, out
    restored = tmp_path / 'restored-1'
    code, out = run(view, 'restore', '1', str(restored))
    assert code != 0 and 'missing' in out, out
    assert not restored.exists() and (tmp_path / 'restored-1.incomplete').is_dir(), 'the failed restore was not set aside'
    code, out = run(view, 'restore', '0', str(tmp_path / 'restored-0'))
    assert code == 0 and same(a, tmp_path / 'restored-0'), out


def test_a_database_synced_before_the_snapshot_files_lists_only_what_it_can_restore(tmp_path):
    """The database arrived with the new snapshot's rows, its files not yet: the new snapshot
    is not listed (its rows wait like a cut-off backup's), and the others restore."""
    a, b, _ = worlds(tmp_path)
    before, after = stores(tmp_path, a, b)
    view = mix(tmp_path, 'second-computer', after, before)
    code, out = run(view, 'list')
    assert code == 0 and '  1  ' not in out, out
    assert run(view, 'verify', 'all', '--deep')[0] == 0
    code, out = run(view, 'restore', '1', str(tmp_path / 'restored-1'))
    assert code != 0 and 'not found' in out, out
    code, out = run(view, 'restore', '0', str(tmp_path / 'restored-0'))
    assert code == 0 and same(a, tmp_path / 'restored-0'), out


@pytest.mark.xfail(strict=False, reason=(
    'future-work.md "Stores in synced folders", snapshot files from another copy of the store: the two computers\' snapshot 1 files '
    'sit side by side and the one read is chosen by directory order, so with the other computer\'s database '
    'the restore mixes the two worlds (passes only when the order happens to suit both merges)'))
def test_both_computers_backing_up_into_one_synced_store(tmp_path):
    """Both computers back up into their copies of the same store, then the sync tool merges
    them, keeping one computer's database (the other's becomes a conflict copy, which the
    engine ignores); either may be kept. Snapshot 0 restores either way; snapshot 1 must
    restore the world of the computer whose database was kept, or be refused."""
    a, b, c = worlds(tmp_path)
    base = tmp_path / 'base'
    backup(base, a)
    first, second = tmp_path / 'first-computer', tmp_path / 'second-computer'
    shutil.copytree(base, first)
    shutil.copytree(base, second)
    backup(first, b)
    backup(second, c)
    for kept, other, world in ((first, second, b), (second, first, c)):
        merged = merge(tmp_path, f'merged-keeping-{kept.name}', kept, other)
        assert any(merged.glob('store (conflicted copy).db'))
        code, out = run(merged, 'restore', '0', str(tmp_path / f'{merged.name}-0'))
        assert code == 0 and same(a, tmp_path / f'{merged.name}-0'), out
        restored = tmp_path / f'{merged.name}-1'
        code, out = run(merged, 'restore', '1', str(restored))
        assert code != 0 or same(world, restored), f'{merged.name}: snapshot 1 restored a world neither computer had'
