#!/usr/bin/env python3
"""Modpacks updated in a store's life: popular CurseForge packs, each run as a server with the
mod at an older version, backed up, moved to a newer version of the pack (mods added, removed
and updated, configs rewritten; Forge 1.7.10-1.12 remaps block and item ids, which rewrites
chunks), and backed up again. Both stores (world and game folder) are deep-verified and each
world snapshot restored and compared exactly with the temp copy that backup read (cloned as
the mod finishes it, saving still paused or just resumed: the frozen world a plain copy would be;
the files it left out as unchanged since the last backup taken from the world that one read).

    python3 tools/modpack_series.py --top 10                     # the 10 most popular packs
    python3 tools/modpack_series.py --top 50 --sample 5 --seed 1 # 5 of the top 50, at random
    python3 tools/modpack_series.py --top 20 --loader neoforge --minecraft 1.21.1
    python3 tools/modpack_series.py --pack 123456                # a pack by its CurseForge id
    python3 tools/modpack_series.py --top 20 --list              # which packs and versions, no download

Packs come from CurseForge's API (the key: CURSEFORGE_API_KEY, or CURSEFORGE_ORGANIZATION_KEY in
tmp/.env), only those whose versions have a server pack (the files the pack's authors made
for servers); the loader version comes from the pack's manifest, the server is installed by
the test harness, and the mod built for that loader and Minecraft version is added. Nothing
from a pack is run but its mods and their configs, in the server the harness starts. A pack
whose two versions differ in Minecraft version, for which no mod jar exists, or whose author
allows no downloads through the API, is skipped, saying why.

Downloads, servers and stores go under OUT (default tmp/modpacks/<time>), removed after each
pack unless --keep; results in OUT/report.json and OUT/report.txt (they name the packs). Large packs take 5 to 30 minutes each and up to about 6 GB while they
run (a 2 GB server, the two versions unpacked, and the stores).

A pack's mods are other people's code. On macOS each server runs in a sandbox (--no-sandbox: not):
no outgoing connections but to localhost, nothing written outside its pack's folder and the
temporary folder, nothing read from other users' or home folders or other volumes. The game's
own ports listen on localhost only, but the sandbox cannot stop a mod from listening on the local
network. Elsewhere it is not sandboxed, so it runs only with --unsandboxed, and packs you do not
trust belong in a VM. Servers never get the CurseForge key in their environment.
"""
from __future__ import annotations

import argparse
import http.client
import json
import os
import random
import re
import shutil
import subprocess
import sys
import tempfile
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from compare_worlds import compare  # noqa: E402
from harness import fetch  # noqa: E402
from harness.server import (TestServer, built_fabric_mod_jar, built_forge_1102_mod_jar, built_forge_1122_mod_jar,  # noqa: E402
                            built_forge_1710_mod_jar, built_forge_legacy_mod_jar, built_forge_modern_mod_jar,
                            built_neoforge_mod_jar)
from java_cli import java_command, java_env  # noqa: E402
from storeinfo import manifest  # noqa: E402

API = 'https://api.curseforge.com/v1'
GAME, MODPACKS = 432, 4471
LOADER_TYPES = {'forge': 1, 'fabric': 4, 'neoforge': 6}
TEMP_COPY = r'Preparing temp world copy from .* to (.+?)\s*$'
SAVING_RESUMED = r'World saving resumed'
BACKUP_DONE = r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED|Backup task failed|crashed'
# Server pack folders that are not the pack's own (installers' output, the world, logs).
NOT_PACK = {'logs', 'crash-reports', 'world', 'versions', '.fabric', 'dragon_backups', 'cache'}


# ------------------------------------------------------------------ CurseForge

def api_key() -> str:
    key = os.environ.get('CURSEFORGE_API_KEY')
    env = REPO / 'tmp' / '.env'
    if not key and env.exists():
        for line in env.read_text().splitlines():
            if line.startswith('CURSEFORGE_ORGANIZATION_KEY='):
                key = line.split('=', 1)[1].strip().strip('"\'')
    if not key:
        raise SystemExit('Set CURSEFORGE_API_KEY (or CURSEFORGE_ORGANIZATION_KEY in tmp/.env)')
    return key


def api(path: str, **params):
    url = f'{API}{path}' + (f'?{urllib.parse.urlencode(params)}' if params else '')
    request = urllib.request.Request(url, headers={'x-api-key': api_key(), 'Accept': 'application/json',
                                                   'User-Agent': 'dragonbackup-tests'})
    for attempt in range(6):  # a network outage (a DNS failure ended a night's series) or a rate limit
        try:
            with urllib.request.urlopen(request, timeout=60) as r:
                return json.load(r)['data']
        except urllib.error.HTTPError as e:
            if e.code < 500 and e.code != 429 or attempt == 5:
                raise
        except (OSError, urllib.error.URLError):
            if attempt == 5:
                raise
        time.sleep(5 * 2 ** attempt)  # about 5 minutes in all


def search(top: int, loader: str | None, minecraft: str | None) -> list:
    packs, index = [], 0
    while len(packs) < top and index < 10000:
        params = dict(gameId=GAME, classId=MODPACKS, sortField=2, sortOrder='desc', pageSize=50, index=index)
        if loader:
            params['modLoaderType'] = LOADER_TYPES[loader]
        if minecraft:
            params['gameVersion'] = minecraft
        page = api('/mods/search', **params)
        if not page:
            break
        packs += page
        index += len(page)
    return packs[:top]


def files_of(pack_id: int) -> list:
    out, index = [], 0
    while index < 1000:
        page = api(f'/mods/{pack_id}/files', pageSize=50, index=index)
        if not page:
            break
        out += page
        index += len(page)
    return out


def minecraft_of(f: dict) -> str | None:
    versions = [v for v in f.get('gameVersions', []) if re.fullmatch(r'\d+\.\d+(\.\d+)?', v)]
    return max(versions, key=lambda v: tuple(map(int, v.split('.')))) if versions else None


def pick_pair(files: list, gap: int, minecraft: str | None = None):
    """An older and the newest version of a pack with server packs, of one Minecraft version
    (minecraft: of that one, where the pack has moved on since)."""
    usable = [f for f in files if f.get('serverPackFileId') and f.get('releaseType') in (1, 2) and minecraft_of(f)
              and minecraft in (None, minecraft_of(f))]
    usable.sort(key=lambda f: f['fileDate'])
    if len(usable) < 2:
        return None, 'fewer than two versions with a server pack'
    new = usable[-1]
    same = [f for f in usable[:-1] if minecraft_of(f) == minecraft_of(new)]
    if not same:
        return None, 'no earlier version with a server pack for the same Minecraft version'
    return (same[-min(gap, len(same))], new), None


def download(pack_id: int, f: dict, folder: Path) -> Path:
    url = f.get('downloadUrl') or api(f'/mods/{pack_id}/files/{f["id"]}/download-url')
    if not url:
        raise RuntimeError(f'{f.get("fileName")} cannot be downloaded through the API')
    folder.mkdir(parents=True, exist_ok=True)
    dest = folder / Path(urllib.parse.unquote(urllib.parse.urlparse(url).path)).name
    if f.get('fileLength') and dest.exists() and dest.stat().st_size == f['fileLength']:
        return dest  # a rerun with --keep and the same --out
    request = urllib.request.Request(url, headers={'User-Agent': 'dragonbackup-tests'})
    for attempt in range(3):  # large packs: a stalled connection is common, a refused one (HTTP 403) final
        try:
            with urllib.request.urlopen(request, timeout=600) as r, open(dest, 'wb') as out:
                shutil.copyfileobj(r, out, 1 << 20)
            if f.get('fileLength') and dest.stat().st_size != f['fileLength']:
                raise ConnectionError(f'{dest.name}: {dest.stat().st_size} bytes, the API says {f["fileLength"]}')
            return dest
        except urllib.error.HTTPError:
            raise
        except (OSError, http.client.HTTPException):
            if attempt == 2:
                raise
            time.sleep(10)


def extract(archive: Path, dest: Path) -> Path:
    """Extracts a zip (refusing names that lead out of dest) and returns the folder holding its content."""
    with zipfile.ZipFile(archive) as z:
        for info in z.infolist():
            name = info.filename.replace('\\', '/')
            target = (dest / name).resolve()
            if name.startswith('/') or '..' in name.split('/') or not str(target).startswith(str(dest.resolve())):
                raise RuntimeError(f'{archive.name}: {info.filename} leads out of the folder')
        z.extractall(dest)
    entries = [p for p in dest.iterdir() if p.name not in ('__MACOSX', '.DS_Store')]  # Finder writes these
    return entries[0] if len(entries) == 1 and entries[0].is_dir() and not (dest / 'mods').exists() else dest


def pack_manifest(client_zip: Path) -> dict:
    with zipfile.ZipFile(client_zip) as z:
        return json.loads(z.read('manifest.json'))


# ------------------------------------------------------------------ the server

def loader_of(manifest_json: dict):
    """(loader, version as the harness takes it, Minecraft version) from a pack's manifest."""
    mc = manifest_json['minecraft']['version']
    ids = [l['id'] for l in manifest_json['minecraft'].get('modLoaders', []) if l.get('primary', True)]
    loader_id = ids[0] if ids else ''
    kind, _, version = loader_id.partition('-')
    if kind == 'forge':
        candidates = [f'{mc}-{version}', f'{mc}-{version}-{mc}']
        for candidate in candidates:
            url = f'{fetch.FORGE_MAVEN}/{candidate}/forge-{candidate}-installer.jar'
            try:
                # (Forge's Maven refuses Python's own User-Agent: every name would seem missing)
                urllib.request.urlopen(urllib.request.Request(url, method='HEAD', headers={'User-Agent': fetch.USER_AGENT}),
                                       timeout=30)
                return 'forge', candidate, mc
            except Exception:
                continue
        return 'forge', candidates[0], mc
    if kind == 'neoforge':
        return 'neoforge', version, mc
    if kind == 'fabric':
        return 'fabric', version, mc
    raise RuntimeError(f'loader {loader_id!r} is not one the harness runs')


def mod_jar(loader: str, mc: str) -> Path:
    if loader == 'fabric':
        return built_fabric_mod_jar(mc)
    if loader == 'neoforge':
        return built_neoforge_mod_jar(mc)
    if mc == '1.7.10':
        return built_forge_1710_mod_jar()
    if mc in ('1.8.9', '1.10.2'):
        return built_forge_1102_mod_jar(mc)
    if mc == '1.12.2':
        return built_forge_1122_mod_jar()
    if mc in ('1.5.2', '1.6.4'):
        return built_forge_legacy_mod_jar(mc)
    return built_forge_modern_mod_jar(mc)


def install_pack(content: Path, server_root: Path, ours: Path) -> int:
    """The pack's mods and folders (configs, scripts) into the server, replacing the previous
    version's mods; returns how many mod jars it has."""
    mods = server_root / 'mods'
    if mods.exists():
        shutil.rmtree(mods)
    mods.mkdir()
    if (content / 'mods').is_dir():
        # All of it: Forge 1.7.10-1.12 also loads mods/<Minecraft version>/ (where old packs keep
        # libraries such as CodeChickenLib, which would otherwise be fetched from a dead site),
        # and mods keep data in folders of their own there.
        shutil.copytree(content / 'mods', mods, dirs_exist_ok=True)
    count = sum(1 for jar in mods.glob('*.jar')) + sum(1 for jar in mods.glob('[0-9]*.[0-9]*/*.jar'))
    shutil.copy2(ours, mods / ours.name)
    for folder in content.iterdir():
        if folder.is_dir() and folder.name == 'libraries':
            # What core mods load (old packs ship it: their download sites are gone); the
            # loader's own libraries, installed by the harness, are kept.
            for f in folder.rglob('*'):
                target = server_root / 'libraries' / f.relative_to(folder)
                if f.is_file() and not target.exists():
                    target.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(f, target)
        elif folder.is_dir() and folder.name not in NOT_PACK and folder.name != 'mods':
            shutil.copytree(folder, server_root / folder.name, dirs_exist_ok=True)
    return count


def remove(path: Path) -> None:
    """Deletes a folder, also where a pack's zip made folders read-only. A Finder window on it
    (which writes .DS_Store files back) or a process still writing can leave entries: it tries a
    few times, then leaves what is left and says so, and the run goes on."""
    for attempt in range(5):
        if not path.exists():
            return
        try:
            for root, dirs, _files in os.walk(path):
                for d in dirs:
                    os.chmod(os.path.join(root, d), 0o755)
            os.chmod(path, 0o755)
        except OSError:
            pass
        shutil.rmtree(path, ignore_errors=True)
        if not path.exists():
            return
        time.sleep(2)
    print(f'   could not delete all of {path}; left for later', flush=True)


def cli(*args):
    return subprocess.run(java_command() + [str(a) for a in args], env=java_env(), capture_output=True, text=True)


def clone_tree(source: Path, dest: Path) -> bool:
    """A copy of a folder, cloned where the filesystem can (instant), times kept."""
    if sys.platform == 'win32':  # no cp; a plain copy (the engine may delete the folder meanwhile: then False)
        try:
            shutil.copytree(source, dest, symlinks=True)
            return True
        except (OSError, shutil.Error):
            return False
    flags = ['-c', '-pPR'] if sys.platform == 'darwin' else ['-a', '--reflink=auto']
    return subprocess.run(['cp', *flags, str(source), str(dest)], capture_output=True).returncode == 0


def backup(server: TestServer, timeout: float, frozen: Path, previous: Path | None) -> tuple:
    """Runs a backup; keeps the mod's temp copy at frozen, taken once the mod has finished it and
    before the engine, which only reads it, deletes it. The last value is None if it could not.
    The copy leaves out files unchanged since the last backup (it names them in carried.json,
    beside it): those are filled in from previous, the world the last backup read."""
    mark = server.line_count()
    started = time.monotonic()
    server.command('dragonbackup start')
    server.wait_for_log(f'{SAVING_RESUMED}|{BACKUP_DONE}', timeout=timeout, start=mark)
    named = server.lines_since(mark, TEMP_COPY)
    copy = Path(re.search(TEMP_COPY, named[-1]).group(1)) if named else None
    carried = copy.parent / 'carried.json' if copy else None
    try:
        left_out = json.loads(carried.read_text())['files'] if carried and carried.exists() else {}
    except (OSError, ValueError, KeyError):
        left_out = None
    kept = copy is not None and left_out is not None and clone_tree(copy, frozen)
    if kept and left_out:
        kept = previous is not None and fill_in(previous, frozen, left_out)
    line = server.wait_for_log(BACKUP_DONE, timeout=timeout, start=mark)
    return 'complete' in line, round(time.monotonic() - started, 1), line[-300:], frozen if kept else None


def fill_in(previous: Path, frozen: Path, keys) -> bool:
    """Copies the files a temp copy left out as unchanged from the world the last backup read."""
    try:
        for key in keys:
            (frozen / key).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(previous / key, frozen / key)
        return True
    except OSError:
        return False


def sandbox_profile(work: Path, java: Path) -> str:
    """The macOS sandbox a pack's server runs in. Passed on the command line, not kept in a file:
    the server can write to its folder, and a file there could widen the sandbox of its next start."""
    path = lambda p: json.dumps(str(Path(p).resolve()))
    readable = ' '.join(f'(subpath {path(p)})' for p in (work, fetch.CACHE, Path(java).resolve().parents[1]))
    return f"""(version 1)
(allow default)
(deny network-outbound)
(allow network-outbound (remote ip "localhost:*"))
(deny file-read-data (subpath "/Users") (subpath "/Volumes"))
(allow file-read-data {readable})
(deny file-write*)
(allow file-write* (subpath {path(work)}) (subpath {path(tempfile.gettempdir())}) (literal "/dev/null") (literal "/dev/dtracehelper"))
"""


def stats(store: Path, version: int) -> dict:
    s = manifest(store, version).get('stats', {})
    keys = ('added_chunks', 'updated_chunks', 'diff_chunks', 'unchanged_chunks', 'added_chunks_size', 'updated_chunks_size',
            'diff_chunks_size', 'added_files', 'updated_files', 'diff_files', 'added_files_size', 'updated_files_size',
            'diff_files_size')
    return {k: s.get(k) for k in keys}


def run_pack(pack: dict, args, out: Path) -> dict:
    row = {'id': pack['id'], 'name': pack['name'], 'downloads': pack.get('downloadCount')}
    if pack.get('allowModDistribution') is False:  # its files have no download link; asking for one is refused (403)
        return {**row, 'skipped': 'its author allows no downloads through the API'}
    try:
        files = files_of(pack['id'])
    except OSError as e:  # the network still down after api()'s retries: the next pack may fare better
        return {**row, 'error': f'listing its files: {type(e).__name__}: {e}'[:500]}
    pair, why = pick_pair(files, args.gap, args.minecraft)
    if not pair:
        return {**row, 'skipped': why}
    work = out / f'pack-{pack["id"]}'
    server = None
    try:
        versions = []
        for step, f in enumerate(pair):
            client_zip = download(pack['id'], f, work / 'downloads' / f'client-{step}')
            server_file = api(f'/mods/{pack["id"]}/files/{f["serverPackFileId"]}')
            server_zip = download(pack['id'], server_file, work / 'downloads' / f'server-{step}')
            content = extract(server_zip, work / 'downloads' / f'server-{step}' / 'content')
            versions.append({'file': f['displayName'], 'date': f['fileDate'], 'manifest': pack_manifest(client_zip),
                             'content': content})
            if not args.keep:  # unpacked and read: a large pack's zips are gigabytes of the disk it needs
                server_zip.unlink()
                client_zip.unlink()
        for v in versions:
            if any(v['content'].glob('mods/lwjgl3ify*.jar')):
                # 1.7.10 on Java 17+: started through lwjgl3ify's own launcher (its forgePatches
                # jar and argument file), not Forge's, which the harness runs.
                return {**row, 'skipped': f'{v["file"]} runs on Java 17+ through lwjgl3ify, which the harness does not start'}
        loader, loader_version, mc = loader_of(versions[0]['manifest'])
        new_loader = loader_of(versions[1]['manifest'])
        if new_loader[0] != loader or new_loader[2] != mc:
            return {**row, 'skipped': f'the update changes the loader or Minecraft version ({loader} {mc} -> {new_loader[0]} {new_loader[2]})'}
        row.update(loader=loader, minecraft=mc, versions=[v['file'] for v in versions])
        try:
            ours = mod_jar(loader, mc)
        except Exception as e:
            return {**row, 'skipped': f'no Dragon Backup jar for {loader} {mc}: {e}'}
        kwargs = {'forge_version' if loader == 'forge' else 'neoforge_version' if loader == 'neoforge' else 'fabric_loader_version':
                  loader_version}
        legacy_forge = loader == 'forge' and tuple(map(int, mc.split('.')[:2])) <= (1, 12)
        server = TestServer(work / 'server', mc, loader=loader, mods=[], memory=args.memory, properties={'server-ip': '127.0.0.1'},
                            dragonbackup_config=TestServer.engine_config(),
                            # A pack update that removes blocks or items asks on the console before the world opens.
                            # Headless: a mod's window (a download prompt) cannot wait on someone
                            # to click it; the mod goes on without one or the server fails to start.
                            jvm_args=['-Djava.awt.headless=true', '-Dfile.encoding=UTF-8'] + (['-Dfml.queryResult=confirm'] if legacy_forge else [])
                            # The sandbox's localhost rule matches IPv4 sockets, not Java's default dual-stack ones.
                            + (['-Djava.net.preferIPv4Stack=true'] if args.sandbox else []),
                            **kwargs)
        # A mod's crash at startup can leave the JVM running: the start fails at once, not after --start-timeout.
        server.fail_pattern = r'This crash report has been saved to|Encountered an unexpected exception'
        server.prepare()
        server.launch_env = {k: v for k, v in os.environ.items() if not k.startswith('CURSEFORGE')}
        if args.sandbox:
            server.launch_prefix = ['sandbox-exec', '-p', sandbox_profile(work, server.java())]
        steps, worlds = [], []
        for step, v in enumerate(versions):
            mods = install_pack(v['content'], server.root, ours)
            if not mods:  # a pack whose server downloads its mods when run: nothing of the pack would be tested
                return {**row, 'skipped': f'the server pack of {v["file"]} holds no mod jars'}
            started = time.monotonic()
            try:
                server.start(timeout=args.start_timeout)
            except (RuntimeError, TimeoutError) as e:
                # The pack's own server does not start (a dead download site, a mod's crash): not
                # Dragon Backup's; the server's log is kept (OUT/logs/).
                why = str(e).replace(str(work / 'server' / 'harness-server.log'),
                                     str(out / 'logs' / str(pack['id']) / 'harness-server.log'))  # (the kept copy)
                return {**row, 'skipped': f'the server of {v["file"]} does not start: {why}'[:400]}
            start_s = round(time.monotonic() - started, 1)
            if tuple(map(int, mc.split('.')[:2])) >= (1, 14):
                server.command('forceload add -96 -96 95 95')
            time.sleep(args.settle)
            ok, seconds, line, frozen = backup(server, args.backup_timeout, work / f'world-{step}', worlds[-1] if worlds else None)
            server.stop()
            worlds.append(frozen)
            steps.append({'version': v['file'], 'mods': mods, 'start_s': start_s, 'backup_ok': ok, 'backup_s': seconds,
                          'result': None if ok else line})
            if not ok:
                break
        row['steps'] = steps
        stores = sorted(p.parent for p in (server.root / 'dragon_backups').rglob('store.db') if 'private' not in p.relative_to(server.root).parts)
        world_store = next((s for s in stores if '_environments' not in s.parts), None)
        checks = {}
        for store in stores:
            p = cli('--store', store, 'verify', 'all', '--deep')
            checks[store.relative_to(server.root / 'dragon_backups').as_posix()] = 'ok' if p.returncode == 0 else p.stdout[-300:] + p.stderr[-300:]
            row.setdefault('stats', {})[store.name] = [stats(store, i) for i in range(len(steps))]
        if world_store:
            for i, frozen in enumerate(worlds):
                if frozen is None:
                    checks[f'world {i} restored'] = 'the temp copy could not be kept to compare with'
                    continue
                restored = work / f'restored-{i}'
                p = cli('--store', world_store, 'restore', i, restored)
                if p.returncode:
                    checks[f'world {i} restored'] = p.stderr[-300:]
                    continue
                problems = compare(frozen, restored, exact=True)[0]
                checks[f'world {i} restored'] = ('exact' if not problems else '; '.join(problems[:3]))
                remove(restored)
        row['checks'] = checks
        row['ok'] = all(s['backup_ok'] for s in steps) and all(v in ('ok', 'exact') for v in checks.values())
        return row
    except Exception as e:
        frames = [f for f in traceback.extract_tb(e.__traceback__) if Path(f.filename).resolve().is_relative_to(REPO)]
        where = '; '.join(f'{Path(f.filename).name}:{f.lineno} {f.name}' for f in frames[-3:])  # in our code
        return {**row, 'error': f'{type(e).__name__}: {e} (at {where})'[:500]}
    finally:
        # A server that did not start, or a step that failed, may still run: stopped (killed if it
        # does not stop) before its folder goes.
        if server is not None:
            try:
                server.stop(timeout=120)
            except Exception as e:
                print(f'   could not stop the server: {e}', flush=True)
        # The server's logs and crash reports stay (OUT/logs/<pack id>/), the rest goes unless --keep.
        logs = out / 'logs' / str(pack['id'])
        for name in ('harness-server.log', 'logs/latest.log', 'crash-reports'):
            source = work / 'server' / name
            try:
                if source.exists():
                    logs.mkdir(parents=True, exist_ok=True)
                    (shutil.copytree if source.is_dir() else shutil.copy2)(source, logs / source.name, **({'dirs_exist_ok': True} if source.is_dir() else {}))
            except OSError as e:
                print(f'   could not keep {name}: {e}', flush=True)
        if not args.keep:
            remove(work)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--top', type=int, default=10, help='the most popular packs to consider')
    parser.add_argument('--sample', type=int, help='run this many of them, at random')
    parser.add_argument('--seed', type=int, default=int(time.time()))
    parser.add_argument('--pack', type=int, action='append', default=[], help='a pack by its CurseForge id (repeatable)')
    parser.add_argument('--loader', choices=sorted(LOADER_TYPES))
    parser.add_argument('--minecraft', help='only packs for this Minecraft version')
    parser.add_argument('--gap', type=int, default=3, help='how many versions back the older one is (default 3)')
    parser.add_argument('--memory', default='6G')
    parser.add_argument('--settle', type=int, default=30, help='seconds the server runs before each backup')
    parser.add_argument('--start-timeout', type=int, default=1800)
    parser.add_argument('--backup-timeout', type=int, default=3600)
    parser.add_argument('--list', action='store_true', help='only list the packs and the versions each would run')
    parser.add_argument('--keep', action='store_true', help='keep each pack\'s downloads, server and stores')
    parser.add_argument('--out', type=Path)
    parser.add_argument('--no-sandbox', dest='sandbox', action='store_false', help='macOS: run servers outside the sandbox')
    parser.add_argument('--unsandboxed', action='store_true',
                        help="agree to run the packs' mods without a sandbox (always needed but on macOS, or with --no-sandbox)")
    args = parser.parse_args()
    args.sandbox = args.sandbox and sys.platform == 'darwin'
    if not args.sandbox and not args.unsandboxed and not args.list:
        parser.error("the packs' servers would run their mods (other people's code) without a sandbox here: "
                     'pass --unsandboxed to agree, ideally on a machine or VM with nothing else on it')
    out = (args.out or REPO / 'tmp' / 'modpacks' / time.strftime('%Y-%m-%d-%H%M')).resolve()
    packs = [api(f'/mods/{i}') for i in args.pack] or search(args.top, args.loader, args.minecraft)
    if args.sample and args.sample < len(packs):
        packs = random.Random(args.seed).sample(packs, args.sample)
    if args.list:
        for pack in packs:
            pair, why = pick_pair(files_of(pack['id']), args.gap, args.minecraft)
            print(f'{pack["id"]}  {pack["name"][:40]:40}  ' + (why if not pair else
                  f'{minecraft_of(pair[1])}: {pair[0]["displayName"][:30]} -> {pair[1]["displayName"][:30]}'))
        return 0
    out.mkdir(parents=True, exist_ok=True)
    rows = []
    for pack in packs:
        print(f'== {pack["name"]} ({pack["id"]})', flush=True)
        row = run_pack(pack, args, out)
        rows.append(row)
        print('   ' + json.dumps({k: v for k, v in row.items() if k not in ('stats',)})[:600], flush=True)
        (out / 'report.json').write_text(json.dumps(rows, indent=1))
    lines = []
    for r in rows:
        status = 'skipped: ' + r['skipped'] if 'skipped' in r else 'error: ' + r['error'] if 'error' in r else 'ok' if r.get('ok') else 'FAILED'
        lines.append(f'{r["name"]} ({r["id"]}): {status}')
        for s in r.get('steps', []):
            lines.append(f'    {s["version"]}: {s["mods"]} mods, started in {s["start_s"]} s, backup {"ok" if s["backup_ok"] else "FAILED"} in {s["backup_s"]} s')
        for k, v in r.get('checks', {}).items():
            lines.append(f'    {k}: {v}')
    (out / 'report.txt').write_text('\n'.join(lines) + '\n')
    print('\n'.join(lines))
    ran = [r for r in rows if 'steps' in r]
    errors = [r for r in rows if 'error' in r]  # the tool's or the harness's own failures, unlike a skip
    print(f'{len(ran)} packs ran, {sum(1 for r in ran if r.get("ok"))} ok, {len(errors)} errors; {out / "report.txt"}')
    return 0 if all(r.get('ok') for r in ran) and not errors else 1


if __name__ == '__main__':
    sys.exit(main())
