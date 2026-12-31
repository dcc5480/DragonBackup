#!/usr/bin/env python3
"""Mod jars over a pack's consecutive releases, through the engine alone (store format 13):
each release's mods/ folder backed up in turn into one store, with times and sizes; the first
and last releases restored as backed up; the store recompressed (recompress-jars, as the mods
run it after backups); then deep-verified and every release restored and compared byte for byte.

    python3 tools/jar_series.py                    # the most popular pack with 8 releases to use
    python3 tools/jar_series.py --versions 4 --heap 512m
    python3 tools/jar_series.py --pack 123456      # a pack by its CurseForge id

Nothing from a pack is run: its server packs are downloaded from CurseForge (the key as for
modpack_series.py), only their mods/*.jar files are taken out, and the engine reads them as
files. So it needs no sandbox and runs the same on every platform, which is its point: the
jar engine, its exact rebuilds (the ported deflate) and its memory bounds on each OS.

Releases are the newest N with a server pack for the pack's newest Minecraft version. Each
download is deleted once its jars are backed up (--cache DIR keeps them there, a folder per
file id, and reuses them). The pack is recorded in OUT/pack.json. The eight releases of a large pack take about 10 GB of downloads, 1.2 GB of store
and 15 minutes; the engine's heap is --heap (default 1 GB, as in the mod).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import sqlite3
import subprocess
import sys
import time
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
import modpack_series as packs  # noqa: E402
from java_cli import java_command, java_env  # noqa: E402


def releases(files: list) -> list:
    usable = [f for f in files if f.get('serverPackFileId') and f.get('releaseType') in (1, 2) and packs.minecraft_of(f)]
    usable.sort(key=lambda f: f['fileDate'])
    if not usable:
        return []
    newest = packs.minecraft_of(usable[-1])
    return [f for f in usable if packs.minecraft_of(f) == newest]


def choose(args) -> tuple:
    if args.pack:
        return args.pack, releases(packs.files_of(args.pack))[-args.versions:]
    for pack in packs.search(args.top, None, None):
        found = releases(packs.files_of(pack['id']))
        if len(found) >= args.versions:
            return pack['id'], found[-args.versions:]
    raise SystemExit(f'none of the {args.top} most popular packs has {args.versions} releases with server packs')


def take_jars(archive: Path, mods: Path) -> int:
    """The archive's mods/*.jar files, flat in mods (names that lead elsewhere are refused)."""
    n = 0
    with zipfile.ZipFile(archive) as z:
        for info in z.infolist():
            name = info.filename.replace('\\', '/')
            parts = name.split('/')
            if info.is_dir() or '__MACOSX' in parts or len(parts) < 2 or parts[-2] != 'mods' or not name.endswith('.jar'):
                continue
            leaf = parts[-1]
            if not leaf or leaf in ('.', '..'):
                continue
            with z.open(info) as src, open(mods / leaf, 'wb') as out:
                shutil.copyfileobj(src, out, 1 << 20)
            n += 1
    return n


def hashes(root: Path) -> dict:
    out = {}
    for p in sorted(root.rglob('*')):
        if p.is_file():
            h = hashlib.sha256()
            with open(p, 'rb') as f:
                for block in iter(lambda: f.read(1 << 20), b''):
                    h.update(block)
            out[p.relative_to(root).as_posix()] = h.hexdigest()
    return out


def store_size(store: Path) -> int:
    return sum(p.stat().st_size for p in store.glob('store.db*'))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--pack', type=int, help='a pack by its CurseForge id (default: the most popular that has enough releases)')
    parser.add_argument('--top', type=int, default=20, help='how many of the most popular packs to look through')
    parser.add_argument('--versions', type=int, default=8)
    parser.add_argument('--heap', default='1024m', help="the engine's heap (default 1024m)")
    parser.add_argument('--threads', default='2')
    parser.add_argument('--cache', type=Path, help='keep downloads here and reuse them')
    parser.add_argument('--out', type=Path, default=REPO / 'tmp' / 'jar-series' / time.strftime('%Y%m%d-%H%M%S'))
    args = parser.parse_args()

    out = args.out.resolve()
    if out.exists():
        packs.remove(out)
    world, store = out / 'world', out / 'store'
    mods = world / 'mods'
    mods.mkdir(parents=True)
    (world / 'level.dat').write_bytes(b'placeholder')
    pack_id, chosen = choose(args)
    (out / 'pack.json').write_text(json.dumps({'pack': pack_id, 'versions': [f['displayName'] for f in chosen]}, indent=1))
    print(f'{len(chosen)} releases of one pack (named in {out / "pack.json"})', flush=True)
    if len(chosen) < 2:
        raise SystemExit('fewer than two releases to use')

    cmd = java_command(['-Xmx' + args.heap])

    def engine(*a):
        return subprocess.run(cmd + [str(x) for x in a], env=java_env(), capture_output=True, text=True)

    failures, expected, last, rows = [], [], 0, []
    downloads = (args.cache.resolve() if args.cache else out / 'downloads')
    for i, f in enumerate(chosen):
        server_pack = packs.api(f'/mods/{pack_id}/files/{f["serverPackFileId"]}')
        t = time.time()
        archive = packs.download(pack_id, server_pack, downloads / str(server_pack['id']))
        fetch_s = time.time() - t
        for old in mods.iterdir():
            old.unlink()
        jars = take_jars(archive, mods)
        if not args.cache:
            archive.unlink()
        t = time.time()
        p = engine('--store', store, 'backup', world, '--no-game-folder', '--threads', args.threads)
        backup_s = time.time() - t
        if p.returncode:
            failures.append(f'backup {i} failed')
            print(p.stdout[-800:], p.stderr[-1600:], flush=True)
            break
        size = store_size(store)
        row = {'version': i, 'jars': jars, 'download_s': round(fetch_s), 'backup_s': round(backup_s, 1),
               'store_mb': round(size / 1048576, 1), 'added_mb': round((size - last) / 1048576, 1)}
        rows.append(row)
        print(json.dumps(row), flush=True)
        last = size
        expected.append(hashes(world))

    def restore(i, label):
        target = out / f'restored-{i}'
        t = time.time()
        p = engine('--store', store, 'restore', i, target)
        got = hashes(target) if p.returncode == 0 else {}
        exact = got == expected[i]
        print(json.dumps({label: i, 'ok': p.returncode == 0, 'exact': exact, 'files': len(got),
                          'restore_s': round(time.time() - t, 1)}), flush=True)
        if not exact:
            failures.append(f'{label} {i} ' + ('failed' if p.returncode else 'differs'))
            if p.returncode:
                print(p.stderr[-800:], flush=True)
        packs.remove(target)

    def sizes(label):
        with sqlite3.connect(f'file:{store / "store.db"}?mode=ro', uri=True) as c:
            groups, meta, data = c.execute('select count(*), sum(length(meta)), sum(length(data)) from jar_groups').fetchone()
            whole = c.execute("select count(*) from files where encoding != 3 and path like '%.jar'").fetchone()[0]
        print(json.dumps({label: groups, 'meta_mb': round((meta or 0) / 1048576, 1), 'data_mb': round((data or 0) / 1048576, 1),
                          'store_mb': round(store_size(store) / 1048576, 1), 'jar_rows_stored_whole': whole}), flush=True)

    if not failures:
        # Entries the store had no older version of are kept as in the jar: restores copy them.
        sizes('groups_kept')
        for i in sorted({0, len(expected) - 1}):
            restore(i, 'restore_kept')
        # Then stored decompressed, as the mods do after a backup in the background.
        t = time.time()
        p = engine('--store', store, 'recompress-jars', '--json')
        print('recompress-jars', round(time.time() - t, 1), 's:', p.stdout.strip()[-400:], flush=True)
        if p.returncode:
            failures.append('recompress-jars failed')
            print(p.stderr[-800:], flush=True)
        sizes('groups_recompressed')
        t = time.time()
        p = engine('--store', store, 'verify', 'all', '--deep')
        print(json.dumps({'verify_ok': p.returncode == 0, 'verify_s': round(time.time() - t, 1)}), flush=True)
        if p.returncode:
            failures.append('deep verify failed')
            print(p.stdout[-1500:], p.stderr[-800:], flush=True)
        for i in range(len(expected)):
            restore(i, 'restore')

    first = rows[0]['added_mb'] if rows else 0
    print(f'stored: first release {first} MB, updates {round(sum(r["added_mb"] for r in rows[1:]), 1)} MB; '
          + ('all exact' if not failures else 'FAILED: ' + '; '.join(failures)), flush=True)
    packs.remove(world)
    packs.remove(store)
    if not args.cache:
        packs.remove(downloads)
    sys.exit(1 if failures else 0)


if __name__ == '__main__':
    main()
