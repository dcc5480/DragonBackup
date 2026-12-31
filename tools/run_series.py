#!/usr/bin/env python3
"""Run a whole world series through backup, deep verification, restore and exact comparison.

Meant for large real-world sequences that are too slow for CI. Prints (and appends to
--report) one line per snapshot with time, bytes added, diff counts and verify-on-write
fallbacks, then the deep-verify, restore and comparison results.

    python3 tools/run_series.py "Sample Worlds/Generated/1.21.11/series/gen-"{0..7}
    python3 tools/run_series.py --game-folder GAME_DIR WORLD0 WORLD1 ...
    python3 tools/run_series.py --preset NAME     # a series named in Sample Worlds/samples.json (tools/samples.py)

Snapshots are cloned to a fixed path before each backup (APFS clones on macOS, so no
extra disk space), which keeps the world name constant like a real world over time.
"""
import argparse
import glob
import json
import shutil
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / 'tools'))

from java_cli import java_command, java_env  # noqa: E402
import samples  # noqa: E402
import sensitive  # noqa: E402
from storeinfo import added_bytes, added_without_diffs, diff_savings  # noqa: E402

PRESETS = samples.series()


def clone(src: Path, dest: Path):
    for attempt in range(5):
        if not dest.exists():
            break
        try:
            shutil.rmtree(dest)
        except OSError:  # a file appeared while deleting (e.g. Spotlight); try again
            if attempt == 4:
                raise
            time.sleep(1)
    dest.parent.mkdir(parents=True, exist_ok=True)
    sensitive.copy_tree(src, dest)


def mutate(world: Path, rng, round_no: int) -> str:
    """Changes the world as play would between two backups: in a third of its region files,
    about 10% of the chunks get one kind of block in a section replaced (small changes, stored
    as diffs) and 2% two sections' blocks swapped (larger ones), with a new inhabited time; a
    region file copied under new coordinates stands for newly explored terrain."""
    from mcdata.nbt import Long, parse_nbt, serialize_nbt
    from mcdata.region import RegionFile, RegionFileWriter
    regions = sorted((world / 'region').glob('r.*.*.mca'))
    regions = [r for r in regions if r.stat().st_size > 8192 and not list(r.parent.glob('c.*.*.mcc'))]
    small = large = 0
    for region in rng.sample(regions, max(1, len(regions) // 3)):
        chunks = list(RegionFile(region).iter_chunks())
        writer = RegionFileWriter(region.with_suffix('.tmp'))
        for x, z, chunk in chunks:
            roll = rng.random()
            if roll < 0.12 and not chunk.external:
                name, root = parse_nbt(chunk.decompress(), compressed=False)
                level = root.get('Level', root)
                sections = [sec for sec in level.get('sections', level.get('Sections', []))
                            if len(sec.get('block_states', {}).get('palette', [])) >= 2]
                level['InhabitedTime'] = Long(int(level.get('InhabitedTime', 0)) + 1200 * round_no)
                if not sections:
                    pass  # only the inhabited time: the engine keeps such a chunk as saved again unchanged
                elif roll < 0.02 and len(sections) >= 2:
                    a, b = rng.sample(sections, 2)
                    a['block_states'], b['block_states'] = b['block_states'], a['block_states']
                    large += 1
                else:
                    palette = rng.choice(sections)['block_states']['palette']
                    entry = palette[rng.randrange(1, len(palette))]
                    entry['Name'] = 'minecraft:mossy_cobblestone' if entry['Name'] != 'minecraft:mossy_cobblestone' \
                        else 'minecraft:cobblestone'
                    entry.pop('Properties', None)
                    small += 1
                data = chunk.recompress(serialize_nbt(name, root, compress=False))
                chunk = type(chunk)(chunk.x, chunk.z, chunk.compression, data, chunk.timestamp)
            writer.add_chunk(x, z, chunk.get_raw_blob(), chunk.timestamp)
        writer.finalize()
        region.with_suffix('.tmp').replace(region)
    coords = [tuple(map(int, r.name.split('.')[1:3])) for r in regions]
    source = rng.choice(regions)
    new = world / 'region' / f'r.{max(c[0] for c in coords) + 1}.{source.name.split(".")[2]}.mca'
    shutil.copy2(source, new)
    return f'{small} chunks touched, {large} rebuilt, {new.name} added'


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('worlds', nargs='*', type=Path)
    parser.add_argument('--preset', help='a series named in Sample Worlds/samples.json')
    parser.add_argument('--work', type=Path, default=REPO / 'tmp' / 'series-run')
    parser.add_argument('--game-folder', dest='environment', type=Path, help='game folder to back up with each snapshot')
    parser.add_argument('--report', type=Path, default=REPO / 'tmp' / 'series-report.txt')
    parser.add_argument('--keep', action='store_true', help='keep the store and restored world afterwards')
    parser.add_argument('--threads', type=int, default=None, help='engine worker threads')
    parser.add_argument('--validate', action='store_true',
                        help='time a quick validation (what the mods run) of each snapshot against its world')
    parser.add_argument('--mutate', type=int, default=0, metavar='N',
                        help='then N more snapshots of the newest world, changed as play would (see mutate)')
    parser.add_argument('--no-compare', action='store_true',
                        help='skip the (slow) independent comparison of the restored world')
    args = parser.parse_args()
    if args.preset and args.preset not in PRESETS:
        parser.error(f'no series {args.preset!r} in {samples.FILE.relative_to(REPO)}'
                     + (f' (it names {", ".join(sorted(PRESETS))})' if PRESETS else ''))
    preset = PRESETS[args.preset] if args.preset else None
    worlds = preset['worlds'] if preset else args.worlds
    if not worlds:
        parser.error('give world directories or --preset')
    if preset:  # the preset's own options, then the command line's
        args = parser.parse_args([*preset['args'], *(['--game-folder', str(preset['environment'])]
                                                     if preset['environment'] else []), *sys.argv[1:]])
    label = args.preset or worlds[0].parent.name
    if args.threads:
        label += f'-t{args.threads}'

    work = args.work / label
    if work.exists():
        shutil.rmtree(work)
    store, world = work / 'store', work / 'world' / worlds[-1].name
    env = java_env()
    base_cmd = [*java_command(), '-q'] + (['--threads', str(args.threads)] if args.threads else [])

    def cli_on(on_store, *cli_args):
        start = time.perf_counter()
        proc = subprocess.run([*base_cmd, '--store', str(on_store), *cli_args],
                              env=env, capture_output=True, text=True)
        return proc, time.perf_counter() - start

    def cli(*cli_args):
        return cli_on(store, *cli_args)

    report = open(args.report, 'a')

    def out(line=''):
        print(line, flush=True)
        report.write(line + '\n')
        report.flush()

    out(f'=== {label}: {len(worlds)} snapshots, {time.strftime("%Y-%m-%d %H:%M")}')
    out(f'{"snap":>4} {"backup s":>9} {"added MB":>9} {"no-diff MB":>10} {"diff":>6} {"full":>6} {"new":>6} {"unchanged":>9} {"fallbacks":>9}'
        + (f' {"validate s":>10}' if args.validate else ''))
    import random
    rng = random.Random(len(worlds))
    rounds = list(enumerate(worlds)) + [(len(worlds) + i, None) for i in range(args.mutate)]
    for index, source in rounds:
        if source is not None:
            clone(source, world)
        else:
            out(f'     changed: {mutate(world, rng, index)}')
        extra = ['--game-folder', str(args.environment)] if args.environment else ['--no-game-folder']
        proc, seconds = cli('backup', str(world), *extra)
        if proc.returncode != 0:
            out(f'backup {index} FAILED:\n{proc.stdout[-3000:]}{proc.stderr[-3000:]}')
            sys.exit(1)
        stats = json.load(open(glob.glob(str(store / 'snapshots' / f'*_{index}.json'))[0]))['stats']
        added = added_bytes(stats)
        whole = added_without_diffs(stats)
        verify = stats.get('diff_verify', {})
        validation = ''
        if args.validate:
            proc, validate_seconds = cli('validate', str(index), str(world))
            if proc.returncode != 0:
                out(f'validate {index} FAILED:\n{proc.stdout[-3000:]}{proc.stderr[-3000:]}')
                sys.exit(1)
            validation = f' {validate_seconds:10.1f}'
        out(f'{index:4d} {seconds:9.1f} {added / 1e6:9.2f} {whole / 1e6 if whole is not None else float("nan"):10.2f} {stats["diff_chunks"]:6d} {stats["updated_chunks"]:6d} '
            f'{stats["added_chunks"]:6d} {stats["unchanged_chunks"]:9d} '
            f'{verify.get("mismatch", 0) + verify.get("error", 0):9d}{validation}')

    if args.validate:
        proc, seconds = cli('validate', str(len(rounds) - 1), str(world), '--full-validate')
        out(f'full validation of the last snapshot: {"OK" if proc.returncode == 0 else "FAILED"} ({seconds:.1f} s)')
    store_mb = sum(p.stat().st_size for p in store.rglob('*') if p.is_file()) / 1e6
    out(f'store size: {store_mb:.1f} MB')
    saved = diff_savings(store)
    out(f'added after the first snapshot: {saved["added_bytes"] / 1e6:.1f} MB; with diffs off, about '
        f'{saved["added_without_diffs_bytes"] / 1e6:.1f} MB (median snapshot: {saved["median_snapshot_ratio"]} of that)')
    failed = False
    proc, seconds = cli('verify', 'all', '--deep')
    out(f'verify all --deep: {"OK" if proc.returncode == 0 else "FAILED"} ({seconds:.1f} s)')
    if proc.returncode != 0:
        failed = True
        out(proc.stdout[-3000:] + proc.stderr[-3000:])
    # The game folder has a store of its own (_gamefolders/<name> next to the world's).
    env_store = store.parent / '_gamefolders' / args.environment.name if args.environment else None
    if env_store:
        env_mb = sum(p.stat().st_size for p in env_store.rglob('*') if p.is_file()) / 1e6
        proc, seconds = cli_on(env_store, 'verify', 'all', '--deep')
        out(f'game folder store size: {env_mb:.1f} MB; verify all --deep: {"OK" if proc.returncode == 0 else "FAILED"} '
            f'({seconds:.1f} s)')
        failed |= proc.returncode != 0

    restored, env_restored = work / 'restored', work / 'restored-environment'
    proc, seconds = cli('restore', str(len(rounds) - 1), str(restored),
                        *(['--restore-game-folder', '--confirm', '--game-folder-output', str(env_restored)] if env_store else []))
    out(f'restore newest{" with its game folder" if env_store else ""}: {"OK" if proc.returncode == 0 else "FAILED"} '
        f'({seconds:.1f} s)')
    if proc.returncode != 0:
        failed = True
        out(proc.stdout[-3000:] + proc.stderr[-3000:])
    if not args.no_compare and proc.returncode == 0:
        from compare_worlds import compare
        start = time.perf_counter()
        newest = world if args.mutate else worlds[-1]  # the changed copy, or the newest source
        problems, summary = compare(newest, restored)
        out(f'compare with {newest.name}: {"MATCH" if not problems else "DIFFERENT"}: {summary} '
            f'({time.perf_counter() - start:.1f} s)')
        for line in problems[:20]:
            out('   ' + line)
        failed |= bool(problems)
        if env_store:
            # What the game folder rules leave out (logs, other saves, caches) is not restored.
            from storeinfo import stored_paths
            newest = max(int(p.stem.rsplit('_', 1)[1]) for p in (env_store / 'snapshots').glob('*_*.json'))
            stored = stored_paths(env_store, newest)
            source = args.environment.resolve()
            start = time.perf_counter()
            problems, summary = compare(source, env_restored, exact=True,
                                        skip=lambda p: p.relative_to(source).as_posix() not in stored)
            out(f'compare with the game folder {args.environment.name}: {"MATCH" if not problems else "DIFFERENT"}: '
                f'{summary}, {len(stored)} paths stored ({time.perf_counter() - start:.1f} s)')
            for line in problems[:20]:
                out('   ' + line)
            failed |= bool(problems)
    if not args.keep:
        shutil.rmtree(work, ignore_errors=True)
    if failed:
        sys.exit(1)

if __name__ == '__main__':
    main()
