#!/usr/bin/env python3
"""Back up a world across Minecraft updates, as a store that lives through them would.

A copy of WORLD (never WORLD itself) is opened on each version in turn on a vanilla server
(the harness downloads them) and backed up after each, into one store that goes on across
the versions. Each step is also backed up into a fresh store, to compare an incremental
backup after the update with a first backup of the same world. Two ways to update:

- natural: the server opens the world and loads the area around the spawn (as players
  would), so only those chunks are rewritten in the new version's format;
- forced: the server starts with --forceUpgrade, which rewrites every chunk first.

At the end the store is deep-verified and every snapshot restored and compared exactly.
Results: OUT/report.txt and OUT/report.json; a failed server's logs go to OUT/<mode>/failure-logs
(OUT defaults to Sample Worlds/Generated/upgrade-<name>).

    python3 tools/upgrade_series.py WORLD 1.14.1 1.16.5 1.18.2 1.21.11 --name v1141
    python3 tools/upgrade_series.py WORLD 1.12.2 1.13.2 --mode forced

The first version should be the one WORLD was last played in (it is opened there once, as a
baseline step). Versions before 1.13 have no --forceUpgrade; their step is always natural.
"""
from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from compare_worlds import compare  # noqa: E402
from harness.failure_logs import copy_logs  # noqa: E402
from harness.fetch import release  # noqa: E402
from harness.server import TestServer  # noqa: E402
from harness.world import level_data  # noqa: E402
from java_cli import java_command, java_env  # noqa: E402
import sensitive  # noqa: E402
from storeinfo import added_without_diffs, manifest  # noqa: E402

STAT_KEYS = ('added_chunks', 'updated_chunks', 'diff_chunks', 'unchanged_chunks', 'total_chunks',
             'added_chunks_size', 'updated_chunks_size', 'diff_chunks_size',
             'added_files_size', 'updated_files_size', 'diff_files_size')


def cli(*args) -> float:
    start = time.monotonic()
    proc = subprocess.run(java_command() + [str(a) for a in args], env=java_env(), capture_output=True, text=True)
    if proc.returncode != 0:
        raise RuntimeError(f'dragonbackup {" ".join(map(str, args))} failed:\n{proc.stdout}\n{proc.stderr}')
    return time.monotonic() - start


def size(path: Path) -> int:
    return sum(p.stat().st_size for p in sensitive.files(path)) if path.exists() else 0


def open_in(version: str, world: Path, forced: bool, work: Path) -> float:
    """Opens world (in place) on a vanilla server of version and closes it again."""
    minor = release(version)[0]
    forced = forced and minor >= 13
    server = TestServer(work / f'server-{version}', version, loader='vanilla',
                        server_args=['--forceUpgrade'] if forced else [])
    server.prepare()
    if server.world.exists():
        shutil.rmtree(server.world)
    shutil.copytree(world, server.world, ignore=shutil.ignore_patterns('session.lock'))
    start = time.monotonic()
    try:
        server.start(timeout=1200)
        if not forced and minor >= 14:
            data = level_data(server.world)
            x, z = int(data.get('SpawnX', 0)), int(data.get('SpawnZ', 0))
            for x0 in range(-128, 128, 128):   # 256 x 256 blocks: 256 chunks, as /forceload allows
                for z0 in range(-128, 128, 128):
                    server.command(f'forceload add {x + x0} {z + z0} {x + x0 + 127} {z + z0 + 127}')
            server.command('forceload remove all')
        server.command('save-all flush' if minor >= 13 else 'save-all')
    finally:
        server.stop(timeout=1800)
    seconds = time.monotonic() - start
    shutil.rmtree(world)
    shutil.copytree(server.world, world, ignore=shutil.ignore_patterns('session.lock'))
    shutil.rmtree(server.root)
    return seconds


def run(source: Path, versions: list, mode: str, out: Path) -> list:
    forced = mode == 'forced'
    root = out / mode
    if root.exists():
        shutil.rmtree(root)
    store = root / 'store'
    rows = []
    with tempfile.TemporaryDirectory(prefix='dragonbackup-upgrade-') as tmp:
        work = Path(tmp)
        world = work / 'world'
        sensitive.copy_tree(source, world)
        for i, version in enumerate(versions):
            try:
                open_seconds = open_in(version, world, forced and i > 0, work)
            except Exception:
                copy_logs(work, root / 'failure-logs')  # the temporary folder goes with them
                raise
            copy = root / f'{i}-{version}'
            shutil.copytree(world, copy)
            before = size(store)
            seconds = cli('--store', store, '-q', 'backup', copy, '--no-game-folder')
            stats = manifest(store, i).get('stats', {})
            fresh = work / f'fresh-{i}'
            fresh_seconds = cli('--store', fresh, '-q', 'backup', copy, '--no-game-folder')
            row = {'step': i, 'version': version, 'mode': mode, 'open_seconds': round(open_seconds, 1),
                   'world_bytes': size(copy), 'backup_seconds': round(seconds, 2), 'store_growth': size(store) - before,
                   'first_backup_seconds': round(fresh_seconds, 2), 'first_backup_bytes': size(fresh),
                   'added_without_diffs': added_without_diffs(stats), **{k: stats.get(k) for k in STAT_KEYS}}
            shutil.rmtree(fresh)
            rows.append(row)
            print(json.dumps(row), flush=True)
        cli('--store', store, '-q', 'verify', 'all', '--deep')
        for i, version in enumerate(versions):
            restored = work / f'restored-{i}'
            cli('--store', store, '-q', 'restore', str(i), restored)
            problems, _ = compare(root / f'{i}-{version}', restored, exact=True)
            rows[i]['restore_exact'] = not problems
            if problems:
                print(f'step {i}: restore differs: {problems[:5]}', flush=True)
            shutil.rmtree(restored)
    return rows


def table(rows: list) -> str:
    mb = 1e6
    lines = ['mode    step version  world MB  open s  backup s  stored MB | first backup s  MB | diff/updated/added/unchanged/total chunks  exact']
    for r in rows:
        lines.append(f"{r['mode']:7} {r['step']:4} {r['version']:8} {r['world_bytes'] / mb:8.1f} {r['open_seconds']:7.1f} "
                     f"{r['backup_seconds']:9.2f} {r['store_growth'] / mb:10.2f} | {r['first_backup_seconds']:14.2f} "
                     f"{r['first_backup_bytes'] / mb:4.1f} | {r.get('diff_chunks')}/{r.get('updated_chunks')}/{r.get('added_chunks')}/"
                     f"{r.get('unchanged_chunks')}/{r.get('total_chunks')}  {r.get('restore_exact')}")
    return '\n'.join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('world', type=Path)
    parser.add_argument('versions', nargs='+')
    parser.add_argument('--mode', choices=('natural', 'forced', 'both'), default='both')
    parser.add_argument('--name', default='series')
    parser.add_argument('--out', type=Path)
    args = parser.parse_args()
    out = args.out or REPO / 'Sample Worlds' / 'Generated' / f'upgrade-{args.name}'
    out.mkdir(parents=True, exist_ok=True)
    rows = []
    for mode in (('natural', 'forced') if args.mode == 'both' else (args.mode,)):
        rows += run(args.world.resolve(), args.versions, mode, out)
    (out / 'report.json').write_text(json.dumps(rows, indent=1))
    (out / 'report.txt').write_text(table(rows) + '\n')
    print(table(rows))
    if not all(r.get('restore_exact') for r in rows):
        sys.exit(1)


if __name__ == '__main__':
    main()
