#!/usr/bin/env python3
"""Generate sequential sample-world snapshots by playing a real server with scripted edits.

Each step applies deterministic, gameplay-like changes over RCON (building and digging
with varied blocks, chests with items, spawning and removing tagged mobs, loading new
areas, letting time pass so mobs move), then flushes the world and copies it as the
next snapshot. Output: Sample Worlds/Generated/<version>/gen-<i>/ (not in git).

    python3 tools/harness/generate_series.py 1.21.11 --snapshots 8
    python3 tools/harness/generate_series.py 1.14.1 1.16.5 --snapshots 8
    python3 tools/harness/generate_series.py 1.21.11 --snapshots 32 --name long

At least 4 snapshots are needed before any chunk has a diff-on-a-diff in the jump
layout (diff n uses base n - lowbit(n): 1->0, 2->0, 3->2), and 8 for three layers.
"""
from __future__ import annotations

import argparse
import random
import shutil
import sys
import tempfile
import time
from pathlib import Path

if __package__ in (None, ''):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from harness.server import REPO, TestServer
    from harness.world import level_data
else:
    from .server import REPO, TestServer
    from .world import level_data

OUT = REPO / 'Sample Worlds' / 'Generated'

BLOCKS_MODERN = ['stone', 'oak_planks', 'cobblestone', 'glass', 'bricks', 'white_wool', 'red_wool',
                 'gold_block', 'iron_block', 'bookshelf', 'glowstone', 'sandstone', 'oak_log',
                 'redstone_block', 'quartz_block', 'dirt', 'gravel', 'torch']
BLOCKS_LEGACY = ['stone', 'planks', 'cobblestone', 'glass', 'brick_block', 'wool', 'gold_block',
                 'iron_block', 'bookshelf', 'glowstone', 'sandstone', 'log', 'redstone_block',
                 'quartz_block', 'dirt', 'gravel']
MOBS_MODERN = ['pig', 'cow', 'sheep', 'chicken', 'villager', 'armor_stand']
MOBS_LEGACY = ['Pig', 'Cow', 'Sheep', 'Chicken', 'Villager']
ITEMS = ['diamond', 'iron_ingot', 'bread', 'apple', 'coal', 'stick']


def parse_version(v: str):
    from harness.fetch import release
    return release(v)


class Profile:
    """Version-specific command syntax."""

    def __init__(self, mc_version: str):
        self.minor, self.patch = parse_version(mc_version)
        self.modern_ids = self.minor >= 13          # flattened block ids, new NBT/command syntax
        self.has_fill = self.minor >= 8
        self.has_entity_selector = self.minor >= 8  # @e
        self.has_forceload = self.minor >= 14
        self.new_selector = self.minor >= 13        # [limit=,sort=] instead of [c=]
        self.item_command = 'item' if self.minor >= 17 else ('replaceitem' if self.minor >= 13 else 'replaceitem_old')
        self.flush_arg = ' flush' if self.minor >= 13 else ''

    def block(self, name: str) -> str:
        return f'minecraft:{name}'

    def mob(self, name: str) -> str:
        if self.minor >= 11:
            return f'minecraft:{name.lower()}' if not self.modern_ids else f'minecraft:{name}'
        return name

    def summon(self, mob: str, x: float, y: float, z: float, tag: str) -> str:
        if self.minor >= 11:
            return f'summon {self.mob(mob)} {x} {y} {z} {{Tags:["{tag}"],PersistenceRequired:1b}}'
        if self.minor >= 8:
            return f'summon {mob} {x} {y} {z} {{Tags:["{tag}"],PersistenceRequired:1b}}'
        return f'summon {mob} {x} {y} {z} {{PersistenceRequired:1b,CustomName:"{tag}"}}'

    def kill_one(self, tag: str) -> str | None:
        if not self.has_entity_selector:
            return None
        if self.new_selector:
            return f'kill @e[tag={tag},limit=1,sort=random]'
        return f'kill @e[tag={tag},c=1]'

    def put_item(self, x: int, y: int, z: int, slot: int, item: str, count: int) -> str:
        if self.item_command == 'item':
            return f'item replace block {x} {y} {z} container.{slot} with minecraft:{item} {count}'
        if self.item_command == 'replaceitem':
            return f'replaceitem block {x} {y} {z} container.{slot} minecraft:{item} {count}'
        return f'replaceitem block {x} {y} {z} slot.container.{slot} minecraft:{item} {count}'


def edit_world(server: TestServer, profile: Profile, rng: random.Random, step: int, surface_y: int,
               center: tuple = (0, 0)):
    if profile.minor < 7:
        # Before 1.7 there is no /setblock, /fill or /summon: rely on the loaded spawn
        # chunks changing on their own (mobs wandering, grass and crops, weather, time).
        server.command(f'time add {rng.randint(2000, 12000)}')
        if step % 2:
            server.command('toggledownfall')
        time.sleep(rng.uniform(15, 25))
        return
    blocks = BLOCKS_MODERN if profile.modern_ids else BLOCKS_LEGACY
    mobs = MOBS_MODERN if profile.modern_ids else MOBS_LEGACY
    # Area centered on spawn; new areas are loaded as the series progresses.
    radius = min(24 + step * 8, 116)
    if not profile.has_forceload:
        radius = min(radius, 90)  # stay inside always-loaded spawn chunks
    ox, oz = center

    def pos():
        return ox + rng.randint(-radius, radius), oz + rng.randint(-radius, radius)

    for _ in range(rng.randint(4, 8)):  # build / dig boxes with varied blocks
        x, z = pos()
        y = surface_y + rng.randint(-6, 12)
        dx, dy, dz = rng.randint(0, 3), rng.randint(0, 3), rng.randint(0, 3)
        block = 'air' if rng.random() < 0.25 else rng.choice(blocks)
        if profile.has_fill:
            server.command(f'fill {x} {y} {z} {x + dx} {y + dy} {z + dz} {profile.block(block)}')
        else:
            for ix in range(dx + 1):
                for iz in range(dz + 1):
                    server.command(f'setblock {x + ix} {y} {z + iz} {profile.block(block)}')

    for _ in range(rng.randint(1, 2)):  # chests with items (block entities)
        (x, z), y = pos(), surface_y + rng.randint(1, 6)
        server.command(f'setblock {x} {y} {z} {profile.block("chest")}')
        if profile.minor >= 9:
            for slot in rng.sample(range(27), rng.randint(1, 5)):
                server.command(profile.put_item(x, y, z, slot, rng.choice(ITEMS), rng.randint(1, 64)))

    for _ in range(rng.randint(2, 5)):  # spawn mobs (entities with UUIDs)
        x, z = pos()
        x, z = x + 0.5, z + 0.5
        server.command(profile.summon(rng.choice(mobs), x, surface_y + 20, z, 'mcbgen'))
    kill = profile.kill_one('mcbgen')
    if kill and step > 0:
        for _ in range(rng.randint(0, 2)):  # remove some (list removals)
            server.command(kill)

    server.command(f'time add {rng.randint(200, 2000)}')
    if step % 3 == 2:
        server.command('weather rain' if step % 2 else 'weather clear')
    time.sleep(rng.uniform(2, 5))  # let mobs wander and the world tick


def snapshot(server: TestServer, profile: Profile, dest: Path):
    server.command('save-off')
    server.command('save-all' + profile.flush_arg)
    time.sleep(2 if profile.flush_arg else 5)
    if dest.exists():
        shutil.rmtree(dest)
    shutil.copytree(server.world, dest, ignore=shutil.ignore_patterns('session.lock'))
    server.command('save-on')


def generate(mc_version: str, snapshots: int, name: str, seed: int, keep_server: bool = False,
             extra_properties: dict | None = None):
    profile = Profile(mc_version)
    out = OUT / mc_version / name
    out.mkdir(parents=True, exist_ok=True)
    rng = random.Random(f'{mc_version}:{name}:{seed}')
    with tempfile.TemporaryDirectory(prefix='dragonbackup-gen-') as tmp:
      try:
        props = {'level-seed': str(seed), 'spawn-protection': '0', **(extra_properties or {})}
        server = TestServer(Path(tmp) / 'server', mc_version, loader='vanilla', properties=props)
        with server:
            errors = []
            raw_command = server.command

            def checked(cmd):
                response = raw_command(cmd)
                lowered = response.lower()
                if any(word in lowered for word in ('unknown', 'incorrect', 'expected', 'invalid', 'usage:',
                                                    'could not', 'cannot', 'not loaded', 'no entity')):
                    errors.append(f'{cmd} -> {response.strip()[:120]}')
                return response

            server.command = checked
            raw_command('save-all' + profile.flush_arg)  # older versions write level.dat on first save
            deadline = time.monotonic() + 60
            while not (server.world / 'level.dat').exists() and time.monotonic() < deadline:
                time.sleep(0.5)
            data = level_data(server.world)
            center = (int(data.get('SpawnX', 0)), int(data.get('SpawnZ', 0)))
            surface_y = int(data.get('SpawnY', 70 if profile.minor < 18 else 72))
            if profile.has_forceload:
                # Keep the whole edit area loaded (recent versions keep few spawn chunks).
                reach = min(24 + snapshots * 8 + 4, 120)  # /forceload allows at most 256 chunks
                # In 128-block squares (64 chunks) so old world generators answer within the RCON timeout.
                cx0, cz0 = center
                for x0 in range(-reach, reach + 1, 128):
                    for z0 in range(-reach, reach + 1, 128):
                        raw_command(f'forceload add {cx0 + x0} {cz0 + z0} {cx0 + min(x0 + 127, reach)} {cz0 + min(z0 + 127, reach)}')
            for step in range(snapshots):
                edit_world(server, profile, rng, step, surface_y, center)
                snapshot(server, profile, out / f'gen-{step}')
                print(f'{mc_version}: snapshot {step} written ({len(errors)} command errors so far)', flush=True)
            for line in errors[:15]:
                print('   ', line)
      except Exception:
        log = Path(tmp) / 'server' / 'harness-server.log'
        if log.exists():
            shutil.copy2(log, out / 'failed-server.log')
            print(f'server log saved to {out / "failed-server.log"}')
        raise
      if keep_server:
          shutil.copytree(Path(tmp) / 'server', out / 'server-dir', dirs_exist_ok=True)
    return out


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('versions', nargs='+')
    parser.add_argument('--snapshots', type=int, default=8)
    parser.add_argument('--name', default='series')
    parser.add_argument('--seed', type=int, default=20260929)
    parser.add_argument('--property', action='append', default=[], metavar='KEY=VALUE',
                        help='extra server.properties entry, e.g. region-file-compression=lz4')
    parser.add_argument('--missing', action='store_true', help='only versions whose last snapshot is not there yet')
    args = parser.parse_args()
    for version in args.versions:
        if args.missing and (OUT / version / args.name / f'gen-{args.snapshots - 1}').is_dir():
            print(f'{version}: already there')
            continue
        extra = dict(item.split('=', 1) for item in args.property)
        path = generate(version, args.snapshots, args.name, args.seed, extra_properties=extra)
        print(f'{version}: {args.snapshots} snapshots in {path}')


if __name__ == '__main__':
    main()
