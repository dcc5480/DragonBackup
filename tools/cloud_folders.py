"""Backups and restores with the store, or the world, in folders a sync tool keeps in the
cloud (iCloud Drive, OneDrive, Google Drive, Dropbox), on macOS or Windows:

    python3 tools/cloud_folders.py FOLDER... [--world WORLD] [--wait SECONDS]

Each FOLDER is an empty folder inside a synced one for the checks to write in (what they
write is removed after); each is named in the results after its last part. For each:
- the filesystem checks (tools/filesystems.py: store there, world there, a link);
- store round trip: two backups into a store there; once the sync tool has uploaded it,
  every file of it made online-only, then verify --deep and a restore (downloading it all
  again); files the sync tool added beside the store's (conflict copies) are named;
- world online-only: a world there, uploaded and made online-only, backed up (downloaded as
  it is read), made online-only again and backed up unchanged: the note says how many files
  that second backup downloaded;
- swap there: a restore swapped into place there (complete-restore-swap, as the mods do),
  the old world kept beside it, while the sync tool uploads both.
Online-only: on macOS through Foundation (evictUbiquitousItem: iCloud Drive and the File
Provider folders under ~/Library/CloudStorage; a Dropbox folder outside it cannot, and the
checks then run with its files local, as the note says), built with swiftc; on Windows
through attrib +U -P (OneDrive's Files On-Demand; Google Drive's streamed drive cannot).
--world backs up a copy of a world of your own instead of the generated one: keep it within
the service's free space. --wait is how long to wait for uploads (default 600 s).
Exits 1 if anything fails. Writes only in the FOLDERs and under --work.
"""
import argparse
import json
import shutil
import sys
import time
from pathlib import Path

sys.path[:0] = [str(Path(__file__).resolve().parent), str(Path(__file__).resolve().parents[1] / 'tests' / 'ci')]
from compare_worlds import compare  # noqa: E402
from filesystems import Checks, check_mounted, copy_world, holds_links, make_world, run_cli  # noqa: E402
from cloud_evict import SYSTEM_NAMES, Evictor, files_in, online_only  # noqa: E402

REPO = Path(__file__).resolve().parents[1]


def renamed_by_sync(problems: list) -> tuple:
    """problems without the names the sync tool wrote in another Unicode form (Dropbox makes
    them NFD within seconds): (the rest, a note naming those)."""
    import unicodedata
    key = lambda p: unicodedata.normalize('NFC', p.split(': ', 1)[1])
    missing = {key(p) for p in problems if p.startswith('missing: ')}
    extra = {key(p) for p in problems if p.startswith('extra: ')}
    both = missing & extra
    rest = [p for p in problems if not (p.startswith(('missing: ', 'extra: ')) and key(p) in both)]
    return rest, [f'{len(both)} name(s) renamed to another Unicode form by the sync tool'] if both else []


def download(folder: Path):
    """Every file in folder read once, again while the read times out (an online-only file
    downloading), so the comparisons after read them local."""
    for p in files_in(folder):
        for attempt in range(30):
            try:
                with open(p, 'rb') as f:
                    while f.read(1 << 20):
                        pass
                break
            except TimeoutError:
                time.sleep(2)


def last_line(text: str, code: int) -> str:
    return text.strip().splitlines()[-1][:300] if text.strip() else f'exit {code}'


def check_store_round_trip(name: str, folder: Path, world: Path, base: Path, checks: Checks, ev: Evictor, wait: float):
    started = time.monotonic()
    store = folder / 'store'
    code, text = run_cli('--store', store, 'backup', world, '--no-game-folder', '--keep-free', '0')
    marker = world / 'cloud-check.txt'
    marker.write_text('changed for the second backup')
    try:
        if code == 0:
            code, text = run_cli('--store', store, 'backup', world, '--no-game-folder', '--keep-free', '0')
        if code != 0:
            checks.add(name, 'store round trip', False, last_line(text, code), started)
            return
        made = {p.relative_to(store) for p in files_in(store)}
        evicted, total, note = ev.evict(store, wait)
        notes = [f'{evicted}/{total} online-only' + (f' ({note})' if note else '')]
        code, text = run_cli('--store', store, 'verify', 'all', '--deep')
        out = base / f'{name}-round-trip'
        if code == 0:
            code, text = run_cli('--store', store, 'restore', '1', out, '--keep-free', '0')
        problems = compare(world, out, exact=True)[0] if code == 0 else [last_line(text, code)]
    finally:
        marker.unlink()
    added = sorted(str(p) for p in {p.relative_to(store) for p in files_in(store)} - made
                   if not str(p).startswith(('private', 'store.db-')))  # verify, read-only, leaves the journal's files
    if added:
        problems.append('the sync tool added ' + ', '.join(added[:5]))
    checks.add(name, 'store round trip', not problems, '; '.join(problems[:3] + notes), started)


def check_world_online_only(name: str, folder: Path, world: Path, base: Path, checks: Checks, ev: Evictor, wait: float):
    started = time.monotonic()
    there = folder / 'world-online-only'
    copy_world(world, there)
    evicted, total, note = ev.evict(there, wait)
    notes = [f'{evicted}/{total} online-only' + (f' ({note})' if note else '')]
    store = base / f'{name}-online-only-store'
    code, text = run_cli('--store', store, 'backup', there, '--no-game-folder')
    # Files left out are failures; a region file read as an ordinary one (whole, not by chunk) a note.
    problems = [line for line in text.splitlines() if 'could not be read and are not in this backup' in line]
    notes += [line for line in text.splitlines() if 'could not be read as a region file' in line]
    if code == 0:
        again, _, _ = ev.evict(there, wait)
        code, text = run_cli('--store', store, 'backup', there, '--no-game-folder')
        problems += [line for line in text.splitlines() if 'could not be read and are not in this backup' in line]
        notes += [line for line in text.splitlines() if 'could not be read as a region file' in line]
        if code == 0 and again:
            downloaded = again - sum(online_only(p) for p in files_in(there) if p.stat().st_size > 0)
            notes.append(f'the unchanged backup downloaded {downloaded}/{again}')
    out = base / f'{name}-online-only'
    if code == 0:
        code, text = run_cli('--store', store, 'restore', '1', out)
    if code == 0:
        download(there)
        problems += compare(there, out, exact=True)[0]
    else:
        problems.append(last_line(text, code))
    problems, renamed = renamed_by_sync(problems)
    checks.add(name, 'world online-only', not problems, '; '.join(problems[:3] + notes + renamed), started)


def check_swap(name: str, folder: Path, world: Path, base: Path, checks: Checks):
    started = time.monotonic()
    live, restored, rollback = folder / 'swap' / 'world', folder / 'swap' / 'world-restored', folder / 'swap' / 'world__old'
    copy_world(world, live)
    store = base / f'{name}-swap-store'
    code, text = run_cli('--store', store, 'backup', live, '--no-game-folder')
    (live / 'played-since.txt').write_text('played since')
    if code == 0:
        code, text = run_cli('--store', store, 'restore', '0', restored, '--keep-free', '0')
    problems = []
    if code == 0:
        state = base / f'{name}-restore-state.json'
        state.write_text(json.dumps({'status': 'prepared', 'live_world_path': str(live),
                                     'restored_world_path': str(restored), 'rollback_world_path': str(rollback)}))
        code, text = run_cli('complete-restore-swap', '--state-file', state)
        if code == 0 and json.loads(state.read_text()).get('status') != 'swapped':
            problems.append(f'state {json.loads(state.read_text()).get("status")}')
    if code != 0:
        problems.append(last_line(text, code))
    else:
        if (live / 'played-since.txt').exists():
            problems.append('the live world still has what was played since')
        if not (rollback / 'played-since.txt').is_file():
            problems.append('the old world was not kept')
        if restored.exists():
            problems.append('the restored folder is still there')
        if not problems:
            # What the folder could hold of the world: none of its symbolic links on the drive
            # Google Drive for desktop streams on Windows.
            no_links = None if holds_links(live) else (lambda p: p.is_symlink())
            problems = compare(world, live, exact=True, skip=no_links)[0]
    problems, notes = renamed_by_sync(problems)
    checks.add(name, 'swap there', not problems, '; '.join(problems[:3] + notes), started)


def clean(folder: Path):
    for p in list(folder.iterdir()):
        if p.name in SYSTEM_NAMES or p.name.startswith('._'):
            continue
        if p.is_symlink() or p.is_file():
            p.unlink()
        else:
            shutil.rmtree(p, ignore_errors=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('folders', nargs='+', type=Path)
    parser.add_argument('--work', type=Path, default=REPO / 'tmp' / 'cloud-folders')
    parser.add_argument('--world', type=Path, help='a world to back up (copied) instead of the generated one')
    parser.add_argument('--wait', type=float, default=600, help='seconds to wait for uploads (default 600)')
    args = parser.parse_args()
    for folder in args.folders:
        if not folder.is_dir():
            raise SystemExit(f'{folder} is not a folder')
        leftovers = [p.name for p in folder.iterdir() if p.name not in SYSTEM_NAMES and not p.name.startswith('._')]
        if leftovers:
            raise SystemExit(f'{folder} is not empty ({", ".join(leftovers[:5])}): give an empty folder')
    base = args.work.resolve()
    shutil.rmtree(base, ignore_errors=True)
    base.mkdir(parents=True, exist_ok=True)
    generated = make_world(base)
    world = generated
    if args.world:
        world = base / 'your-world'
        copy_world(args.world, world)
    ev = Evictor(base)
    checks = Checks()
    for folder in args.folders:
        name = folder.name
        folder = folder.resolve()
        stages = [('filesystem checks', lambda: check_mounted(name, folder, generated, base, checks, False)),
                  ('store round trip', lambda: check_store_round_trip(name, folder, world, base, checks, ev, args.wait)),
                  ('world online-only', lambda: check_world_online_only(name, folder, world, base, checks, ev, args.wait)),
                  ('swap there', lambda: check_swap(name, folder, world, base, checks))]
        for stage, run in stages:
            started = time.monotonic()
            try:
                run()
            except Exception as e:  # the check itself broke: said, and the next one runs
                checks.add(name, stage, False, f'the check broke: {e!r}'[:300], started)
            finally:
                clean(folder)
    checks.print()
    shutil.rmtree(base, ignore_errors=True)
    sys.exit(1 if checks.failed else 0)


if __name__ == '__main__':
    main()
