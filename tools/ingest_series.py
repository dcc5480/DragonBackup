#!/usr/bin/env python3
"""Back up a world series that is too large to keep on disk, one snapshot at a time.

For each snapshot, oldest first: download it (while the previous one is processed),
extract it, back it up into one store with the Java engine, validate it quickly (what the
mods run) and fully, restore it and compare the result with the original byte for byte
(compressed chunk bytes included), then delete the download, the extracted world and the
restored copy. Only the store and the snapshot being processed (plus the next download)
are on disk at any time, and the store can restore every snapshot again later.

    python3 tools/ingest_series.py --name NAME URL_OR_ARCHIVE_OR_DIR ...
    python3 tools/ingest_series.py --name NAME --sources-file LINKS.txt --discard-store

Sources may be Google Drive file links, MediaFire links, other URLs, local archives (.zip, .rar, .7z,
.tar.*) or world directories (left in place). Each must contain one world (the shallowest
directory holding level.dat). Rerunning with the same sources resumes after the snapshots
already in the store. One line per snapshot is printed and appended to --report; per-
snapshot details go to WORK/ingest.jsonl.
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
import urllib.parse
import zipfile
import zlib
from typing import Optional
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / 'tools'))

from compare_worlds import compare  # noqa: E402
from java_cli import java_command, java_env  # noqa: E402
from mcdata.nbt import parse_nbt  # noqa: E402
from storeinfo import added_bytes, added_without_diffs, diff_savings, stored_paths  # noqa: E402
import sensitive  # noqa: E402

ARCHIVE_SUFFIXES = ('.zip', '.rar', '.7z', '.tar', '.tar.gz', '.tgz', '.tar.xz', '.tar.zst')
DRIVE_ID = re.compile(r'drive\.google\.com/(?:file/d/|open\?id=|uc\?(?:[^#]*&)?id=)([A-Za-z0-9_-]+)')


_curl_retries = None


def curl_retries() -> list:
    """curl's retry options: every error retried where curl can (7.71 on), else its default."""
    global _curl_retries
    if _curl_retries is None:
        version = re.match(r'curl (\d+)\.(\d+)', subprocess.run(['curl', '--version'], capture_output=True, text=True).stdout)
        new_enough = version is not None and (int(version.group(1)), int(version.group(2))) >= (7, 71)
        _curl_retries = ['--retry', '10'] + (['--retry-all-errors'] if new_enough else [])
    return _curl_retries


def curl(url: str, dest_dir: Path) -> Path:
    """Downloads url into the empty directory dest_dir under the server's file name (curl
    retries; Google Drive answers urllib's requests with errors at times)."""
    if dest_dir.exists():
        shutil.rmtree(dest_dir)
    dest_dir.mkdir(parents=True)
    subprocess.run(['curl', '-sSfL', *curl_retries(), '-O', '-J', url], cwd=dest_dir, check=True)
    files = list(dest_dir.iterdir())
    if len(files) != 1:
        raise RuntimeError(f'download of {url} left {files}')
    return files[0]


def drive_download(file_id: str, dest_dir: Path) -> Path:
    """Downloads a publicly shared Google Drive file, passing the large-file warning page."""
    url = f'https://drive.usercontent.google.com/download?id={file_id}&export=download'
    page = subprocess.run(['curl', '-sSfL', '--retry', '5', '--max-filesize', '1000000', url],
                          capture_output=True, text=True, errors='replace')
    fields = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', page.stdout))
    if 'confirm' in fields:  # large file: Drive asks to confirm that it cannot be virus-scanned
        url = 'https://drive.usercontent.google.com/download?' + urllib.parse.urlencode(fields)
    path = curl(url, dest_dir)
    with open(path, 'rb') as f:
        start = f.read(512).lstrip().lower()
    if start.startswith((b'<!doctype html', b'<html')):
        # Drive limits how often a file can be downloaded in a day; past that it sends a page.
        raise RuntimeError(f'Google Drive sent a web page instead of file {file_id}: its download limit for the '
                           'day, most likely. Try again later (long_run.py --rerun-failed RUN).')
    return path


def mediafire_download(url: str, dest_dir: Path) -> Path:
    """MediaFire links lead to a page whose download button holds a short-lived direct link."""
    page = subprocess.run(['curl', '-sSfL', '--retry', '5', '-A', 'Mozilla/5.0', url],
                          capture_output=True, text=True, errors='replace').stdout
    match = re.search(r'href="(https?://download[^"]+)"', page)
    if not match:
        raise RuntimeError(f'no download link on the MediaFire page {url} (file removed?)')
    return curl(match.group(1), dest_dir)


def fetch(source: str, dest_dir: Path) -> Path:
    match = DRIVE_ID.search(source)
    if match:
        return drive_download(match.group(1), dest_dir)
    if re.match(r'https?://(www\.)?mediafire\.com/', source):
        return mediafire_download(source, dest_dir)
    if re.match(r'https?://', source):
        return curl(source, dest_dir)
    return Path(source)


def extract(archive: Path, dest: Path, accept_damaged: bool = False) -> list:
    """Extracts archive into dest. Returns the members that failed their checksum, which
    only happens with accept_damaged (they are extracted as stored, damage included)."""
    if dest.exists():
        shutil.rmtree(dest)
    dest.mkdir(parents=True)
    # Homebrew's 7-Zip has no RAR codec; libarchive's bsdtar (macOS and Windows tar) reads RAR 5
    # and 7z. GNU tar (Linux) reads neither, nor zip: zip falls back to Python's zipfile.
    seven_zip = shutil.which('7zz') or shutil.which('7z')
    bsdtar = shutil.which('bsdtar') or (shutil.which('tar') if sys.platform in ('darwin', 'win32') else None)
    if seven_zip and not archive.name.endswith(('.rar', '.tar.zst')):
        command = [seven_zip, 'x', '-y', '-bso0', '-bsp0', f'-o{dest}', str(archive)]
    elif bsdtar or archive.name.endswith(('.tar', '.tar.gz', '.tgz', '.tar.xz', '.tar.zst')):
        command = [bsdtar or 'tar', '-xf', str(archive), '-C', str(dest)]
    elif zipfile.is_zipfile(archive):
        return extract_zip(archive, dest, accept_damaged)
    else:
        raise RuntimeError(f'extracting {archive.name} needs 7-Zip or bsdtar, and neither was found: install one '
                           '(on Debian or Ubuntu: sudo apt install libarchive-tools 7zip)')
    proc = subprocess.run(command, capture_output=True, text=True, errors='replace')
    damaged = re.findall(r'(?:CRC Failed|Data Error)[^:]*: (.+)', proc.stdout + proc.stderr)
    if proc.returncode != 0 and not (accept_damaged and damaged and seven_zip and command[0] == seven_zip):
        # An older bsdtar (macOS 10.15's libarchive 3.3) reads no RAR 5, and failed a zip that
        # newer ones read: a zip goes on in Python, a RAR in a 7-Zip with the RAR codec.
        fallback = None
        if command[0] != seven_zip and zipfile.is_zipfile(archive):
            fallback = 'zipfile'
        elif command[0] != seven_zip and seven_zip and archive.name.endswith('.rar'):
            fallback = [seven_zip, 'x', '-y', '-bso0', '-bsp0', f'-o{dest}', str(archive)]
        if fallback:
            shutil.rmtree(dest)
            dest.mkdir(parents=True)
            if fallback == 'zipfile':
                return extract_zip(archive, dest, accept_damaged)
            retry = subprocess.run(fallback, capture_output=True, text=True, errors='replace')
            if retry.returncode == 0:
                return fix_backslashes(dest, [])
            proc = retry
        hint = ('\n(this bsdtar may be too old for RAR 5, as macOS 10.15\'s is: install 7-Zip from 7-zip.org, '
                'whose 7zz reads RAR, unlike Homebrew\'s)' if archive.name.endswith('.rar') else '')
        raise RuntimeError(f'extracting {archive.name} failed:\n{(proc.stdout + proc.stderr)[-3000:]}{hint}')
    return fix_backslashes(dest, damaged)


def extract_zip(archive: Path, dest: Path, accept_damaged: bool) -> list:
    """A zip extracted by Python (no 7-Zip or bsdtar here): a member failing its checksum, or
    whose compressed data breaks off, is kept as far as it decompresses with accept_damaged, as
    7-Zip does ("CRC Failed", "Data Error"), and otherwise fails the extraction."""
    damaged = []
    with zipfile.ZipFile(archive) as z:
        for info in z.infolist():
            try:
                z.extract(info, dest)
            except (zipfile.BadZipFile, zlib.error) as e:
                if not accept_damaged or (isinstance(e, zipfile.BadZipFile) and 'CRC' not in str(e)):
                    raise RuntimeError(f'extracting {archive.name} failed: {e}') from e
                target = dest.joinpath(*[part for part in info.filename.split('/') if part not in ('', '.', '..')])
                with z.open(info) as member, open(target, 'wb') as out:
                    member._expected_crc = None  # read as stored (CPython's zipfile then skips the check)
                    try:
                        while block := member.read(1 << 16):
                            out.write(block)
                    except zlib.error:
                        pass  # what came before the break stays
                damaged.append(info.filename)
    return fix_backslashes(dest, damaged)


def fix_backslashes(dest: Path, damaged: list) -> list:
    # Some Windows zip tools store "world\region\r.0.0.mca"; extracted elsewhere that is
    # one file name, so turn the backslashes into directories.
    if os.sep != '\\':
        for path in sorted(dest.rglob('*\\*'), key=lambda p: -len(p.parts)):
            target = path.parent.joinpath(*path.name.split('\\'))
            target.parent.mkdir(parents=True, exist_ok=True)
            path.rename(target)
    return [d.strip() for d in damaged]


def find_world(root: Path, choose: Optional[str] = None) -> Path:
    candidates = sorted((p.parent for p in root.rglob('level.dat')), key=lambda p: (len(p.parts), str(p)))
    if choose:
        candidates = [p for p in candidates if p.relative_to(root).as_posix().endswith(choose.strip('/'))]
    if not candidates:
        raise RuntimeError(f'no level.dat under {root}' + (f' in a folder ending in {choose}' if choose else ''))
    shallowest = [p for p in candidates if len(p.parts) == len(candidates[0].parts)]
    if len(shallowest) > 1:
        raise RuntimeError(f'several worlds under {root}: {[str(p.relative_to(root)) for p in shallowest]} '
                           '(choose one with --world)')
    return shallowest[0]


def describe_world(world: Path) -> dict:
    """Minecraft version and mod list recorded in level.dat (best effort)."""
    info = {}
    try:
        _, root = parse_nbt((world / 'level.dat').read_bytes())
    except Exception as e:  # noqa: BLE001 - informational only
        return {'error': f'level.dat unreadable: {e}'}
    data = root.get('Data', {})
    version = data.get('Version') or {}
    info['minecraft'] = version.get('Name') or ('pre-1.9 (no version tag)' if 'DataVersion' not in data else None)
    info['data_version'] = data.get('DataVersion')
    mods = (root.get('FML') or {}).get('ModList') or (root.get('fml') or {}).get('LoadingModList') or []
    if mods:
        info['mods'] = len(mods)
        for mod in mods:
            if mod.get('ModId') in ('Forge', 'forge', 'minecraft', 'mcp'):
                info[mod['ModId'].lower()] = mod.get('ModVersion')
    return info


def dir_size(path: Path) -> int:
    return sum(p.stat().st_size for p in sensitive.files(path))


def remove(path: Path):
    for attempt in range(5):
        if not path.exists():
            return
        try:
            shutil.rmtree(path) if path.is_dir() else path.unlink()
        except OSError:  # a file appeared while deleting (e.g. Spotlight); try again
            if attempt == 4:
                raise
            time.sleep(1)


class Prefetcher:
    """Downloads source i+1 in the background while source i is processed."""

    def __init__(self, sources, start, dest_dir: Path):
        self.sources, self.dest_dir = sources, dest_dir
        self.results = {}
        self.threads = {}
        self.start(start)

    def start(self, index):
        if index < len(self.sources) and index not in self.threads:
            thread = threading.Thread(target=self._run, args=(index,), daemon=True)
            self.threads[index] = thread
            thread.start()

    def _run(self, index):
        began = time.perf_counter()
        try:
            self.results[index] = (fetch(self.sources[index], self.dest_dir / str(index)), time.perf_counter() - began)
        except Exception as e:  # noqa: BLE001 - re-raised in get()
            self.results[index] = e

    def get(self, index):
        self.start(index)
        self.threads[index].join()
        self.start(index + 1)
        result = self.results.pop(index)
        if isinstance(result, Exception):
            raise result
        return result

    def wait(self):
        for thread in self.threads.values():
            thread.join()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('sources', nargs='*')
    parser.add_argument('--sources-file', type=Path,
                        help='file with one source per line, oldest first (text after # is ignored)')
    parser.add_argument('--name', required=True, help='series name: work directory and the constant world name')
    parser.add_argument('--work', type=Path, help="default: 'Sample Worlds/Tests/NAME'")
    parser.add_argument('--threads', type=int, help='Java engine worker threads')
    parser.add_argument('--report', type=Path, default=REPO / 'tmp' / 'series-report.txt')
    parser.add_argument('--world', help='when a source holds several worlds, the one whose folder path ends with this')
    parser.add_argument('--accept-damaged', action='store_true',
                        help='back up snapshots whose archive has members with checksum errors (as extracted)')
    parser.add_argument('--discard-store', action='store_true',
                        help='delete the store at the end (ingest.jsonl and the report keep the results)')
    parser.add_argument('--no-restore-check', action='store_true',
                        help='skip restoring and comparing each snapshot (validation still runs)')
    args = parser.parse_args()
    if args.sources_file:
        args.sources += [line.split('#', 1)[0].strip() for line in args.sources_file.read_text().splitlines()
                         if line.split('#', 1)[0].strip()]
    if not args.sources:
        parser.error('give sources or --sources-file')

    work = args.work or REPO / 'Sample Worlds' / 'Tests' / args.name
    store, world = work / 'store', work / 'world' / args.name
    downloads, extracted, restored = work / 'downloads', work / 'extracted', work / 'restored'
    # Windows' rule for files a memory map writes (their times stay the same) on every system:
    # the snapshots can be archives of worlds played on Windows, with Windows' file times,
    # extracted one after another, so a mod's file changed that way looks unchanged here too.
    base_cmd = [*java_command(('-Ddragonbackup.testMappedWritesKeepTimes=true',)), '-q'] + \
        (['--threads', str(args.threads)] if args.threads else [])
    env = java_env()

    def cli(*cli_args):
        began = time.perf_counter()
        proc = subprocess.run([*base_cmd, '--store', str(store), *cli_args], env=env, capture_output=True, text=True)
        if proc.returncode != 0:
            raise RuntimeError(f'{cli_args[0]} failed:\n{proc.stdout[-3000:]}{proc.stderr[-3000:]}')
        return time.perf_counter() - began

    report = open(args.report, 'a')

    def out(line=''):
        print(line, flush=True)
        report.write(line + '\n')
        report.flush()

    done = len(list((store / 'snapshots').glob('*.json'))) if (store / 'snapshots').exists() else 0
    if done >= len(args.sources):
        out(f'{args.name}: all {done} snapshots are already in the store')
        return
    out(f'=== {args.name} (ingest): {len(args.sources)} snapshots, starting at {done}, {time.strftime("%Y-%m-%d %H:%M")}')
    out(f'{"snap":>4} {"world MB":>9} {"download s":>10} {"backup s":>9} {"added MB":>9} {"validate s":>10} '
        f'{"full val s":>10} {"restore s":>9} {"exact":>6}  version / source')
    prefetch = Prefetcher(args.sources, done, downloads)
    try:
        for index in range(done, len(args.sources)):
            source = args.sources[index]
            fetched, download_seconds = prefetch.get(index)
            damaged = []
            if fetched.is_dir():
                snapshot_root = fetched
            else:
                damaged = extract(fetched, extracted, args.accept_damaged)
                if fetched.is_relative_to(downloads):
                    remove(fetched)
                    if fetched.parent != downloads:
                        fetched.parent.rmdir()
                snapshot_root = extracted
            found = find_world(snapshot_root, args.world)
            info = describe_world(found)
            remove(world)
            world.parent.mkdir(parents=True, exist_ok=True)
            if fetched.is_dir():  # leave the caller's directory in place: clone it (APFS) or copy it
                sensitive.copy_tree(found, world)
            else:
                found.rename(world)
                remove(extracted)
            world_bytes = dir_size(world)

            backup_seconds = cli('backup', str(world), '--no-environment')
            stats = json.load(open(next((store / 'snapshots').glob(f'*_{index}.json'))))['stats']
            added = added_bytes(stats)
            validate_seconds = cli('validate', str(index), str(world))
            full_seconds = cli('validate', str(index), str(world), '--full-validate')
            restore_seconds, exact = None, None
            problems, ignored = [], []
            if not args.no_restore_check:
                remove(restored)
                restore_seconds = cli('restore', str(index), str(restored))
                # Files the ignore rules left out (e.g. mods' own backup/ folders) are not restored.
                # Private files (player data, by default) are held in the store's private section.
                stored = stored_paths(store, index)
                # (Oversized chunks' c.<x>.<z>.mcc files are stored as chunks of their region.)
                ignored = [p.relative_to(world).as_posix() for p in sensitive.files(world)
                           if p.suffix != '.mcc' and p.relative_to(world).as_posix() not in stored]
                left_out = set(ignored)
                problems, summary = compare(world, restored, exact=True,
                                            skip=lambda p: p.relative_to(world).as_posix() in left_out)
                exact = not problems
                remove(restored)
            record = {'index': index, 'source': source, 'world': found.name, 'world_bytes': world_bytes,
                      'download_s': round(download_seconds, 1), 'backup_s': round(backup_seconds, 1),
                      'added_bytes': added, 'added_without_diffs_bytes': added_without_diffs(stats), 'validate_s': round(validate_seconds, 1),
                      'full_validate_s': round(full_seconds, 1),
                      'restore_s': restore_seconds and round(restore_seconds, 1), 'exact': exact,
                      'ignored_by_policy': ignored, 'damaged_in_archive': damaged,
                      'stats': stats, **info}
            with open(work / 'ingest.jsonl', 'a') as log:
                log.write(json.dumps(record) + '\n')
            version = info.get('minecraft') or '?'
            if info.get('forge'):
                version += f" Forge {info['forge']}"
            if info.get('mods'):
                version += f" ({info['mods']} mods)"
            out(f'{index:4d} {world_bytes / 1e6:9.1f} {download_seconds:10.1f} {backup_seconds:9.1f} {added / 1e6:9.2f} '
                f'{validate_seconds:10.1f} {full_seconds:10.1f} '
                f'{restore_seconds if restore_seconds is not None else float("nan"):9.1f} '
                f'{"-" if exact is None else "yes" if exact else "NO":>6}  {version} / {found.name}'
                + (f' ({len(ignored)} files left out by the ignore rules)' if ignored else '')
                + (f' (archive damaged: {", ".join(damaged)})' if damaged else ''))
            if problems:
                for line in problems[:20]:
                    out('   ' + line)
                sys.exit(1)

        verify_seconds = cli('verify', 'all', '--deep')
        out(f'verify all --deep: OK ({verify_seconds:.1f} s); store size {dir_size(store) / 1e6:.1f} MB')
        saved = diff_savings(store)
        out(f'added after the first snapshot: {saved["added_bytes"] / 1e6:.1f} MB; with diffs off, about '
            f'{saved["added_without_diffs_bytes"] / 1e6:.1f} MB (median snapshot: {saved["median_snapshot_ratio"]} of that)')
    finally:
        # Downloads and extracted worlds never stay behind, even after a failure (nor a discarded store).
        prefetch.wait()
        for path in (world.parent, downloads, extracted, restored):
            remove(path)
        if args.discard_store:
            remove(store)


if __name__ == '__main__':
    main()
