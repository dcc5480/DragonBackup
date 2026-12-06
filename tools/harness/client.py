"""Run a real Minecraft client with the DragonBackup mod and drive singleplayer via the autopilot.

The client is launched with portablemc (offline account, shared download cache in
$DRAGONBACKUP_HARNESS_CACHE/portablemc). The test-only autopilot mod
(test-mods/autopilot-fabric) opens worlds, types commands as the player and leaves or
quits on request; everything else is read from the client log and the world files.
A game window opens while a test runs.
"""
from __future__ import annotations

import atexit
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import List, Optional, Sequence

from . import fetch
from .server import REPO, exit_text, project_jar

from mcdata.nbt import Byte, decompress_nbt_container, compress_nbt_container, parse_nbt, serialize_nbt

AUTOPILOT_PROJECT = REPO / 'test-mods' / 'autopilot-fabric'
_live_process_groups: set = set()


def kill_process_group(process: subprocess.Popen) -> None:
    """Kill a harness-started process and everything it spawned (the game JVM)."""
    fetch.kill_tree(process.pid)
    _live_process_groups.discard(process.pid)
    try:
        process.wait(timeout=30)
    except subprocess.TimeoutExpired:
        pass


@atexit.register
def _kill_leftover_games() -> None:
    for pgid in list(_live_process_groups):
        fetch.kill_tree(pgid)


def built_autopilot_jar(mc_version: str) -> Path:
    """Build (if needed) the autopilot for mc_version using the Fabric CI matrix settings (the
    build of the target whose jar runs mc_version; it accepts any Minecraft version, since the
    mod next to it enforces the real range)."""
    sys.path.insert(0, str(REPO / 'tools'))
    from build_fabric_matrix import PROPS, fabric_matrix
    from .server import fabric_runtime_versions
    mc_version = fabric_runtime_versions().get(mc_version, mc_version)
    entry = next(e for e in fabric_matrix() if e['mc_version'] == mc_version)
    jar = AUTOPILOT_PROJECT / 'build' / 'libs' / f'dragonbackup-autopilot-0.1.0-mc.{mc_version}.jar'
    cmd = [fetch.gradlew(AUTOPILOT_PROJECT), *fetch.gradle_args(), 'build', '--no-daemon', '-q', f'-Pminecraft_version={mc_version}']
    cmd += [f'-P{key}={entry[key]}' for key in PROPS[1:] if key != 'fabric_version']
    subprocess.run(cmd, cwd=AUTOPILOT_PROJECT, check=True, stdout=subprocess.DEVNULL)
    return jar


def built_forge_legacy_autopilot_jar(mc_version: str) -> Path:
    """Build the Forge 1.5.2 / 1.6.4 autopilot (forge-legacy's autopilotJar task)."""
    project = REPO / 'forge-legacy'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(), 'autopilotJar', '--no-daemon', '-q', f'-Pmc_version={mc_version}'], cwd=project,
                   check=True, stdout=subprocess.DEVNULL)
    return project / 'build' / 'libs' / f'dragonbackup-autopilot-forge-{mc_version.replace(".", "")}.jar'


def built_neoforge_autopilot_jar(mc_version: str) -> Path:
    """Build the NeoForge autopilot for mc_version (versions from the NeoForge CI matrix; a
    tested version gets its target's autopilot)."""
    from .server import neoforge_runtime_versions, neoforge_targets
    mc_version = neoforge_runtime_versions().get(mc_version, (mc_version,))[0]
    entry = neoforge_targets()[mc_version]
    project = REPO / 'test-mods' / 'autopilot-neoforge'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(entry['java_release']), 'build', '--no-daemon', '-q', f'-Pminecraft_version={mc_version}',
                    f"-Pneo_version={entry['neo_version']}", f"-Pjava_release={entry['java_release']}"],
                   cwd=project, check=True, stdout=subprocess.DEVNULL)
    return project / 'build' / 'libs' / f'dragonbackup-autopilot-neoforge-{mc_version}-0.1.0.jar'


def built_forge_modern_autopilot_jar(mc_version: str) -> Path:
    """Build the Forge autopilot for mc_version (versions from the Forge CI matrix; forge-1165 and
    forge-1202 build it from the same sources). It is built for the version it runs on, since
    sending commands changed within the forge-modern jars' ranges (the other projects build
    their jar's own version's)."""
    from .server import forge_modern_runtime_versions, forge_modern_targets, gradle_env
    target, build = forge_modern_runtime_versions().get(mc_version, (mc_version, None))
    entry = forge_modern_targets()[target]
    if 'project' in entry:
        project = REPO / entry['project']
        subprocess.run([fetch.gradlew(project), *fetch.gradle_args(entry['java_release']), 'autopilotJar', '--no-daemon', '-q', f'-Pminecraft_version={target}',
                        f"-Pforge_version={entry['forge_version']}", f"-Pjava_release={entry['java_release']}"],
                       cwd=project, env=gradle_env(entry), check=True, stdout=subprocess.DEVNULL)
        return project / 'build' / 'libs' / f'dragonbackup-autopilot-forge-{target}-0.1.0.jar'
    project = REPO / 'test-mods' / 'autopilot-forge-modern'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(entry['java_release']), 'build', '--no-daemon', '-q', f'-Pminecraft_version={mc_version}',
                    f"-Pforge_version={build or entry['forge_version']}", f"-Pjava_release={entry['java_release']}"],
                   cwd=project, check=True, stdout=subprocess.DEVNULL)
    return project / 'build' / 'libs' / f'dragonbackup-autopilot-forge-{mc_version}-0.1.0.jar'


def built_forge_1710_autopilot_jar() -> Path:
    project = REPO / 'test-mods' / 'autopilot-forge-1710'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(), 'build', '--no-daemon', '-q'], cwd=project, check=True, stdout=subprocess.DEVNULL)
    return project_jar(project, 'dragonbackup-autopilot-forge-1710')


def built_forge_1102_autopilot_jar(mc_version: str = '1.10.2') -> Path:
    """The Forge 1.10.2 or 1.8.9 autopilot (Unimined on Gradle 8, so Java 21)."""
    from .server import gradle_env
    project = REPO / 'test-mods' / 'autopilot-forge-1102'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(), 'build', '--no-daemon', '-q', f'-Pmc_version={mc_version}'], cwd=project, check=True,
                   stdout=subprocess.DEVNULL, env=gradle_env({'gradle_java': '21'}))
    tag = mc_version.replace('.', '')
    return project_jar(project, f'dragonbackup-autopilot-forge-{tag}')


def built_forge_1122_autopilot_jar() -> Path:
    project = REPO / 'test-mods' / 'autopilot-forge-1122'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(), 'build', '--no-daemon', '-q'], cwd=project, check=True, stdout=subprocess.DEVNULL)
    return project_jar(project, 'dragonbackup-autopilot-forge-1122')


def install_world(source: Path, saves: Path, name: str, cheats: bool = True) -> Path:
    """Copy a world into a client's saves directory, optionally enabling cheats."""
    dest = saves / name
    if dest.exists():
        shutil.rmtree(dest)
    shutil.copytree(source, dest, ignore=shutil.ignore_patterns('session.lock'))
    level = dest / 'level.dat'
    raw, container = decompress_nbt_container(level.read_bytes())
    root_name, root = parse_nbt(raw, compressed=False)
    root['Data']['allowCommands'] = Byte(1 if cheats else 0)
    root['Data']['LevelName'] = name
    level.write_bytes(compress_nbt_container(serialize_nbt(root_name, root, compress=False), container))
    return dest



# portablemc's default JVM arguments but its heap (-Xmx2G), kept when a client sets its own.
PORTABLEMC_GC_ARGS = ['-XX:+UnlockExperimentalVMOptions', '-XX:+UseG1GC', '-XX:G1NewSizePercent=20',
                      '-XX:G1ReservePercent=20', '-XX:MaxGCPauseMillis=50', '-XX:G1HeapRegionSize=32M']


# portablemc's own lines ("[  OK  ] Loaded version ...", "[  ..  ] Download: ..."), before the game's.
PORTABLEMC_STATUS = re.compile(r'\[ *(\.\.|OK|WARN|FAILED|INFO) *\] ')


def jar_states(folders) -> dict:
    """Size and modification time (ns) of every jar under folders, by path."""
    states = {}
    for folder in folders:
        for root, _, names in os.walk(folder):
            for name in names:
                if name.endswith('.jar'):
                    path = os.path.join(root, name)
                    try:
                        st = os.stat(path)
                    except OSError:
                        continue
                    states[path] = (st.st_size, st.st_mtime_ns)
    return states


def jar_changes(before: dict, after: dict, launched: float) -> list:
    """The jars that changed between two jar_states, each with when (seconds after launch)."""
    changes = []
    for path in sorted(set(before) | set(after)):
        old, new = before.get(path), after.get(path)
        if old == new:
            continue
        if new is None:
            changes.append(f'deleted: {path}')
        else:
            when = new[1] / 1e9 - launched
            changes.append(f'{"added" if old is None else "changed"} {when:+.0f} s after launch: {path}'
                           + (f' ({old[0]} -> {new[0]} bytes)' if old else f' ({new[0]} bytes)'))
    return changes


class ScreenLockedError(RuntimeError):
    """A client that cannot start while the screen is locked (see TestClient.start)."""


def screen_locked() -> bool:
    """Whether the macOS screen is locked (CGSSessionScreenIsLocked in the session)."""
    try:
        out = subprocess.run(['ioreg', '-n', 'Root', '-d1', '-a'], capture_output=True, text=True, timeout=10).stdout
    except (OSError, subprocess.SubprocessError):
        return False
    return re.search(r'<key>CGSSessionScreenIsLocked</key>\s*<true/>', out) is not None


def stuck_game_clients() -> list:
    """PIDs of macOS game clients stuck exiting (ps state U and E: a hung LWJGL 2 client that
    was killed). They ignore even kill -9, only a logout or restart clears them, and while one
    is there new LWJGL 2 clients can hang creating their window, with the screen unlocked too."""
    try:
        out = subprocess.run(['ps', '-axwwo', 'pid=,stat=,command='], capture_output=True, text=True, timeout=10).stdout
    except (OSError, subprocess.SubprocessError):
        return []
    stuck = []
    for line in out.splitlines():
        parts = line.split(None, 2)
        if len(parts) == 3 and 'U' in parts[1] and 'E' in parts[1] and '/java' in parts[2] and '-Djava.library.path=' in parts[2]:
            stuck.append(int(parts[0]))
    return stuck

class TestClient:
    """A throwaway game directory plus the running client process."""

    __test__ = False  # not a pytest test class

    def __init__(self, root: Path, mc_version: str, mods: Sequence[Path],
                 dragonbackup_config: Optional[dict] = None, loader_version: Optional[str] = None,
                 username: str = 'Tester', loader: str = 'fabric', memory: Optional[str] = None):
        self.root = Path(root)
        self.memory = memory  # the game's heap (-Xmx, say '6G'); None: portablemc's default (2G)
        self.mc_version = mc_version
        self.mods = [Path(m) for m in mods]
        self.dragonbackup_config = dragonbackup_config
        self.loader_version = loader_version
        self.username = username
        self.loader = loader
        if loader == 'forge' and loader_version is None:
            from .server import forge_modern_runtime_versions
            entry = forge_modern_runtime_versions().get(mc_version)
            self.loader_version = f"{mc_version}-{entry[1]}" if entry else None
        self.home: Optional[Path] = None
        if loader == 'forge' and mc_version == '1.5.2':
            # FML 1.5.2 sets up its folder (mods, config, saves) before the launcher's game
            # folder applies, where the game keeps it by default: the user's own. Here that
            # default is the game folder, under a home of its own (APPDATA on Windows).
            self.home = self.root
            self.root = self.home / {'Darwin': 'Library/Application Support/minecraft'}.get(platform.system(), '.minecraft')
        self.process: Optional[subprocess.Popen] = None
        self.lines: List[str] = []
        self._lock = threading.Lock()
        self._request_id = 0

    @property
    def saves(self) -> Path:
        return self.root / 'saves'

    def prepare(self) -> None:
        (self.root / 'mods').mkdir(parents=True, exist_ok=True)
        (self.root / 'autopilot').mkdir(exist_ok=True)
        self.saves.mkdir(exist_ok=True)
        for mod in self.mods:
            shutil.copy2(mod, self.root / 'mods' / mod.name)
        if self.loader == 'forge' and self.mc_version == '1.5.2':
            # FML downloads it from a server long gone; the legacy fixer handles its libraries.
            (self.root / 'lib').mkdir(exist_ok=True)
            shutil.copy2(fetch.fml_152_deobfuscation_data(), self.root / 'lib' / 'deobfuscation_data_1.5.2.zip')
        if self.dragonbackup_config is not None:
            config_dir = self.root / 'config' / 'dragonbackup'
            config_dir.mkdir(parents=True, exist_ok=True)
            (config_dir / 'dragonbackup.json').write_text(json.dumps(self.dragonbackup_config, indent=2))
        # Skip the first-run accessibility/narrator screens where possible.
        (self.root / 'options.txt').write_text('onboardAccessibility:false\nnarrator:0\npauseOnLostFocus:false\n')

    # Failures before the client is ready that are worth relaunching for: download
    # hiccups in portablemc, and a known vanilla 1.14 chunk-render race on joining.
    TRANSIENT_START_FAILURES = re.compile(r'Connection reset|OS error happened|No route to host|timed out|'
                                          r'Tesselating block in world|Playing level event')

    def start(self, timeout: float = 1800, server: Optional[tuple] = None, attempts: int = 3,
              until: Optional[str] = None) -> None:
        """Launch the client (relaunching on transient failures); with server=(host, port)
        it connects straight to that server (the autopilot reports 'event joined'), or
        waits for the log line until matches instead (a server that turns it away)."""
        if platform.system() == 'Darwin' and fetch.release(self.mc_version) < (13, 0) and screen_locked():
            # An LWJGL 2 client hangs creating its window while the screen is locked, and a
            # hung one cannot be killed (only a logout clears it): refuse instead.
            raise ScreenLockedError(f'the screen is locked: a {self.mc_version} client (LWJGL 2) would hang starting')
        if platform.system() == 'Darwin' and fetch.release(self.mc_version) < (13, 0) and stuck_game_clients():
            raise ScreenLockedError(f'game clients stuck exiting (pids {stuck_game_clients()}; only a logout or restart'
                                    f' clears them): a {self.mc_version} client (LWJGL 2) could hang starting')
        for attempt in range(attempts):
            try:
                return self._start_once(timeout, server, until)
            except (RuntimeError, TimeoutError) as e:
                if isinstance(e, TimeoutError):
                    self.thread_dump()  # where a game that never got ready is stuck
                with self._lock:
                    transient = any(self.TRANSIENT_START_FAILURES.search(l) for l in self.lines)
                # Also on a timeout: a game left running slows every later one down.
                kill_process_group(self.process)
                if not transient or attempt == attempts - 1:
                    raise
                time.sleep(5)

    def _start_once(self, timeout: float, server: Optional[tuple], until: Optional[str] = None) -> None:
        major = fetch.required_java(self.mc_version)
        java = (major == 8 and fetch.legacy_client_java()) or fetch.java_for(major)
        self._java = java
        if platform.system() == 'Darwin' and not (6, 0) <= fetch.release(self.mc_version) < (8, 0) \
                and fetch.release(self.mc_version) < (13, 0):
            # 1.6 and 1.7 need the flag: without it, LWJGL 2.9.0 can crash creating their window.
            java = fetch.lwjgl2_java(java)
        if self.loader == 'forge':
            version = f'forge:{self.loader_version or self.mc_version}'
        elif self.loader == 'neoforge':
            from .server import neoforge_runtime_versions
            version = f"neoforge:{self.loader_version or neoforge_runtime_versions()[self.mc_version][1]}"
        else:
            # The loader named, so portablemc needs no network to start a game it has (it
            # otherwise asks Fabric for the newest loader each time, and fails offline).
            version = f'fabric:{self.mc_version}:{self.loader_version or fetch.fabric_loader_version(self.mc_version)}'
        cmd = fetch.portablemc_command(self.mc_version) + ['--main-dir', str(fetch.CACHE / 'portablemc'),
               '--work-dir', str(self.root), 'start', version, '-u', self.username,
               '--jvm', str(java), '--resolution', '854x480']
        cmd += fetch.portablemc_start_options(self.mc_version, self.loader)
        jvm_args = []  # --jvm-args replaces portablemc's own (its heap among them)
        if self.memory:
            jvm_args += [f'-Xmx{self.memory}', *PORTABLEMC_GC_ARGS]
        if self.loader == 'forge' and self.mc_version in ('1.5.2', '1.6.4'):
            # portablemc's copy of the client jar has no Mojang signature, which FML's
            # tamper check for these versions rejects; FML's own flag skips that check.
            jvm_args.append('-Dfml.ignoreInvalidMinecraftCertificates=true')
            if self.home and platform.system() != 'Windows':
                jvm_args.append(f'-Duser.home={self.home}')
        if jvm_args:
            cmd += ['--jvm-args=' + ' '.join(jvm_args)]
        # A 1.14 client given --server joins while it still loads its block models, and
        # crashes rendering blocks without one (every time on slower machines): it joins
        # from the title screen instead, once loading is done.
        join_from_title = server is not None and self.loader == 'fabric' and fetch.release(self.mc_version) < (15, 0)
        if server is not None and not join_from_title:
            cmd += ['-s', str(server[0]), '-p', str(server[1])]
        with self._lock:
            self.lines = []
        # A new autopilot instance must not replay the previous session's last request.
        (self.root / 'autopilot' / 'request.txt').unlink(missing_ok=True)
        log = open(self.root / 'harness-client.log', 'a', encoding='utf-8', errors='replace')
        previous_log = self._latest_log_identity()
        # Own process group: portablemc starts the game as a child process, and cleanup
        # must kill that too (killing only portablemc leaves an orphaned game window).
        env = dict(os.environ, APPDATA=str(self.home)) if self.home and platform.system() == 'Windows' else None
        # The jars a client may load, as they are now: a game that later cannot find classes of
        # its own (seen on Linux) is then checked for a jar changed under it (_note_jar_changes).
        # Taken again at the game's first line, past what portablemc installs (after --lean).
        self._jars_at_launch, self._launched_at = jar_states(self._jar_folders()), time.time()
        self.process = subprocess.Popen(cmd, cwd=self.root, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                        text=True, encoding='utf-8', errors='replace', bufsize=1, start_new_session=True)
        if platform.system() == 'Darwin':
            # Keep the display awake while the client runs, so an idle screen does not lock
            # under it (see start); caffeinate ends with the process it watches.
            subprocess.Popen(['caffeinate', '-dims', '-w', str(self.process.pid)],
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        _live_process_groups.add(self.process.pid)

        def pump(process=self.process):
            game_started = False
            for line in process.stdout:
                log.write(line)
                log.flush()
                if not game_started and line.strip() and not PORTABLEMC_STATUS.match(line):
                    game_started = True
                    self._jars_at_launch, self._launched_at = jar_states(self._jar_folders()), time.time()
                with self._lock:
                    self.lines.append(line.rstrip('\n'))
            log.close()
            process.stdout.close()  # not left to garbage collection (a session's open files)

        threading.Thread(target=pump, daemon=True).start()
        if self.loader == 'neoforge' or (self.loader == 'forge' and fetch.release(self.mc_version) >= (17, 0)):
            # (Neo)Forge stops writing the game log to stdout once the game starts; follow
            # logs/latest.log (recreated at each start) as well.
            threading.Thread(target=self._follow_latest_log, args=(self.process, previous_log), daemon=True).start()
        if join_from_title:
            self.wait_log(r'\[Autopilot\] event title_screen', timeout=timeout)
            self.request('connect', f'{server[0]} {server[1]}')
        if server is not None and until is not None:
            self.wait_log(until, timeout=timeout)
        elif server is not None:
            self.wait_log(r'\[Autopilot\] event joined', timeout=timeout)
            # Vanilla 1.14 clients sometimes crash a moment after joining (render races).
            time.sleep(5)
            if self.process.poll() is not None:
                raise RuntimeError('client exited right after joining the server')
        else:
            self.wait_log(r'\[Autopilot\] event title_screen', timeout=timeout)

    def _latest_log_identity(self):
        """(inode, size) of logs/latest.log, or None if there is none."""
        try:
            st = (self.root / 'logs' / 'latest.log').stat()
        except FileNotFoundError:
            return None
        return st.st_ino, st.st_size

    def _follow_latest_log(self, process, previous) -> None:
        """Follows the latest.log this start creates. The previous start's file stays until the
        game rotates it, so a file is new when it is another file (or shorter) than previous."""
        path = self.root / 'logs' / 'latest.log'
        while process.poll() is None:
            current = self._latest_log_identity()
            if current is not None and (previous is None or current[0] != previous[0] or current[1] < previous[1]):
                break
            time.sleep(0.2)
        try:
            handle = open(path, encoding='utf-8', errors='replace')
        except FileNotFoundError:
            return
        with handle:
            while True:
                line = handle.readline()
                if line:
                    with self._lock:
                        self.lines.append(line.rstrip('\n'))
                elif process.poll() is not None:
                    return
                else:
                    time.sleep(0.2)

    def line_count(self) -> int:
        with self._lock:
            return len(self.lines)

    def lines_since(self, start: int, pattern: str, until: Optional[str] = None) -> list:
        """The log lines from line start on that match pattern (up to the first that matches until)."""
        with self._lock:
            lines = self.lines[start:]
        if until is not None:
            end = next((i for i, line in enumerate(lines) if re.search(until, line)), len(lines))
            lines = lines[:end]
        return [line for line in lines if re.search(pattern, line)]

    def wait_log(self, pattern: str, timeout: float = 600, start: int = 0) -> str:
        regex = re.compile(pattern)
        deadline = time.monotonic() + timeout
        index = start
        while time.monotonic() < deadline:
            with self._lock:
                new = self.lines[index:]
            for line in new:
                index += 1
                if regex.search(line):
                    return line
            if self.process is not None and self.process.poll() is not None:
                with self._lock:
                    rest = self.lines[index:]
                for line in rest:
                    if regex.search(line):
                        return line
                with self._lock:
                    last = '\n'.join(self.lines[-25:])
                raise RuntimeError(f'Client exited ({exit_text(self.process.returncode)}) while waiting for {pattern!r}; '
                                   f'see {self.root / "harness-client.log"}{self._note_jar_changes()}. '
                                   f'Its last lines:\n{last}')
            time.sleep(0.25)
        dump = self._thread_dump()
        raise TimeoutError(f'Timed out waiting for {pattern!r}; see {self.root / "harness-client.log"}'
                           + (f' and the thread dump in {dump}' if dump else '') + self._note_jar_changes())

    def _jar_folders(self) -> list:
        return [fetch.CACHE / 'portablemc' / 'libraries', fetch.CACHE / 'portablemc' / 'versions', self.root / 'mods']

    def _note_jar_changes(self) -> str:
        """After a failure: the jars that changed since the client was launched, written to
        harness-jars.txt (failure_logs keeps it), as a note for the error; '' if none did.
        Counted from the game's first line, after portablemc installed what it needs."""
        before = getattr(self, '_jars_at_launch', None)
        if before is None:
            return ''
        changes = jar_changes(before, jar_states(self._jar_folders()), self._launched_at)
        if not changes:
            return '; no jar changed since launch'
        out = self.root / 'harness-jars.txt'
        out.write_text('\n'.join(changes) + '\n', encoding='utf-8', errors='replace')
        return f'; {len(changes)} jar(s) changed since launch, listed in {out}'

    def _thread_dump(self) -> Optional[Path]:
        """A stuck client's threads (jstack beside its java), for what it was waiting on; None if none could be taken."""
        java = getattr(self, '_java', None)
        if self.process is None or self.process.poll() is not None or java is None:
            return None
        jstack = Path(java).parent / ('jstack.exe' if platform.system() == 'Windows' else 'jstack')
        if not jstack.exists():
            jstack = Path(java).parent.parent.parent / 'bin' / jstack.name  # a JDK 8's jre/bin/java
        if not jstack.exists():  # a bare runtime (Mojang's Java 8): the JDK of its major version attaches to it
            try:
                jdk_java = fetch.java_for(fetch.required_java(self.mc_version))
            except Exception:  # noqa: BLE001 - no dump then, the error stands
                return None
            jstack = next((j for j in (jdk_java.parent / jstack.name, jdk_java.parent.parent.parent / 'bin' / jstack.name)
                           if j.exists()), None)
            if jstack is None:
                return None
        out = self.root / f'jstack-{int(time.time())}.txt'
        try:
            p = subprocess.run([str(jstack), str(self.process.pid)], capture_output=True, text=True, timeout=60)
            out.write_text(p.stdout + p.stderr)
            return out
        except (OSError, subprocess.SubprocessError):
            return None

    def request(self, op: str, argument: str = '', timeout: float = 120) -> str:
        """Ask the autopilot to perform op; returns its ack line."""
        self._request_id += 1
        mark = self.line_count()
        (self.root / 'autopilot' / 'request.txt').write_text(f'{self._request_id} {op} {argument}\n')
        ack = self.wait_log(rf'\[Autopilot\] ack {self._request_id} ', timeout=timeout, start=mark)
        if ' ok ' not in ack:
            raise RuntimeError(ack)
        return ack

    def open_world(self, name: str, timeout: float = 600) -> None:
        mark = self.line_count()
        self.request('open_world', name)
        self.wait_log(r'\[Autopilot\] event joined', timeout=timeout, start=mark)

    def command(self, text: str) -> int:
        """Run a command as the player; returns the log index to search from for its output."""
        mark = self.line_count()
        self.request('command', text)
        return mark

    def leave_world(self, timeout: float = 300) -> None:
        if (18, 0) <= fetch.release(self.mc_version) < (20, 0):
            # Saving on leaving while world generation still writes a chunk crashes 1.18-1.19
            # ("Accessing PalettedContainer from multiple threads"); let it settle first.
            time.sleep(10)
        mark = self.line_count()
        self.request('leave_world')
        self.wait_log(r'\[Autopilot\] event left', timeout=timeout, start=mark)

    def thread_dump(self) -> Optional[Path]:
        """Write a Java thread dump of the game to harness-threads.txt (the JVM whose command
        line names this game folder, which works on every system); None if none was made."""
        out = self.root / 'harness-threads.txt'
        try:
            jcmd = fetch.java_for(fetch.required_java(self.mc_version)).parent / ('jcmd.exe' if os.name == 'nt' else 'jcmd')
            listing = subprocess.run([str(jcmd), '-l'], capture_output=True, text=True, timeout=60).stdout
            pids = [l.split()[0] for l in listing.splitlines() if str(self.root) in l]
            with open(out, 'w', encoding='utf-8', errors='replace') as fh:
                for pid in pids:
                    subprocess.run([str(jcmd), pid, 'Thread.print'], stdout=fh, stderr=subprocess.STDOUT, timeout=60)
        except (OSError, subprocess.SubprocessError):
            return None
        return out if pids else None

    def screenshot(self, path: Path, timeout: float = 10) -> Optional[Path]:
        """Has the game save a screenshot, as F2 does (only the game's own picture), and moves it
        to path; None if none appeared (the autopilot of this version cannot take one)."""
        folder = self.root / 'screenshots'
        before = set(folder.glob('*.png')) if folder.exists() else set()
        try:
            self.request('screenshot', timeout=timeout)
        except Exception:
            return None
        deadline = time.time() + timeout
        while time.time() < deadline:  # newer versions write it on another thread
            new = set(folder.glob('*.png')) - before if folder.exists() else set()
            if new:
                shot = max(new, key=lambda f: f.stat().st_mtime)
                time.sleep(0.3)  # let the writer finish
                Path(path).parent.mkdir(parents=True, exist_ok=True)
                shutil.move(str(shot), str(path))
                return Path(path)
            time.sleep(0.2)
        return None

    def wait_exit(self, timeout: float = 600) -> int:
        return self.process.wait(timeout=timeout)

    def quit(self, timeout: float = 120) -> None:
        """Ask the game to quit; kill the whole process group if it does not."""
        if self.process is None:
            return
        if self.process.poll() is None:
            try:
                self.request('quit', timeout=30)
            except Exception:
                pass
            try:
                self.process.wait(timeout=timeout)
            except subprocess.TimeoutExpired:
                pass
        kill_process_group(self.process)
