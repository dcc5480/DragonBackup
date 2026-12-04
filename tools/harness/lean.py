#!/usr/bin/env python3
"""Lean caches, for test machines with little disk space: games, servers and loaders the
tests downloaded are deleted, oldest first, when less than DRAGONBACKUP_LEAN_FREE_GB (6) is
free on the cache's disk, and downloaded again when a test needs them.

On (DRAGONBACKUP_LEAN_CACHE=1, which long_run.py --lean sets), it runs before each in-game
test and between long-run steps, when no game runs. What goes, in this order until there is
room: each Minecraft version's client, server and loader install in the harness's cache
($DRAGONBACKUP_HARNESS_CACHE, default ~/.cache/dragonbackup-harness; JDKs and small API
caches stay), then the clients' shared libraries and assets, then the mod projects' Gradle
outputs (build/ and .gradle/ of each but core, whose build/ holds the CLI the tools run: each
version's decompiled and remapped game, hundreds of MB a project), then Gradle's Minecraft
caches (fabric-loom, forge_gradle, minecraftforge, neoformruntime in $GRADLE_USER_HOME or
~/.gradle). The last two are rebuilt by the next build of a loader's mod, which takes minutes. Everything there counts,
whichever run downloaded it. An entry is renamed away before it is deleted, so one a running
process holds (Windows refuses the rename) is left whole.

    python3 tools/harness/lean.py --list          # what the caches hold, oldest first
    python3 tools/harness/lean.py --free-gb 20    # delete until 20 GB is free (lean or not)
"""
from __future__ import annotations

import argparse
import os
import shutil
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from harness.fetch import CACHE  # noqa: E402

REPO = Path(__file__).resolve().parents[2]

GB = 1 << 30
# Per-version entries: each child of these folders of the harness's cache.
PER_VERSION = ['portablemc/versions', 'servers', 'fabric-servers', 'forge', 'neoforge', 'paper', 'spigot', 'purpur',
               'forge-legacy']
SHARED = ['portablemc/libraries', 'portablemc/assets']
GRADLE_MINECRAFT = ['fabric-loom', 'forge_gradle', 'minecraftforge', 'neoformruntime']
# Not removed if changed this recently: something may be installing it.
RECENT_S = 120


def enabled() -> bool:
    return os.environ.get('DRAGONBACKUP_LEAN_CACHE') == '1'


def target_free() -> float:
    return float(os.environ.get('DRAGONBACKUP_LEAN_FREE_GB', '6')) * GB


def gradle_caches() -> Path:
    return Path(os.environ.get('GRADLE_USER_HOME') or Path.home() / '.gradle') / 'caches'


def project_outputs() -> list:
    """The mod projects' Gradle outputs (build/, .gradle/), oldest first; never core's."""
    projects = [g.parent for g in (*REPO.glob('*/gradlew'), *REPO.glob('test-mods/*/gradlew')) if g.parent.name != 'core']
    return sorted((p / d for p in projects for d in ('build', '.gradle') if (p / d).is_dir()), key=mtime)


def candidates() -> list:
    """Entries that may go, in the order they go: per-version ones oldest first, then the
    shared ones, then the mod projects' Gradle outputs, then Gradle's own caches."""
    def children(folder: Path) -> list:
        try:
            return sorted((p for p in folder.iterdir() if not p.name.startswith('.')), key=mtime)
        except OSError:
            return []
    per_version = sorted((p for f in PER_VERSION for p in children(CACHE / f)), key=mtime)
    shared = [CACHE / f for f in SHARED if (CACHE / f).exists()]
    gradle = [gradle_caches() / f for f in GRADLE_MINECRAFT if (gradle_caches() / f).exists()]
    return per_version + shared + project_outputs() + gradle


def mtime(p: Path) -> float:
    try:
        return p.stat().st_mtime
    except OSError:
        return 0


def size(p: Path) -> int:
    if p.is_file():
        return p.stat().st_size
    total = 0
    for root, _dirs, files in os.walk(p):
        for f in files:
            try:
                total += os.lstat(os.path.join(root, f)).st_size
            except OSError:
                pass
    return total


def free(path: Path = CACHE) -> int:
    while not path.exists() and path.parent != path:
        path = path.parent
    return shutil.disk_usage(path).free


def remove(entry: Path) -> bool:
    """Renames entry aside, then deletes it; False if it could not be renamed (in use)."""
    trash = entry.with_name(f'.lean-trash-{os.getpid()}-{entry.name}')
    try:
        entry.rename(trash)
    except OSError:
        return False
    if trash.is_dir():
        shutil.rmtree(trash, ignore_errors=True)
    else:
        trash.unlink(missing_ok=True)
    return True


def drop_test_folder(item, failed: bool) -> None:
    """A game test's temporary folder once the test is over: its servers, clients, worlds and
    stores (hundreds of MB to a few GB), which pytest otherwise keeps until the session ends,
    so a suite's add up. Deleted if the test passed, and with lean caches whatever happened
    (failure_logs has kept a failed test's logs)."""
    folder = getattr(item, 'funcargs', {}).get('tmp_path')
    if folder is not None and (not failed or enabled()):
        shutil.rmtree(folder, ignore_errors=True)


def make_room(target: float = None, log=print) -> int:
    """Deletes entries until target bytes (default target_free()) are free on the cache's
    disk, or none is left; returns the bytes freed. Only when enabled() unless target is given."""
    if target is None:
        if not enabled():
            return 0
        target = target_free()
    if free() >= target:
        return 0
    freed, removed = 0, []
    now = time.time()
    for entry in candidates():
        if free() >= target:
            break
        if now - mtime(entry) < RECENT_S:
            continue
        bytes_ = size(entry)
        if remove(entry):
            freed += bytes_
            removed.append(entry.name)
    if removed:
        log(f'lean cache: removed {len(removed)} cached entr{"y" if len(removed) == 1 else "ies"} ({freed / GB:.1f} GB; '
            f'{", ".join(removed[:6])}{", ..." if len(removed) > 6 else ""}); {free() / GB:.1f} GB free')
    return freed


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--list', action='store_true', help='what the caches hold, in the order they would go')
    parser.add_argument('--free-gb', type=float, help='delete until this much is free on the cache\'s disk')
    args = parser.parse_args()
    if args.list:
        for entry in candidates():
            print(f'{size(entry) / GB:7.2f} GB  {time.strftime("%Y-%m-%d", time.localtime(mtime(entry)))}  {entry}')
        print(f'{free() / GB:.1f} GB free')
    if args.free_gb is not None:
        make_room(args.free_gb * GB)
        print(f'{free() / GB:.1f} GB free')


if __name__ == '__main__':
    main()
