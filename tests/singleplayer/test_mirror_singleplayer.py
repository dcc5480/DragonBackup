"""Mirrors in game (mirrorFolders): after each backup in singleplayer, a mirror of the world
store and of the environment store in each folder is brought up to date in the background, a
restore in game changes nothing there, and the mirrors verify and restore exactly as the
stores do. A mirror folder that cannot be written is a warning in chat, and the backup still
succeeds.

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_mirror_singleplayer.py -v -s

DRAGONBACKUP_MIRROR_FOLDERS (os.pathsep between them; empty folders, on a network share or in
a synced folder, say) adds those to the local one; what the test writes there is removed after.
"""
import os
import shutil
import sqlite3
import tempfile
import time
from pathlib import Path

import pytest

from harness.client import TestClient, built_autopilot_jar, install_world
from harness.server import TestServer, built_fabric_mod_jar, fabric_api_jar_for
from harness.world import block_at
from files_doc import assert_documented
from java_cli import cli
from test_fabric_singleplayer import chat_after, fresh_world

EXTRA = [Path(f) for f in os.environ.get('DRAGONBACKUP_MIRROR_FOLDERS', '').split(os.pathsep) if f]
MC_VERSION = '1.21.11'
WORLD = 'MirrorTest'
X, Y, Z = 3, 100, 3


def mods():
    return [built_fabric_mod_jar(MC_VERSION), fabric_api_jar_for(MC_VERSION), built_autopilot_jar(MC_VERSION)]


def backup(client, timeout=1800):
    mark = client.command('dragonbackup start')
    result = client.wait_log(r'Backup (succeeded|failed)|Backup task failed', timeout=timeout, start=mark)
    assert 'succeeded' in result, result
    return mark


def bytes_tree(root):
    return {p.relative_to(root).as_posix(): p.read_bytes() for p in sorted(root.rglob('*')) if p.is_file()}


def restored(store, version, tmp_path):
    out = Path(tempfile.mkdtemp(dir=tmp_path)) / 'out'
    confirm = ['--confirm'] if '_environments' in store.parts else []  # an environment restore asks first
    proc = cli('--store', str(store), 'restore', str(version), str(out), *confirm)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return bytes_tree(out)


def wait_for_mirrors(stores_folder, mirrors_folder, failed, timeout=900):
    """Until every store's mirror lists the same snapshots (the syncs run after the backups);
    failed() says whether a sync reported a problem (then at once)."""
    deadline = time.monotonic() + timeout
    while True:
        problems = failed()
        assert not problems, problems
        stores = main_stores(stores_folder)
        pairs = [(s, mirrors_folder_for(s, stores_folder, mirrors_folder)) for s in stores]
        if pairs and all(m is not None and listing(m) == listing(s) for s, m in pairs):
            return
        if time.monotonic() > deadline:
            raise AssertionError(f'the mirrors in {mirrors_folder} did not catch up in {timeout} s')
        time.sleep(3)


def mirrors_folder_for(store, stores_folder, mirrors_folder):
    rel = store.relative_to(stores_folder).as_posix()
    return next((m for m in main_stores(mirrors_folder) if m.as_posix().endswith(rel)), None) if mirrors_folder.exists() else None


def listing(store):
    proc = cli('--store', str(store), 'list')
    return proc.stdout if proc.returncode == 0 else None


def main_stores(folder):
    """The stores in folder, not their private sections (private/store)."""
    return sorted(p.parent for p in folder.rglob('store.db') if 'private' not in p.relative_to(folder).parts)


def mirror_of(store):
    conn = sqlite3.connect(f'file:{store / "store.db"}?mode=ro', uri=True)
    try:
        row = conn.execute("SELECT value FROM store_meta WHERE key = 'mirror_of'").fetchone()
        return row[0] if row else None
    finally:
        conn.close()


@pytest.mark.parametrize('where', ['local'] + [str(f) for f in EXTRA], ids=['local'] + [f.parent.name.split('-')[0] for f in EXTRA])
def test_backups_in_game_keep_the_mirrors_up_to_date(tmp_path, where):
    root = tmp_path / 'game'
    folder = (tmp_path / 'mirrors') if where == 'local' else Path(where).resolve() / 'mirror-test'
    assert not folder.exists(), f'{folder} is left from another run'
    config = TestServer.engine_config(mirrorFolders=[str(folder)])
    client = TestClient(root, MC_VERSION, mods(), dragonbackup_config=config)
    try:
        client.prepare()
        install_world(fresh_world(tmp_path, MC_VERSION), client.saves, WORLD, cheats=True)
        world = client.saves / WORLD
        client.start()
        try:
            client.open_world(WORLD)
            client.command('forceload add 0 0')
            client.command(f'setblock {X} {Y} {Z} minecraft:gold_block')
            time.sleep(1)
            first = backup(client)
            client.command(f'setblock {X} {Y} {Z} minecraft:diamond_block')
            time.sleep(1)
            backup(client)
            client.command('dragonbackup note 0 before the diamond')  # a manifest rewritten: copied at the next sync
            client.command('dragonbackup restore 0')
            mark = client.command('dragonbackup restore confirm')
            client.wait_log(r'\[Autopilot\] event left', timeout=1800, start=mark)
            client.wait_log(r'Deferred restore swap completed', timeout=600, start=mark)
            client.wait_log(r'\[Autopilot\] event joined', timeout=600, start=mark)
            assert block_at(world, X, Y, Z) == 'minecraft:gold_block', 'restore did not swap in snapshot 0'
            client.command(f'setblock {X} {Y} {Z} minecraft:emerald_block')
            time.sleep(1)
            backup(client)
            wait_for_mirrors(root / 'dragon_backups', folder, lambda: chat_after(client, first, r'not updated'))
            assert not chat_after(client, first, r'not updated'), 'a mirror was not updated'
            client.leave_world()
        finally:
            client.quit()
        stores = main_stores(root / 'dragon_backups')
        mirrors = main_stores(folder)
        assert len(stores) == 2 and len(mirrors) == 2, (stores, mirrors)  # the world's and the environment's
        for store in stores:
            rel = store.relative_to(root / 'dragon_backups')
            mirror = mirrors_folder_for(store, root / 'dragon_backups', folder)
            assert mirror_of(mirror), f'{mirror} is not marked a mirror'
            proc = cli('--store', str(mirror), 'verify', 'all', '--deep')
            assert proc.returncode == 0, proc.stdout + proc.stderr
            for version in range(3):
                assert restored(mirror, version, tmp_path) == restored(store, version, tmp_path), (mirror, version)
            assert (cli('--store', str(mirror), 'list').stdout == cli('--store', str(store), 'list').stdout), mirror
        print(f'{where}: {len(mirrors)} mirrors verified and restored exactly')
        # Outside the game folder: a folder for this game folder, laid out as files.md says.
        packs = list(folder.iterdir())
        assert len(packs) == 1, packs
        assert_documented(client.root, 'singleplayer', worlds=[world], mirror_root=packs[0])
    finally:
        shutil.rmtree(root, ignore_errors=True)
        if where != 'local':
            shutil.rmtree(folder, ignore_errors=True)


def test_a_mirror_folder_that_cannot_be_written_is_a_warning(tmp_path):
    root = tmp_path / 'game'
    blocked = tmp_path / 'not-a-folder'
    blocked.write_text('a file where the mirror folder would be')
    config = TestServer.engine_config(mirrorFolders=[str(blocked / 'mirrors')])
    client = TestClient(root, MC_VERSION, mods(), dragonbackup_config=config)
    try:
        client.prepare()
        install_world(fresh_world(tmp_path, MC_VERSION), client.saves, WORLD, cheats=True)
        client.start()
        try:
            client.open_world(WORLD)
            mark = backup(client)
            client.wait_log(r'Mirror .* not updated|Mirrors not updated', timeout=600, start=mark)
            time.sleep(2)
            assert chat_after(client, mark, r'not updated'), 'no warning about the mirror reached the chat'
            client.leave_world()
        finally:
            client.quit()
        stores = main_stores(root / 'dragon_backups')
        assert stores, 'the backup made no store'
    finally:
        shutil.rmtree(root, ignore_errors=True)
