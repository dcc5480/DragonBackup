#!/usr/bin/env python3
"""Generate sequential sample-world snapshots by playing a real server with scripted edits.

Each step applies deterministic, gameplay-like changes over RCON (building and digging
with varied blocks, chests with items, spawning and removing tagged mobs, loading new
areas, letting time pass so mobs move), then flushes the world and copies it as the
next snapshot. Output: Sample Worlds/Generated/<version>/gen-<i>/ (not in git).

    python3 tools/harness/generate_series.py 1.21.11 --snapshots 8
    python3 tools/harness/generate_series.py 1.14.1 1.16.5 --snapshots 8
    python3 tools/harness/generate_series.py 1.21.11 --snapshots 32 --name long
    python3 tools/harness/generate_series.py 1.21.11 --snapshots 1 --name medium --radius 42

--radius N (1.14 and later) generates every chunk within N chunks of the spawn before the
first edits, as a pregenerator would: a square of 2N+1 chunks a side, plus a border of about
13 chunks the game leaves part-made (1.21.11, 42: 90 MB in 2 minutes; 180: 1.3 GB in 25
minutes; 320: 3.7 GB in 75 minutes). The worlds tools/samples.py falls back to for its roles are made so. The same seed gives the same terrain, but not the same bytes:
chunks are generated on several threads, in an order that varies, and so are mobs and the
times saved in each chunk, so tests take sizes and counts from the world they get.

At least 4 snapshots are needed before any chunk has a diff-on-a-diff in the jump
layout (diff n uses base n - lowbit(n): 1->0, 2->0, 3->2), and 8 for three layers.
"""
from __future__ import annotations

import argparse
import collections
import random
import shutil
import subprocess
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


def pregeneration_squares(center: tuple, radius: int) -> list:
    """Squares (x0, z0, x1, z1, in chunks, inclusive) of at most 16x16 chunks, what one
    /forceload takes, that together cover every chunk within radius chunks of center (a
    chunk), nearest first."""
    cx, cz = center
    squares = [(cx + x0, cz + z0, cx + min(x0 + 15, radius), cz + min(z0 + 15, radius))
               for x0 in range(-radius, radius + 1, 16) for z0 in range(-radius, radius + 1, 16)]
    return sorted(squares, key=lambda s: max(abs(s[0] + s[2] - 2 * cx), abs(s[1] + s[3] - 2 * cz)))


def pregenerate(command, center_block: tuple, radius: int, in_flight: int = 8, save_every: int = 16,
                stall_seconds: float = 300, flush_arg: str = ' flush') -> int:
    """Generates every chunk within radius chunks of center_block: forceloads a few squares at a
    time (the server generates them on its own threads) and asks for each chunk with a test that
    changes nothing until the server has it loaded in full, then lets the square go. Every
    save_every squares let go it saves with flush_arg (save-all flush answers once the chunks
    are on the disk), so the chunks let go are written and dropped from memory before more are
    made: a plain save-all only queues them, and on a slow disk the queue outgrew a 4 GB heap
    (Linux, 2026-12-20). Returns the number of chunks."""
    pending = collections.deque(pregeneration_squares((center_block[0] >> 4, center_block[1] >> 4), radius))
    total = (2 * radius + 1) ** 2
    active, done, released = [], 0, 0
    started = last_change = last_print = time.monotonic()
    while pending or active:
        while pending and len(active) < in_flight:
            x0, z0, x1, z1 = square = pending.popleft()
            command(f'forceload add {x0 * 16} {z0 * 16} {x1 * 16 + 15} {z1 * 16 + 15}')
            active.append((square, {(x, z) for x in range(x0, x1 + 1) for z in range(z0, z1 + 1)}))
        for square, waiting in list(active):
            for x, z in sorted(waiting):  # up to the first not loaded yet: fewer commands while it works
                if 'not loaded' in command(f'execute if block {x * 16} 64 {z * 16} minecraft:air').lower():
                    break
                waiting.discard((x, z))
                done += 1
                last_change = time.monotonic()
            if not waiting:
                x0, z0, x1, z1 = square
                command(f'forceload remove {x0 * 16} {z0 * 16} {x1 * 16 + 15} {z1 * 16 + 15}')
                active.remove((square, waiting))
                released += 1
                if released % save_every == 0:
                    command('save-all' + flush_arg)
                    last_change = time.monotonic()  # writing what was generated is progress too
        now = time.monotonic()
        if now - last_change > stall_seconds:
            raise RuntimeError(f'pregeneration stalled: {done} of {total} chunks after {now - started:.0f} s')
        if now - last_print > 15:
            print(f'  pregenerated {done} of {total} chunks ({done / (now - started):.0f} a second)', flush=True)
            last_print = now
        if active:
            time.sleep(0.5)
    print(f'  pregenerated {total} chunks in {time.monotonic() - started:.0f} s', flush=True)
    return total


def heap_info(server: TestServer) -> None:
    """The stuck server's heap (jcmd GC.heap_info beside its java) into harness-heap.txt."""
    try:
        java = Path(server.java())
        jcmd = next((j for j in (java.parent / name for name in ('jcmd', 'jcmd.exe')) if j.exists()), None)
        if jcmd is None or server.process is None or server.process.poll() is not None:
            return
        p = subprocess.run([str(jcmd), str(server.process.pid), 'GC.heap_info'], capture_output=True, text=True, timeout=60)
        (server.root / 'harness-heap.txt').write_text(p.stdout + p.stderr, encoding='utf-8', errors='replace')
    except (OSError, subprocess.SubprocessError, RuntimeError):
        pass


def snapshot(server: TestServer, profile: Profile, dest: Path):
    server.command('save-off')
    server.command('save-all' + profile.flush_arg)
    time.sleep(2 if profile.flush_arg else 5)
    if dest.exists():
        shutil.rmtree(dest)
    shutil.copytree(server.world, dest, ignore=shutil.ignore_patterns('session.lock'))
    server.command('save-on')


def generate(mc_version: str, snapshots: int, name: str, seed: int, keep_server: bool = False,
             extra_properties: dict | None = None, radius: int = 0):
    profile = Profile(mc_version)
    if radius and not profile.has_forceload:
        raise SystemExit(f'{mc_version}: --radius needs /forceload (1.14 and later)')
    out = OUT / mc_version / name
    out.mkdir(parents=True, exist_ok=True)
    rng = random.Random(f'{mc_version}:{name}:{seed}')
    with tempfile.TemporaryDirectory(prefix='dragonbackup-gen-') as tmp:
      try:
        # 1.21.2+ servers stop ticking 60 s after the last player leaves, which also stops
        # unloading chunks: a pregeneration ran out of memory so. Older versions ignore the key.
        # Without sync-chunk-writes (1.16+, on by default) each chunk's write does not wait for
        # the disk: on a hard disk a save of 4,096 chunks took 12 minutes, past the RCON timeout.
        props = {'level-seed': str(seed), 'spawn-protection': '0', 'pause-when-empty-seconds': '0',
                 'sync-chunk-writes': 'false',
                 **(extra_properties or {})}
        # A pregeneration logs the server's garbage collections: a run that stalls then shows
        # whether its heap was full (Java 9+ servers; older ones have no -Xlog).
        gc_log = ['-Xlog:gc:file=harness-gc.log:uptime'] if radius and profile.minor >= 17 else []
        server = TestServer(Path(tmp) / 'server', mc_version, loader='vanilla', properties=props,
                            memory='4G' if radius else '2G', jvm_args=gc_log)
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
            if radius:
                try:
                    pregenerate(raw_command, center, radius, flush_arg=profile.flush_arg)
                except (OSError, RuntimeError):  # a command not answered (TimeoutError), or a stall
                    server.thread_dump()
                    heap_info(server)
                    raise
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
        for name in ('harness-threads.txt', 'harness-heap.txt', 'harness-gc.log'):
            extra = Path(tmp) / 'server' / name
            if extra.exists():
                shutil.copy2(extra, out / f'failed-{name}')
                print(f'saved {out / f"failed-{name}"}')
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
    parser.add_argument('--radius', type=int, default=0, metavar='CHUNKS',
                        help='generate every chunk within CHUNKS of the spawn first (1.14+)')
    parser.add_argument('--missing', action='store_true', help='only versions whose last snapshot is not there yet')
    args = parser.parse_args()
    for version in args.versions:
        if args.missing and (OUT / version / args.name / f'gen-{args.snapshots - 1}').is_dir():
            print(f'{version}: already there')
            continue
        extra = dict(item.split('=', 1) for item in args.property)
        path = generate(version, args.snapshots, args.name, args.seed, extra_properties=extra, radius=args.radius)
        print(f'{version}: {args.snapshots} snapshots in {path}')


if __name__ == '__main__':
    main()
