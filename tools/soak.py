#!/usr/bin/env python3
"""A long run of backups on a real server with the mod, while the world keeps changing.

A Fabric server with the mod (built for VERSION) runs for --hours, backing up every
--interval minutes on its own schedule (/dragonbackup schedule 0 MINUTES, as a server owner
would set it; --manual starts each backup with /dragonbackup start instead). Between
backups the world is edited (as tools/harness/generate_series.py does: boxes of blocks,
chests, mobs, new areas loaded); the mod validates each backup against its copy of the
world. Every --extreme-every-th round makes large
changes instead: big /fill and /clone boxes, /place structure, a field of TNT, a burst of
random ticks. At the end the store is deep-verified, a sample of snapshots is restored, and
the newest restore is opened on a server again.

    python3 tools/soak.py --hours 8
    python3 tools/soak.py --hours 0.1 --interval 1 --version 1.21.11    # a quick check

Results: OUT/report.json and OUT/report.txt (OUT defaults to tmp/soak/<time>).
"""
from __future__ import annotations

import argparse
import json
import random
import shutil
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from harness.generate_series import Profile, edit_world  # noqa: E402
from harness.server import TestServer, built_fabric_mod_jar, fabric_api_jar_for  # noqa: E402
from harness.world import level_data  # noqa: E402
from java_cli import java_command, java_env  # noqa: E402
import sensitive  # noqa: E402

STRUCTURES = ['village_plains', 'pillager_outpost', 'desert_pyramid', 'igloo', 'shipwreck', 'ruined_portal']


def cli(*args) -> subprocess.CompletedProcess:
    return subprocess.run(java_command() + [str(a) for a in args], env=java_env(), capture_output=True, text=True)


def extreme(server: TestServer, rng: random.Random, center: tuple, y: int, profile: Profile) -> None:
    """Large changes in one go (1.19+ commands; older versions get the fills only)."""
    cx, cz = center
    for _ in range(4):   # boxes of up to 31^3 blocks (a fill allows 32768)
        x, z = cx + rng.randint(-100, 70), cz + rng.randint(-100, 70)
        block = rng.choice(['stone', 'air', 'glass', 'oak_planks', 'water', 'sand'])
        server.command(f'fill {x} {y - 10} {z} {x + 30} {y + 20} {z + 30} minecraft:{block}')
    x, z = cx + rng.randint(-80, 50), cz + rng.randint(-80, 50)
    server.command(f'clone {x} {y - 10} {z} {x + 30} {y + 20} {z + 30} {x + 40} {y - 10} {z + 40}')
    if profile.minor >= 19:
        x, z = cx + rng.randint(-100, 100), cz + rng.randint(-100, 100)
        server.command(f'place structure minecraft:{rng.choice(STRUCTURES)} {x} {y} {z}')
    x, z = cx + rng.randint(-60, 60), cz + rng.randint(-60, 60)
    for i in range(24):  # a field of TNT, fused to go off together
        server.command(f'summon minecraft:tnt {x + (i % 6) * 3} {y + 1} {z + (i // 6) * 3} {{fuse:40}}')
    server.command('gamerule randomTickSpeed 2000')
    time.sleep(8)
    server.command('gamerule randomTickSpeed 3')


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--version', default='1.21.11')
    parser.add_argument('--hours', type=float, default=8)
    parser.add_argument('--interval', type=int, default=3, help='minutes between backups')
    parser.add_argument('--manual', action='store_true', help='start each backup with /dragonbackup start')
    parser.add_argument('--extreme-every', type=int, default=5)
    parser.add_argument('--restores', type=int, default=5, help='snapshots restored at the end besides the newest')
    parser.add_argument('--seed', type=int, default=20261026)
    parser.add_argument('--out', type=Path)
    args = parser.parse_args()
    out = (args.out or REPO / 'tmp' / 'soak' / time.strftime('%Y-%m-%d-%H%M')).resolve()
    out.mkdir(parents=True, exist_ok=True)
    rng = random.Random(args.seed)
    profile = Profile(args.version)
    server = TestServer(out / 'server', args.version, mods=[built_fabric_mod_jar(args.version), fabric_api_jar_for(args.version)],
                        dragonbackup_config=TestServer.engine_config(), memory='3G',
                        # From 1.21.2 an empty server pauses after a minute: no ticks, so
                        # no play time for the schedule and no TNT going off.
                        properties={'pause-when-empty-seconds': '0'})
    rounds = []
    deadline = time.monotonic() + args.hours * 3600
    with server:
        server.command('save-all flush')
        data = level_data(server.world)
        center = (int(data.get('SpawnX', 0)), int(data.get('SpawnZ', 0)))
        surface_y = int(data.get('SpawnY', 72))
        cx, cz = center
        server.command(f'forceload add {cx - 112} {cz - 112} {cx + 111} {cz + 111}')
        if not args.manual:
            mark = server.line_count()
            server.command(f'dragonbackup schedule 0 {args.interval}')
        step = 0
        while time.monotonic() < deadline:
            round_start = time.monotonic()
            big = args.extreme_every > 0 and step % args.extreme_every == args.extreme_every - 1
            if big:
                extreme(server, rng, center, surface_y, profile)
            else:
                edit_world(server, profile, rng, step, surface_y, center)
            started = time.monotonic()
            if args.manual:
                mark = server.line_count()
                server.command('dragonbackup start')
            # A scheduled backup: the first result line after the previous one.
            line = server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=args.interval * 60 * 3 + 1800,
                                       start=mark)
            with server._lock:
                mark = server.lines.index(line, mark) + 1
            result = line
            row = {'round': step, 'extreme': big, 'ok': 'succeeded' in result, 'waited_s': round(time.monotonic() - started, 1),
                   'store_bytes': sum(p.stat().st_size for p in sensitive.files(server.root / 'dragon_backups'))}
            if not row['ok']:
                row['result'] = result[-300:]
            rounds.append(row)
            print(json.dumps(row), flush=True)
            step += 1
            if args.manual:
                time.sleep(max(0.0, args.interval * 60 - (time.monotonic() - round_start)))
    store = server.root / 'dragon_backups' / 'world'
    verify = cli('--store', store, '-q', 'verify', 'all', '--deep')
    numbers = sorted(int(p.stem.rsplit('_', 1)[1]) for p in (store / 'snapshots').glob('*_*.json'))
    picked = sorted(set(rng.sample(numbers[:-1], min(args.restores, len(numbers) - 1)) + numbers[-1:]))
    restores = {}
    for n in picked:
        target = out / f'restored-{n}'
        proc = cli('--store', store, '-q', 'restore', n, target)
        restores[n] = proc.returncode == 0
        if n != numbers[-1]:
            shutil.rmtree(target, ignore_errors=True)
    # The newest restore must open in the game again.
    reopened = False
    newest = out / f'restored-{numbers[-1]}'
    if restores.get(numbers[-1]):
        again = TestServer(out / 'server-again', args.version, loader='vanilla')
        again.prepare()
        shutil.copytree(newest, again.world)
        try:
            with_start = time.monotonic()
            again.start(timeout=1800)
            reopened = True
            again.stop()
            print(f'reopened in {time.monotonic() - with_start:.0f} s')
        except Exception as e:
            print(f'the newest restore did not open: {e}')
        finally:
            again.stop()
    summary = {'version': args.version, 'rounds': len(rounds), 'failed': sum(not r['ok'] for r in rounds),
               'extreme_rounds': sum(r['extreme'] for r in rounds), 'verify_deep_ok': verify.returncode == 0,
               'restores_ok': all(restores.values()), 'restored': sorted(restores), 'newest_reopens': reopened,
               'store_bytes': rounds[-1]['store_bytes'] if rounds else 0,
               'longest_wait_s': max((r['waited_s'] for r in rounds), default=0)}
    (out / 'report.json').write_text(json.dumps({'summary': summary, 'rounds': rounds}, indent=1))
    (out / 'report.txt').write_text(json.dumps(summary, indent=1) + '\n')
    print(json.dumps(summary, indent=1))
    shutil.rmtree(out / 'server-again', ignore_errors=True)
    ok = summary['failed'] == 0 and summary['verify_deep_ok'] and summary['restores_ok'] and reopened
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()
