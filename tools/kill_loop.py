"""Kills Dragon Backup at random moments, over and over, and checks that nothing is lost
(python3 tools/kill_loop.py engine|server|singleplayer --rounds N).

engine: the command-line engine is killed (SIGKILL; TerminateProcess on Windows) at a random
moment of a backup, restore, delete or remove (with the database rebuilt afterwards). After
each kill: the store must pass verify --deep, list only whole snapshots (a backup killed
before it finished is not listed; a deleted snapshot is either whole or gone; a remove cut
short may have finished only some snapshots, which the next whole one completes), and take the
next command; every few rounds and at the end, each snapshot is restored and compared exactly
with the world it was made from. The worlds are a generated series (Sample Worlds/Generated),
each snapshot's region files repeated under other coordinates to make a world of about 100 MB,
so most kills land in the work and not in Java's start.

server, singleplayer: a Fabric dedicated server, or a singleplayer game driven by the test
autopilot (a window opens), on the medium-1.21.11 world (about 90 MB) Sample Worlds/samples.json
names, or the one generate_series.py pregenerates for that role, if this machine has either
(tools/samples.py), else on a world the server generates.
Each round writes a new token into the world (a marker block and a file) and into the game
folder (a file in config/ and one in a folder of its own), then backs up, restores the world
or restores the environment, and kills at a random moment: the game's JVM alone (its engine
goes on as an orphan), the whole process tree, or, once the game has exited, the restore
helper swapping the folders. The game is then started again (it must open the world, any cut
short swap finished or put back) and closed, and both stores must pass verify --deep; the
world must hold either its token from before or the restored snapshot's, never a mix of the
two (block against file), and the same for the game folder (config/ against the other
folder).

engine --power (macOS): the store and the restores are on a disk image, and each kill also cuts
the disk's power: the process serving the image is killed, so what the disk had not yet
written for good is lost, as when a computer loses power (data flushed with F_FULLFSYNC
survives; after a plain fsync it does not). Half the commands that ran whole also lose power
right after they end ("the backup said it succeeded, then the power went"). The checks are
the same: no listed snapshot may be lost, or come back partly.

On a failure the store (or game folder) is kept in --work for a look, and the exit code is 1.
"""
import argparse
import json
import os
import random
import signal
import shutil
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from compare_worlds import compare  # noqa: E402
from java_cli import cli, java_command, java_env  # noqa: E402
import samples  # noqa: E402

REPO = Path(__file__).resolve().parents[1]
SERIES = REPO / 'Sample Worlds' / 'Generated' / '1.21.11' / 'series'
EXTRA = 'kill-loop-extra.txt'  # in every source world; "remove" takes it out of the snapshots


def tiled_series(series: Path, work: Path, tiles: int) -> list:
    """Each world of the series with its region files also under tiles-1 other coordinates."""
    worlds = []
    for src in sorted(series.glob('gen-*'), key=lambda p: int(p.name.split('-')[1])):
        dest = work / 'sources' / src.name
        shutil.copytree(src, dest)
        for region in list(dest.rglob('r.*.*.mca')):
            _, x, z, _ = region.name.split('.')
            for t in range(1, tiles):
                shutil.copy2(region, region.with_name(f'r.{int(x) + 100 * t}.{z}.mca'))
        (dest / EXTRA).write_text(src.name)
        worlds.append(dest)
    return worlds


def snapshots(store: Path) -> dict:
    """{version: source name} of the snapshots the store lists (the source is in the note)."""
    proc = cli('--store', store, 'list', '--json')
    if proc.returncode != 0:
        raise RuntimeError(f'list failed: {proc.stderr.strip()}')
    data = json.loads(proc.stdout)
    entries = data['snapshots'] if isinstance(data, dict) else data
    return {int(e['version']): e.get('note') or '' for e in entries}


class PowerDisk:
    """A disk image whose power can be cut: killing the process that serves it drops what it has
    not written to the image file yet (macOS)."""

    def __init__(self, work: Path, size: str = '4g'):
        self.image, self.mount = work / 'disk.sparseimage', work / 'disk'
        subprocess.run(['hdiutil', 'create', '-size', size, '-type', 'SPARSE', '-fs', 'APFS', '-volname', 'POWER',
                        '-quiet', str(self.image.with_suffix(''))], check=True)
        self.attach()

    def attach(self):
        self.mount.mkdir(exist_ok=True)
        subprocess.run(['hdiutil', 'attach', '-nobrowse', '-mountpoint', str(self.mount), str(self.image), '-quiet'],
                       check=True)

    def helper(self) -> int:
        import plistlib
        info = plistlib.loads(subprocess.run(['hdiutil', 'info', '-plist'], capture_output=True, check=True).stdout)
        pids = [i['hdid-pid'] for i in info['images'] if Path(i['image-path']).resolve() == self.image.resolve()]

        def alive(pid):
            try:
                os.kill(pid, 0)
                return True
            except ProcessLookupError:
                return False
        # The image can stay listed under the helper a cut killed (macOS 14): the one running.
        return next(pid for pid in reversed(pids) if alive(pid))

    def cut(self):
        """Power lost: the disk goes away mid-write; then it is attached again (as at the next boot)."""
        os.kill(self.helper(), signal.SIGKILL)
        deadline = time.monotonic() + 30
        while os.path.ismount(self.mount) and time.monotonic() < deadline:
            time.sleep(0.2)
        self.attach()

    def detach(self):
        subprocess.run(['hdiutil', 'detach', '-force', str(self.mount), '-quiet'], capture_output=True)


class Loop:
    def __init__(self, work: Path, worlds: list, seed: int, disk: PowerDisk = None):
        self.work, self.worlds, self.disk = work, worlds, disk
        self.store = (disk.mount if disk else work) / 'store'
        self.cuts_after = 0
        self.random = random.Random(seed)
        self.durations = {}
        self.has_extra = {}  # snapshot version -> whether it holds EXTRA
        self.removing = set()  # snapshots a cut-short "remove" left with EXTRA: the next backup or edit takes it out
        self.next_source = 0
        self.kills = self.completed = 0

    def run_killed(self, op: str, args: list) -> tuple:
        """Runs the engine; kills it at a random moment of the time the operation took when it
        last ran whole, or lets it finish. Returns (killed, exit code, output)."""
        typical = self.durations.get(op)
        # A quarter run whole, so the store grows and every operation meets a store of several snapshots.
        whole = typical is None or self.random.random() < 0.25
        delay = None if whole else self.random.uniform(0.05, 1.0) * typical
        started = time.monotonic()
        proc = subprocess.Popen([*java_command(), '-q', *map(str, args)], stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, env=java_env())
        try:
            out, _ = proc.communicate(timeout=delay)
            self.durations[op] = time.monotonic() - started
            self.completed += 1
            if self.disk and self.random.random() < 0.5:
                self.disk.cut()  # it said it was done; the power goes right after
                self.cuts_after += 1
            return False, proc.returncode, out
        except subprocess.TimeoutExpired:
            if self.disk:
                os.kill(proc.pid, signal.SIGKILL)  # the computer and its disk stop together
                self.disk.cut()
            proc.kill()
            out, _ = proc.communicate()
            self.kills += 1
            return True, None, out

    def round(self, n: int) -> str:
        before = snapshots(self.store) if self.store.exists() else {}
        choices = ['backup'] * 4 + ['restore'] * 2 + (['delete'] if len(before) > 2 else []) + ['remove']
        op = self.random.choice(choices) if before else 'backup'
        if op == 'backup':
            source = self.worlds[self.next_source % len(self.worlds)]
            args = ['--store', self.store, 'backup', source, '--no-environment', '--note', source.name, '--keep-free', '0']
        elif op == 'restore':
            out = (self.disk.mount if self.disk else self.work) / 'restore-target'
            shutil.rmtree(out, ignore_errors=True)
            args = ['--store', self.store, 'restore', str(self.random.choice(sorted(before))), out, '--keep-free', '0']
        elif op == 'delete':
            args = ['--store', self.store, 'delete', str(self.random.choice(sorted(before)[:-1]))]
        else:
            args = ['--store', self.store, 'remove', '--path', EXTRA]
        killed, code, out = self.run_killed(op, args)
        if not killed and code != 0:
            raise AssertionError(f'{op} failed without being killed (exit {code}): {out.strip()[-800:]}')
        if op == 'backup' and not killed:
            self.next_source += 1

        # The store after it: whole, and listing only whole snapshots.
        proc = cli('--store', self.store, 'verify', 'all', '--deep')
        if proc.returncode != 0:
            raise AssertionError(f'verify --deep failed after {op} ({"killed" if killed else "whole"}): '
                                 f'{(proc.stdout + proc.stderr).strip()[-1500:]}')
        after = snapshots(self.store)
        added, gone = set(after) - set(before), set(before) - set(after)
        allowed_added = 1 if op == 'backup' else 0
        allowed_gone = 1 if op == 'delete' else 0
        if len(added) > allowed_added or len(gone) > allowed_gone:
            raise AssertionError(f'{op}: snapshots added {sorted(added)}, gone {sorted(gone)}')
        if not killed and (len(added), len(gone)) != (allowed_added, allowed_gone):
            # It ran whole and said so: what it did must last (with --power, the power may have gone right after).
            raise AssertionError(f'{op} ran whole, but snapshots added {sorted(added)}, gone {sorted(gone)}')
        if op == 'backup' and killed and added:
            self.next_source += 1  # it finished just before the kill
        for version in added:
            self.has_extra[version] = True  # every source world holds it
        for version in gone:
            del self.has_extra[version]
        self.removing &= set(after)
        if op in ('backup', 'delete') and self.removing:
            # The engine finishes a remove cut short before the backup or edit after it, in every
            # snapshot it named; one killed before it had recorded what it would do is not finished.
            left = {v for v in self.removing if self.extra_in(v)}
            if not killed and left and left != self.removing:
                raise AssertionError(f'{op}: a remove cut short was finished in part: {EXTRA} is still in {sorted(left)}')
            for version in self.removing - left:
                self.has_extra[version] = False
            self.removing = left if killed else set()
        if op == 'remove':
            # Cut short, it may have finished some snapshots and not others (the store stays
            # consistent, and running it again finishes it, as java-engine.md says); whole, none
            # may hold the file. A snapshot that did not hold it never gets it back.
            now = {v: self.extra_in(v) for v in after}
            back = [v for v in after if now[v] and not self.has_extra[v]]
            if back:
                raise AssertionError(f'remove ({"killed" if killed else "whole"}): {EXTRA} came back in snapshots {back}')
            if not killed and any(now.values()):
                raise AssertionError(f'remove ran whole but {EXTRA} is still in {[v for v in after if now[v]]}')
            self.has_extra = now
            self.removing = {v for v in after if now[v]} if killed else set()
        return f'{op:8} {"killed" if killed else "whole ":6} snapshots {len(after)}'

    def extra_in(self, version: int) -> bool:
        out = self.work / 'extra-check'
        shutil.rmtree(out, ignore_errors=True)
        proc = cli('--store', self.store, 'restore-files', str(version), out, '--path', EXTRA, '--keep-free', '0')
        shutil.rmtree(out, ignore_errors=True)
        return proc.returncode == 0

    def check_restores(self, label: str):
        """Every snapshot restored and compared exactly with its source world."""
        sources = {w.name: w for w in self.worlds}
        listed = snapshots(self.store)
        for version, note in sorted(listed.items()):
            out = self.work / 'check'
            shutil.rmtree(out, ignore_errors=True)
            proc = cli('--store', self.store, 'restore', str(version), out, '--keep-free', '0')
            if proc.returncode != 0:
                raise AssertionError(f'{label}: restoring snapshot {version} failed: {proc.stderr.strip()[-800:]}')
            if (out / EXTRA).exists() != self.has_extra[version]:
                raise AssertionError(f'{label}: snapshot {version} should {"" if self.has_extra[version] else "not "}'
                                     f'hold {EXTRA}')
            (out / EXTRA).unlink(missing_ok=True)
            problems, _ = compare(sources[note], out, exact=True, skip=lambda p: p.name == EXTRA)
            if problems:
                raise AssertionError(f'{label}: snapshot {version} ({note}) differs: {problems[:5]}')
        shutil.rmtree(self.work / 'check', ignore_errors=True)


def engine(args) -> int:
    work = args.work.resolve()
    if os.path.ismount(work / 'disk'):  # left by a failed --power run
        subprocess.run(['hdiutil', 'detach', '-force', str(work / 'disk'), '-quiet'], capture_output=True)
    shutil.rmtree(work, ignore_errors=True)
    work.mkdir(parents=True, exist_ok=True)  # Finder may write .DS_Store while it is removed
    if not args.series.is_dir():
        print(f'missing {args.series} (the generated series)')
        return 2
    if args.power and sys.platform != 'darwin':
        print('--power needs macOS (disk images through hdiutil)')
        return 2
    worlds = tiled_series(args.series, work, args.tiles)
    size = sum(p.stat().st_size for p in worlds[0].rglob('*') if p.is_file()) / 1e6
    print(f'{len(worlds)} source worlds of about {size:.0f} MB; seed {args.seed}', flush=True)
    disk = PowerDisk(work) if args.power else None
    loop = Loop(work, worlds, args.seed, disk)
    started = time.monotonic()
    try:
        for n in range(1, args.rounds + 1):
            line = loop.round(n)
            print(f'round {n:3}: {line}', flush=True)
            if n % args.check_every == 0:
                loop.check_restores(f'round {n}')
        loop.check_restores('end')
    except AssertionError as e:
        print(f'FAILED: {e}\nthe store is kept in {loop.store}' + (f' (on {disk.image})' if disk else ''))
        return 1
    power = f' (each with the power cut, and {loop.cuts_after} more cuts right after a command)' if disk else ''
    print(f'OK: {args.rounds} rounds, {loop.kills} kills{power}, {loop.completed} commands ran whole, '
          f'{len(snapshots(loop.store))} snapshots at the end, all restored exactly '
          f'({(time.monotonic() - started) / 60:.1f} min)')
    if disk:
        disk.detach()
    shutil.rmtree(work, ignore_errors=True)
    return 0


# -- server ------------------------------------------------------------------------------

BLOCKS = ['gold_block', 'diamond_block', 'emerald_block', 'iron_block', 'lapis_block', 'redstone_block',
          'coal_block', 'copper_block', 'quartz_block', 'netherite_block']
MARKER = (3, 100, 3)
OWN_WORLD = samples.world('medium-1.21.11')[0]  # Sample Worlds/samples.json (tools/samples.py), else a generated world


def processes_mentioning(text: str) -> list:
    """PIDs of the processes whose command line holds text (the engine and helpers of one test server)."""
    if os.name == 'nt':
        # Not PowerShell itself ($PID), whose own command line holds the text too.
        script = ("Get-CimInstance Win32_Process | Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -and "
                  "$_.CommandLine.Contains('" + text.replace("'", "''") + "') -and -not $_.CommandLine.Contains('kill_loop.py') }"
                  " | ForEach-Object { $_.ProcessId }")
        out = subprocess.run(['powershell', '-NoProfile', '-Command', script], capture_output=True, text=True).stdout
        return [int(x) for x in out.split() if x.isdigit() and int(x) != os.getpid()]
    out = subprocess.run(['ps', '-axww', '-o', 'pid=,command='], capture_output=True, text=True).stdout
    pids = []
    for line in out.splitlines():
        pid, _, command = line.strip().partition(' ')
        if text in command and 'kill_loop.py' not in command and int(pid) != os.getpid():
            pids.append(int(pid))
    return pids


def kill_pid(pid: int):
    if os.name == 'nt':
        subprocess.run(['taskkill', '/F', '/PID', str(pid)], capture_output=True)
    else:
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass


def wait_until_gone(text: str, timeout: float = 600) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not processes_mentioning(text):
            return True
        time.sleep(1)
    return False


class ServerGame:
    """A Fabric dedicated server, as the loop drives it."""
    kind = 'server'

    def __init__(self, work: Path, mc_version: str):
        from harness.server import TestServer, built_fabric_mod_jar, fabric_api_jar_for
        self.game = TestServer(work / 'server', mc_version,
                               mods=[built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)],
                               dragonbackup_config=TestServer.engine_config())
        self.root, self.world = self.game.root, self.game.world

    def prepare(self, world_source):
        self.game.prepare()
        if world_source:
            shutil.rmtree(self.world, ignore_errors=True)
            shutil.copytree(world_source, self.world, ignore=shutil.ignore_patterns('session.lock'))

    def start(self):
        self.game.start()

    def command(self, text: str) -> int:
        mark = self.game.line_count()
        self.game.command(text)
        return mark

    def wait_log(self, pattern: str, timeout: float, start: int) -> str:
        return self.game.wait_for_log(pattern, timeout=timeout, start=start)

    def running(self) -> bool:
        return self.game.process is not None and self.game.process.poll() is None

    def wait_exit(self, timeout: float):
        self.game.wait_for_exit(timeout)

    def stop(self):
        self.game.stop()

    def save(self):
        """Everything the world holds, on the disk."""
        mark = self.command('save-all flush')
        self.wait_log(r'Saved the game', 120, mark)

    def jvm_pid(self):
        return self.game.process.pid

    def kill_tree(self):
        from harness import fetch
        fetch.kill_tree(self.game.process.pid)

    def restore_done(self, mark: int, op: str):
        """After a restore left whole: the server stops and the swap ends."""
        from harness.server import wait_for_restore_state
        self.game.wait_for_exit(900)
        state = wait_for_restore_state(self.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        if state['status'] != 'swapped':
            raise AssertionError(f'{op} without a kill ended {state["status"]}')


class ClientGame:
    """A Fabric singleplayer client with the test autopilot (a game window opens)."""
    kind = 'singleplayer'
    WORLD = 'KillTest'

    def __init__(self, work: Path, mc_version: str):
        from harness.client import TestClient, built_autopilot_jar
        from harness.server import TestServer, built_fabric_mod_jar, fabric_api_jar_for
        self.mc_version = mc_version
        self.game = TestClient(work / 'client', mc_version,
                               [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version),
                                built_autopilot_jar(mc_version)], dragonbackup_config=TestServer.engine_config())
        self.root = self.game.root
        self.world = self.game.saves / self.WORLD
        self.work = work

    def prepare(self, world_source):
        from harness.client import install_world
        from harness.server import TestServer
        self.game.prepare()
        if not world_source:
            gen = TestServer(self.work / 'gen', self.mc_version, loader='vanilla')
            with gen:
                pass
            world_source = gen.world
        install_world(world_source, self.game.saves, self.WORLD, cheats=True)

    def start(self):
        self.game.start()
        self.game.open_world(self.WORLD)

    def command(self, text: str) -> int:
        return self.game.command(text)

    def save(self):
        """Everything the world holds, on the disk: singleplayer has no save-all, and the save of
        leaving the world waits for its chunks' writes."""
        self.game.leave_world()
        self.game.open_world(self.WORLD)

    def wait_log(self, pattern: str, timeout: float, start: int) -> str:
        return self.game.wait_log(pattern, timeout=timeout, start=start)

    def running(self) -> bool:
        return self.game.process is not None and self.game.process.poll() is None

    def wait_exit(self, timeout: float):
        self.game.wait_exit(timeout)

    def stop(self):
        if self.running():
            try:
                self.game.leave_world()
            except Exception:
                pass
        self.game.quit()

    def jvm_pid(self):
        """The game's JVM (a child of the launcher), else the launcher."""
        pids = [pid for pid in processes_mentioning(str(self.root)) if pid != self.game.process.pid
                and pid in processes_mentioning('KnotClient')]
        return pids[0] if pids else self.game.process.pid

    def kill_tree(self):
        from harness.client import kill_process_group
        kill_process_group(self.game.process)

    def restore_done(self, mark: int, op: str):
        """After a restore left whole: a world restore swaps and reopens the world in the same
        game; an environment restore quits the game and a helper swaps."""
        if op == 'restore':
            self.game.wait_log(r'Deferred restore swap completed', timeout=900, start=mark)
            self.game.wait_log(r'\[Autopilot\] event joined', timeout=300, start=mark)
        else:
            self.game.wait_exit(900)
            from harness.server import wait_for_restore_state
            state = wait_for_restore_state(self.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
            if state['status'] != 'swapped':
                raise AssertionError(f'{op} without a kill ended {state["status"]}')


class GameLoop:
    def __init__(self, game, seed: int):
        self.game = game
        self.root = game.root
        self.random = random.Random(seed)
        self.token = 0
        self.world_tokens, self.env_tokens = {}, {}  # snapshot version -> token of what it holds
        self.durations = {}
        self.kills = self.completed = 0

    @property
    def stores(self):
        dragon = self.root / 'dragon_backups'
        envs = sorted((dragon / '_environments').glob('*/store.db')) if (dragon / '_environments').exists() else []
        return dragon / self.game.world.name, envs[0].parent if envs else None

    def set_token(self):
        """A new token everywhere: the marker block and a file in the world, a file in config/
        and one in a folder of its own in the game folder (the environment)."""
        self.token += 1
        x, y, z = MARKER
        self.game.command('forceload add 0 0')
        self.game.command(f'setblock {x} {y} {z} minecraft:{BLOCKS[self.token % len(BLOCKS)]}')
        (self.game.world / 'killmark.txt').write_text(str(self.token))
        (self.root / 'config' / 'killmark.txt').write_text(str(self.token))
        (self.root / 'killdata').mkdir(exist_ok=True)
        (self.root / 'killdata' / 'killmark.txt').write_text(str(self.token))
        self.game.save()  # the block on the disk with the file before anything can be killed

    def world_token(self):
        from harness.world import block_at
        x, y, z = MARKER
        block = block_at(self.game.world, x, y, z)
        mark = self.game.world / 'killmark.txt'
        file_token = int(mark.read_text()) if mark.exists() else None
        name = block.split(':')[1] if block else None
        return file_token, (BLOCKS.index(name) if name in BLOCKS else None)

    def env_token(self):
        return [int(f.read_text()) if f.exists() else None
                for f in (self.root / 'config' / 'killmark.txt', self.root / 'killdata' / 'killmark.txt')]

    def record_new_snapshots(self):
        for store, tokens in zip(self.stores, (self.world_tokens, self.env_tokens)):
            if store is not None and (store / 'store.db').exists():
                for version in snapshots(store):
                    tokens.setdefault(version, self.token)

    def kill(self, how: str):
        self.kills += 1
        if how == 'jvm':
            kill_pid(self.game.jvm_pid())
        else:
            self.game.kill_tree()
        deadline = time.monotonic() + 60
        while self.game.running() and time.monotonic() < deadline:
            time.sleep(0.2)
        if self.game.running():
            self.game.kill_tree()  # the launcher of a killed client JVM

    def act(self) -> str:
        """One action, killed at a random moment of its usual time or left to finish."""
        have, env_have = sorted(self.world_tokens), sorted(self.env_tokens)
        op = self.random.choice(['backup'] * 2 + (['restore'] * 2 if have else []) + (['env-restore'] if env_have else []))
        typical = self.durations.get(op)
        whole = typical is None or self.random.random() < 0.25
        how = self.random.choice(['jvm', 'tree'])
        started = time.monotonic()
        self.before = self.token
        self.target = None
        if op == 'backup':
            mark = self.game.command('dragonbackup start')
        else:
            self.target = ('world', self.random.choice(have)) if op == 'restore' else ('env', self.random.choice(env_have))
            self.game.command(f'dragonbackup restore {"env " if op == "env-restore" else ""}{self.target[1]}')
            mark = self.game.command('dragonbackup restore confirm')
        if whole:
            if op == 'backup':
                result = self.game.wait_log(r'Backup (succeeded|failed)|Backup task failed', 900, mark)
                if 'succeeded' not in result:
                    raise AssertionError(f'backup failed without a kill: {result}')
            else:
                self.game.restore_done(mark, op)
            self.durations[op] = time.monotonic() - started
            self.completed += 1
            return f'{op:11} whole'
        delay = self.random.uniform(0.0, 1.0) * typical
        deadline = started + delay
        while time.monotonic() < deadline and self.game.running():
            time.sleep(0.05)
        helpers = processes_mentioning('complete-restore-swap')
        if self.game.running():
            self.kill(how)
            return f'{op:11} killed ({how}) after {delay:.1f} s'
        if helpers:  # the game is gone: kill the helper swapping the folders
            for pid in helpers:
                kill_pid(pid)
            self.kills += 1
            return f'{op:11} helper killed after {delay:.1f} s'
        return f'{op:11} ended by itself before the kill ({delay:.1f} s)'

    def check(self, label: str):
        """After an action: no engine or helper left, the game starts and opens the world, and
        the world and the environment are each wholly as before or wholly the restored
        snapshot's."""
        if self.game.running():
            self.game.stop()  # after an action that ran whole
        if not wait_until_gone(str(self.root)):
            raise AssertionError(f'{label}: an engine or helper of this game was still running after 10 minutes')
        self.game.start()
        self.game.stop()  # (stopping saves)
        file_token, block_token = self.world_token()
        allowed = {self.before} | ({self.world_tokens[self.target[1]]} if self.target and self.target[0] == 'world' else set())
        if file_token not in allowed:
            raise AssertionError(f'{label}: the world holds token {file_token}, expected one of {sorted(allowed)}')
        if block_token is not None and block_token != file_token % len(BLOCKS):
            raise AssertionError(f'{label}: the world is mixed: its marker block says {block_token}, its file {file_token}')
        env = self.env_token()
        if env[0] != env[1]:
            raise AssertionError(f'{label}: the game folder is mixed: config/ says {env[0]}, killdata/ says {env[1]}')
        allowed_env = {self.before} | ({self.env_tokens[self.target[1]]} if self.target and self.target[0] == 'env' else set())
        if env[0] not in allowed_env:
            raise AssertionError(f'{label}: the environment holds token {env[0]}, expected one of {sorted(allowed_env)}')
        for store in self.stores:
            if store is not None and (store / 'store.db').exists():
                proc = cli('--store', store, 'verify', 'all', '--deep')
                if proc.returncode != 0:
                    raise AssertionError(f'{label}: verify --deep failed for {store.name}: '
                                         f'{(proc.stdout + proc.stderr).strip()[-1000:]}')
        self.token = max(self.token, file_token, env[0])  # a restore may have brought back an older one


def game_mode(args) -> int:
    work = args.work.resolve()
    shutil.rmtree(work, ignore_errors=True)
    work.mkdir(parents=True, exist_ok=True)
    game = (ServerGame if args.mode == 'server' else ClientGame)(work, args.mc_version)
    own = OWN_WORLD if OWN_WORLD and args.mc_version == '1.21.11' else None
    game.prepare(own)  # a world of 90 MB: backups and restores long enough to kill inside
    loop = GameLoop(game, args.seed)
    print(f'Fabric {args.mc_version} {game.kind}, world {"of 90 MB" if own else "generated"}; seed {args.seed}', flush=True)
    started = time.monotonic()
    try:
        for n in range(1, args.rounds + 1):
            game.start()
            loop.set_token()
            loop.record_new_snapshots()
            line = loop.act()
            loop.check(f'round {n}')
            loop.record_new_snapshots()
            print(f'round {n:3}: {line}', flush=True)
    except AssertionError as e:
        print(f'FAILED: {e}\nthe game folder is kept in {loop.root}')
        return 1
    finally:
        if game.running():
            game.stop()
    print(f'OK: {args.rounds} rounds, {loop.kills} kills, {loop.completed} actions ran whole '
          f'({(time.monotonic() - started) / 60:.1f} min)')
    shutil.rmtree(work, ignore_errors=True)
    return 0

def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest='mode', required=True)
    e = sub.add_parser('engine', help='kill the command-line engine')
    e.add_argument('--rounds', type=int, default=60)
    e.add_argument('--check-every', type=int, default=10)
    e.add_argument('--tiles', type=int, default=25)
    e.add_argument('--series', type=Path, default=SERIES)
    e.add_argument('--seed', type=int, default=int(time.time()))
    e.add_argument('--work', type=Path, default=REPO / 'tmp' / 'kill-loop')
    e.add_argument('--power', action='store_true', help='also cut the power of the disk holding the store (macOS)')
    for mode, what in (('server', 'a Fabric server'), ('singleplayer', 'a Fabric singleplayer game (opens a window)')):
        v = sub.add_parser(mode, help=f'kill {what}, its engine and its restore helper')
        v.add_argument('--rounds', type=int, default=20 if mode == 'server' else 10)
        v.add_argument('--mc-version', default='1.21.11')
        v.add_argument('--seed', type=int, default=int(time.time()))
        v.add_argument('--work', type=Path, default=REPO / 'tmp' / f'kill-loop-{mode}')
    args = parser.parse_args()
    sys.exit(engine(args) if args.mode == 'engine' else game_mode(args))


if __name__ == '__main__':
    main()
