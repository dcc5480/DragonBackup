#!/usr/bin/env python3
"""A long run of backups on a real server with the mod, while the world keeps changing.

A Fabric server with the mod (built for VERSION) runs for --hours, backing up every
--interval minutes on its own schedule (/dragonbackup schedule 0 MINUTES, as a server owner
would set it; --manual starts each backup with /dragonbackup start instead). Between
backups the world is edited (as tools/harness/generate_series.py does: boxes of blocks,
chests, mobs, new areas loaded); the mod validates each backup against its copy of the
world. Every --extreme-every-th round makes large
changes instead: big /fill and /clone boxes, /place structure, a field of TNT, a burst of
random ticks; each time at the spawn, at a new place up to --roam blocks away (loaded for
the round, generated if new) or at one used before, as changes spread over a world in play. With --players N, N fake players (Carpet's /player, downloaded from Modrinth)
play meanwhile, also while backups run: each round each one travels to a new place (up to
--roam blocks from spawn, so chunks load and generate as around a real player) or back to
an earlier one, then walks, mines and builds there; their player files, statistics and
advancements change as a real player's do. At the end the store is deep-verified, a sample
of snapshots is restored, and the newest restore is opened on a server again.

    python3 tools/soak.py --hours 8 --players 3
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
from harness import fetch  # noqa: E402
from harness.generate_series import Profile, edit_world  # noqa: E402
from harness.server import TestServer, built_fabric_mod_jar, fabric_api_jar_for  # noqa: E402
from harness.world import level_data  # noqa: E402
from java_cli import java_command, java_env  # noqa: E402
import sensitive  # noqa: E402
from storeinfo import diff_savings  # noqa: E402

STRUCTURES = ['village_plains', 'pillager_outpost', 'desert_pyramid', 'igloo', 'shipwreck', 'ruined_portal']


def cli(*args) -> subprocess.CompletedProcess:
    return subprocess.run(java_command() + [str(a) for a in args], env=java_env(), capture_output=True, text=True)


class Sites:
    """Where the large changes go: the spawn, a new place up to roam blocks away, or one used before."""

    def __init__(self, rng: random.Random, spawn: tuple, roam: int, profile: Profile):
        self.rng, self.spawn, self.roam, self.profile = rng, spawn, roam, profile
        self.used = []

    def pick(self) -> tuple:
        r = self.rng.random()
        if r < 0.3 or self.profile.minor < 14:  # forceload (to load a far place) is 1.14.4+
            return self.spawn
        if r < 0.5 and self.used:
            return self.rng.choice(self.used)
        sx, sz = self.spawn
        # On a chunk corner, so that the 256 blocks around it force-loaded are 16 x 16 chunks, /forceload's limit.
        site = ((sx + self.rng.randint(-self.roam, self.roam)) // 16 * 16, (sz + self.rng.randint(-self.roam, self.roam)) // 16 * 16)
        self.used.append(site)
        return site


def extreme_at(server: TestServer, rng: random.Random, site: tuple, spawn: tuple, y: int, profile: Profile) -> None:
    """extreme at site, which is loaded (and generated) for it unless it is the spawn's area."""
    far = site != spawn
    sx, sz = site
    if far:
        reply = server.command(f'forceload add {sx - 128} {sz - 128} {sx + 127} {sz + 127}')
        if reply and 'marked' not in str(reply).lower() and 'force' not in str(reply).lower():
            print(f'  forceload: {reply}', flush=True)
    try:
        extreme(server, rng, site, y, profile, wait_loaded=120 if far else 0)
    finally:
        if far:
            server.command(f'forceload remove {sx - 128} {sz - 128} {sx + 127} {sz + 127}')


def extreme(server: TestServer, rng: random.Random, center: tuple, y: int, profile: Profile, wait_loaded: float = 0) -> None:
    """Large changes in one go (1.19+ commands; older versions get the fills only). With
    wait_loaded, each command is tried again while its area is still loading (a place just
    force-loaded generates for a while)."""
    deadline = time.monotonic() + wait_loaded

    def command(cmd):
        while True:
            reply = server.command(cmd)
            if 'not loaded' not in str(reply) or time.monotonic() > deadline:
                if 'not loaded' in str(reply):
                    print(f'  not loaded in time: {cmd}', flush=True)
                return reply
            time.sleep(2)

    cx, cz = center
    for _ in range(4):   # boxes of up to 31^3 blocks (a fill allows 32768)
        x, z = cx + rng.randint(-100, 70), cz + rng.randint(-100, 70)
        block = rng.choice(['stone', 'air', 'glass', 'oak_planks', 'water', 'sand'])
        command(f'fill {x} {y - 10} {z} {x + 30} {y + 20} {z + 30} minecraft:{block}')
    x, z = cx + rng.randint(-80, 50), cz + rng.randint(-80, 50)
    command(f'clone {x} {y - 10} {z} {x + 30} {y + 20} {z + 30} {x + 40} {y - 10} {z + 40}')
    if profile.minor >= 19:
        x, z = cx + rng.randint(-100, 100), cz + rng.randint(-100, 100)
        command(f'place structure minecraft:{rng.choice(STRUCTURES)} {x} {y} {z}')
    x, z = cx + rng.randint(-60, 60), cz + rng.randint(-60, 60)
    for i in range(24):  # a field of TNT, fused to go off together
        server.command(f'summon minecraft:tnt {x + (i % 6) * 3} {y + 1} {z + (i // 6) * 3} {{fuse:40}}')
    server.command('gamerule randomTickSpeed 2000')
    time.sleep(8)
    server.command('gamerule randomTickSpeed 3')


class Players:
    """Carpet fake players that roam, walk, mine and build between (and during) backups."""

    def __init__(self, server: TestServer, rng: random.Random, count: int, center: tuple, y: int, roam: int):
        self.server, self.rng, self.center, self.y, self.roam = server, rng, center, y, roam
        self.names = [f'soakbot{i}' for i in range(count)]
        self.visited = [center]
        cx, cz = center
        for i, name in enumerate(self.names):
            server.command(f'player {name} spawn at {cx + 4 * i} {y + 2} {cz} facing 0 0 in minecraft:overworld in survival')
        time.sleep(3)
        for name in self.names:
            for item in ('minecraft:cobblestone', 'minecraft:oak_planks', 'minecraft:torch'):
                server.command(f'give {name} {item} 64')
            server.command(f'give {name} minecraft:diamond_pickaxe 1')

    def round(self) -> None:
        for name in self.names:
            self.server.command(f'player {name} stop')
            if self.rng.random() < 0.6 or len(self.visited) == 1:
                cx, cz = self.center
                x, z = cx + self.rng.randint(-self.roam, self.roam), cz + self.rng.randint(-self.roam, self.roam)
                self.visited.append((x, z))
            else:
                x, z = self.rng.choice(self.visited)
            # Spread the players at their target place; teleporting high lets them land on the surface.
            self.server.command(f'spreadplayers {x} {z} 0 8 false {name}')
            self.server.command(f'player {name} look {self.rng.randint(-180, 180)} {self.rng.randint(10, 60)}')
            self.server.command(f'player {name} hotbar {self.rng.randint(1, 4)}')
            self.server.command(f'player {name} move forward')
            self.server.command(f'player {name} sprint' if self.rng.random() < 0.5 else f'player {name} unsprint')
            self.server.command(f'player {name} jump interval 30')
            self.server.command(f'player {name} attack continuous')
            self.server.command(f'player {name} use interval 15')
            self.server.command(f'player {name} turn {self.rng.choice(["left", "right"])}')


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--version', default='1.21.11')
    parser.add_argument('--hours', type=float, default=8)
    parser.add_argument('--interval', type=int, default=3, help='minutes between backups')
    parser.add_argument('--manual', action='store_true', help='start each backup with /dragonbackup start')
    parser.add_argument('--extreme-every', type=int, default=5)
    parser.add_argument('--restores', type=int, default=5, help='snapshots restored at the end besides the newest')
    parser.add_argument('--seed', type=int, default=20261026)
    parser.add_argument('--players', type=int, default=0, help='fake players (Carpet) roaming and building')
    parser.add_argument('--backup-threads', type=int, default=0,
                        help="the mod's backupThreads (0: its default); each backup's lag is in the store's private/logs/lag.log")
    parser.add_argument('--roam', type=int, default=1500,
                        help='how far from spawn the players travel, and large changes go (blocks)')
    parser.add_argument('--out', type=Path)
    parser.add_argument('--lag-log', type=Path, help="also copy the store's lag.log (each backup's ticks) here")
    args = parser.parse_args()
    out = (args.out or REPO / 'tmp' / 'soak' / time.strftime('%Y-%m-%d-%H%M')).resolve()
    out.mkdir(parents=True, exist_ok=True)
    rng = random.Random(args.seed)
    profile = Profile(args.version)
    mods = [built_fabric_mod_jar(args.version), fabric_api_jar_for(args.version)]
    if args.players:
        mods.append(fetch.modrinth_file('carpet', fetch.modrinth_newest('carpet', args.version)))
    server = TestServer(out / 'server', args.version, mods=mods,
                        dragonbackup_config=TestServer.engine_config(skipIfNobodyPlayed=False, **({'backupThreads': args.backup_threads} if args.backup_threads else {})),
                        memory='4G' if args.players else '3G',
                        # From 1.21.2 an empty server pauses after a minute: no ticks, so
                        # no play time for the schedule and no TNT going off.
                        properties={'pause-when-empty-seconds': '0', 'view-distance': '8', 'simulation-distance': '6'})
    rounds = []
    deadline = time.monotonic() + args.hours * 3600
    with server:
        server.command('save-all flush')
        data = level_data(server.world)
        center = (int(data.get('SpawnX', 0)), int(data.get('SpawnZ', 0)))
        surface_y = int(data.get('SpawnY', 72))
        cx, cz = center
        server.command(f'forceload add {cx - 112} {cz - 112} {cx + 111} {cz + 111}')
        players = Players(server, rng, args.players, center, surface_y, args.roam) if args.players else None
        sites = Sites(rng, center, args.roam, profile)
        if not args.manual:
            mark = server.line_count()
            server.command(f'dragonbackup schedule 0 {args.interval}')
        step = 0
        while time.monotonic() < deadline:
            round_start = time.monotonic()
            big = args.extreme_every > 0 and step % args.extreme_every == args.extreme_every - 1
            site = None
            if big:
                site = sites.pick()
                extreme_at(server, rng, site, center, surface_y, profile)
            else:
                edit_world(server, profile, rng, step, surface_y, center)
            if players:
                players.round()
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
            row = {'round': step, 'extreme': big, 'site': site, 'ok': 'succeeded' in result, 'waited_s': round(time.monotonic() - started, 1),
                   'store_bytes': sum(p.stat().st_size for p in sensitive.files(server.root / 'dragon_backups')),
                   'region_files': sum(1 for _ in server.world.rglob('*.mca'))}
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
    summary = {'version': args.version, 'players': args.players, 'rounds': len(rounds), 'failed': sum(not r['ok'] for r in rounds),
               'extreme_rounds': sum(r['extreme'] for r in rounds), 'verify_deep_ok': verify.returncode == 0,
               'restores_ok': all(restores.values()), 'restored': sorted(restores), 'newest_reopens': reopened,
               'store_bytes': rounds[-1]['store_bytes'] if rounds else 0,
               'region_files': rounds[-1]['region_files'] if rounds else 0,
               'longest_wait_s': max((r['waited_s'] for r in rounds), default=0),
               **diff_savings(store)}
    (out / 'report.json').write_text(json.dumps({'summary': summary, 'rounds': rounds}, indent=1))
    lag = store / 'private' / 'logs' / 'lag.log'
    if args.lag_log and lag.exists():
        shutil.copy2(lag, args.lag_log)
    (out / 'report.txt').write_text(json.dumps(summary, indent=1) + '\n')
    print(json.dumps(summary, indent=1))
    shutil.rmtree(out / 'server-again', ignore_errors=True)
    ok = summary['failed'] == 0 and summary['verify_deep_ok'] and summary['restores_ok'] and reopened
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()
