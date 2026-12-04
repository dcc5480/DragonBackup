"""Lean caches (tools/harness/lean.py): cached games, servers and loaders go oldest first
while too little is free, the shared libraries and assets after them, then the mod projects'
Gradle outputs (never core's), Gradle's Minecraft caches last; JDKs stay, and so does an entry changed in the last minutes."""
import os
import time

import pytest
from harness import lean

MB = 1 << 20


def entry(path, megabytes, age_days):
    path.mkdir(parents=True, exist_ok=True)
    (path / 'data.bin').write_bytes(b'\0' * (megabytes * MB))
    t = time.time() - age_days * 86400
    os.utime(path / 'data.bin', (t, t))
    os.utime(path, (t, t))
    return path


@pytest.fixture(autouse=True)
def fake_caches(tmp_path, monkeypatch):
    """Every test's caches in tmp_path: the real ones are never candidates."""
    monkeypatch.setattr(lean, 'CACHE', tmp_path / 'cache')
    monkeypatch.setattr(lean, 'gradle_caches', lambda: tmp_path / 'gradle' / 'caches')
    monkeypatch.setattr(lean, 'REPO', tmp_path / 'repo')  # nor the checkout's own builds


def test_entries_go_oldest_first_until_there_is_room(tmp_path, monkeypatch):
    cache, gradle = tmp_path / 'cache', tmp_path / 'gradle' / 'caches'
    old_client = entry(cache / 'portablemc' / 'versions' / '1.12.2', 3, 30)
    old_server = entry(cache / 'forge' / '1.12.2-14.23.5.2838', 2, 20)
    newer_client = entry(cache / 'portablemc' / 'versions' / '1.21.11', 3, 2)
    in_use = entry(cache / 'fabric-servers' / '1.21.11-0.18.1', 1, 0)
    libraries = entry(cache / 'portablemc' / 'libraries', 4, 40)
    jdk = entry(cache / 'jdks' / 'temurin-21-aarch64', 5, 50)
    loom = entry(gradle / 'fabric-loom', 6, 60)
    # A disk with 1 MB free beside what the cache holds: removing an entry frees its size.
    total = sum(lean.size(p) for p in (old_client, old_server, newer_client, in_use, libraries, jdk, loom))
    monkeypatch.setattr(lean, 'free', lambda path=None: MB + total - sum(lean.size(p) for p in tmp_path.rglob('data.bin')))

    assert lean.make_room(8 * MB, log=lambda line: None) == 8 * MB
    # 5 MB needed beyond the 1 MB free: the two oldest per-version entries (3 + 2 MB) and then
    # the next oldest (the newer client) for the last MB, but not the one changed just now.
    assert not old_client.exists() and not old_server.exists() and not newer_client.exists()
    assert in_use.exists() and jdk.exists() and libraries.exists() and loom.exists()

    lean.make_room(18 * MB, log=lambda line: None)  # then the shared ones, Gradle's last
    assert not libraries.exists() and not loom.exists()
    assert in_use.exists() and jdk.exists()
    assert not list(cache.rglob('.lean-trash-*'))


def test_nothing_goes_unless_lean_or_asked(tmp_path, monkeypatch):
    cache = tmp_path / 'cache'
    client = entry(cache / 'portablemc' / 'versions' / '1.12.2', 1, 30)
    loom = entry(tmp_path / 'gradle' / 'caches' / 'fabric-loom', 1, 30)
    monkeypatch.setattr(lean, 'free', lambda path=None: 0)
    monkeypatch.delenv('DRAGONBACKUP_LEAN_CACHE', raising=False)
    assert lean.make_room() == 0 and client.exists()
    monkeypatch.setenv('DRAGONBACKUP_LEAN_CACHE', '1')
    lean.make_room(log=lambda line: None)
    assert not client.exists() and not loom.exists()
    assert all(str(p).startswith(str(tmp_path)) for p in lean.candidates()) or not lean.candidates()


def test_a_game_tests_folder_goes_once_it_is_over(tmp_path, monkeypatch):
    class Item:
        def __init__(self, folder):
            folder.mkdir()
            (folder / 'world.dat').write_bytes(b'x')
            self.funcargs = {'tmp_path': folder}
    monkeypatch.delenv('DRAGONBACKUP_LEAN_CACHE', raising=False)
    passed, failed = Item(tmp_path / 'passed'), Item(tmp_path / 'failed')
    lean.drop_test_folder(passed, failed=False)
    lean.drop_test_folder(failed, failed=True)
    assert not (tmp_path / 'passed').exists() and (tmp_path / 'failed').exists()  # kept to look into
    monkeypatch.setenv('DRAGONBACKUP_LEAN_CACHE', '1')
    lean.drop_test_folder(failed, failed=True)  # its logs are in failure-logs
    assert not (tmp_path / 'failed').exists()
    lean.drop_test_folder(type('NoFolder', (), {'funcargs': {}})(), failed=False)


def test_mod_projects_gradle_outputs_go_before_gradles_caches_but_never_cores(tmp_path):
    repo, gradle = tmp_path / 'repo', tmp_path / 'gradle' / 'caches'
    for project in ('core', 'fabric-mod', 'test-mods/autopilot-fabric'):
        (repo / project).mkdir(parents=True)
        (repo / project / 'gradlew').write_text('')
    core_build = entry(repo / 'core' / 'build', 1, 9)
    fabric_build = entry(repo / 'fabric-mod' / 'build', 1, 3)
    loom = entry(repo / 'fabric-mod' / '.gradle', 1, 2)
    autopilot = entry(repo / 'test-mods' / 'autopilot-fabric' / 'build', 1, 1)
    loom_cache = entry(gradle / 'fabric-loom', 1, 5)
    game = entry(tmp_path / 'cache' / 'servers' / '1.21.11', 1, 1)
    assert lean.candidates() == [game, fabric_build, loom, autopilot, loom_cache]
    assert core_build.exists()
