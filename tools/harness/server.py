"""Run a headless Minecraft server with the DragonBackup mod installed and drive it over RCON."""
from __future__ import annotations

import atexit
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

from . import fetch

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / 'tools'))
# The mod's version (every build's gradle.properties has the same one; a CLI test checks).
MOD_VERSION = re.search(r'^mod_version\s*=\s*(\S+)', (REPO / 'fabric-mod' / 'gradle.properties').read_text(), re.M).group(1)


def exit_text(code: int) -> str:
    """How a game process ended, for errors: a native crash on Windows shows as its NTSTATUS
    (0xC0000005 is an access violation), a kill elsewhere as the signal."""
    if code < 0 and os.name != 'nt':
        return f'killed by signal {-code}'
    if os.name == 'nt' and not 0 <= code < 256:
        return f'exit code 0x{code & 0xFFFFFFFF:08X}'
    return f'exit code {code}'


def project_jar(project: Path, base: str) -> Path:
    """The jar `gradle build` just made in project: build/libs/<base>-<its version>.jar, by exact
    name. Builds of older versions (and of the mod's earlier name) stay beside it, and a copied
    folder's file times say nothing of which is newest."""
    props = project / 'gradle.properties'
    found = re.search(r'^mod_version\s*=\s*(\S+)', props.read_text(), re.M) if props.exists() else None
    version = found.group(1) if found else re.search(r"^version\s*=\s*'([^']+)'", (project / 'build.gradle').read_text(),
                                                         re.M).group(1)
    jar = project / 'build' / 'libs' / f'{base}-{version}.jar'
    if not jar.exists():
        raise FileNotFoundError(jar)
    return jar

from mcdata.rcon import RconClient  # noqa: E402

RCON_PASSWORD = 'dragonbackup-test'
DEFAULT_PROPERTIES = {
    'online-mode': 'false',
    'white-list': 'false',  # on by default from Minecraft 26.1
    'enable-rcon': 'true',
    'rcon.password': RCON_PASSWORD,
    'level-name': 'world',
    'level-seed': '20260929',
    'spawn-protection': '0',
    'view-distance': '4',
    'max-tick-time': '-1',
    'difficulty': 'peaceful',
    'spawn-monsters': 'false',
    'snooper-enabled': 'false',
    'motd': 'dragonbackup test server',
}


_live_servers: set = set()


def _kill_group(process: subprocess.Popen) -> None:
    fetch.kill_tree(process.pid)
    try:
        process.wait(timeout=30)
    except subprocess.TimeoutExpired:
        pass


def _close_pipes(process: subprocess.Popen) -> None:
    """Once a server's output ends (it exited): its pipes closed and it no longer tracked.
    Left to garbage collection, a session of servers ran out of open files (macOS's 256)."""
    try:
        process.wait(timeout=60)
    except subprocess.TimeoutExpired:
        return  # closed its output but still runs: stop() or the exit hook ends it
    _live_servers.discard(process)
    for pipe in (process.stdout, process.stdin):
        try:
            if pipe:
                pipe.close()
        except OSError:
            pass


@atexit.register
def _kill_leftover_servers() -> None:
    for process in list(_live_servers):
        if process.poll() is None:
            _kill_group(process)


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


def built_forge_1710_mod_jar() -> Path:
    """Build (if needed) and return the Forge 1.7.10 mod jar."""
    project = REPO / 'forge-mod'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(), 'build', '--no-daemon', '-q'], cwd=project, check=True, stdout=subprocess.DEVNULL)
    return project_jar(project, 'dragonbackup-forge-1710')


def built_forge_1122_mod_jar() -> Path:
    """Build (if needed) and return the Forge 1.12.2 mod jar."""
    project = REPO / 'forge-1122'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(), 'build', '--no-daemon', '-q'], cwd=project, check=True, stdout=subprocess.DEVNULL)
    return project_jar(project, 'dragonbackup-forge-1122')


def built_forge_1102_mod_jar(mc_version: str = '1.10.2') -> Path:
    """Build (if needed) and return the Forge 1.10.2 or 1.8.9 mod jar (Unimined on Gradle 8, so Java 21)."""
    project = REPO / 'forge-1102'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(), 'build', '--no-daemon', '-q', f'-Pmc_version={mc_version}'], cwd=project, check=True,
                   stdout=subprocess.DEVNULL, env=gradle_env({'gradle_java': '21'}))
    tag = mc_version.replace('.', '')
    return project_jar(project, f'dragonbackup-forge-{tag}')


def ci_targets(job: str) -> Dict[str, Dict[str, str]]:
    """Minecraft version -> matrix entry of one CI build job in .github/workflows/build.yml."""
    import re
    text = (REPO / '.github' / 'workflows' / 'build.yml').read_text()
    section = text.split(f'{job}:', 1)[1].split('\n  build-', 1)[0]
    section = section.split('\n    steps:', 1)[0]  # the matrix only
    section = re.sub(r'^\s*#.*\n', '', section, flags=re.M)
    entries = {}
    for block in re.split(r'\n\s*- mc_version:', section)[1:]:
        entry = dict(re.findall(r'(\w+):\s*"?([^"\n]+?)"?\s*$', 'mc_version:' + block, re.M))
        entries[entry['mc_version']] = entry
    return entries


def neoforge_targets() -> Dict[str, Dict[str, str]]:
    """Minecraft version -> CI matrix entry (neo_version, java_release) of the NeoForge mod."""
    return ci_targets('build-neoforge')


def forge_modern_targets() -> Dict[str, Dict[str, str]]:
    """Minecraft version -> CI matrix entry (forge_version, java_release, optional project and
    gradle_java) of the Forge 1.16.5+ mods."""
    return ci_targets('build-forge-modern')


def loader_runtime_versions(job: str, build_key: str) -> Dict[str, Tuple[str, str]]:
    """Minecraft version -> (target whose jar runs it, loader build) for a Forge or NeoForge CI
    job: every target with its own build, plus its tested_versions ("1.21=21.0.167", the
    other end of the range its jar declares)."""
    result = {}
    for target, entry in ci_targets(job).items():
        result[target] = (target, entry[build_key])
        for pair in entry.get('tested_versions', '').split():
            version, build = pair.split('=')
            result[version] = (target, build)
    return result


def neoforge_runtime_versions() -> Dict[str, Tuple[str, str]]:
    return loader_runtime_versions('build-neoforge', 'neo_version')


def forge_modern_runtime_versions() -> Dict[str, Tuple[str, str]]:
    return loader_runtime_versions('build-forge-modern', 'forge_version')


def range_args(entry: Dict[str, str]) -> List[str]:
    """Gradle arguments for the Minecraft range and oldest loader build a matrix entry declares."""
    return [f'-P{key}={entry[key]}' for key in ('minecraft_range', 'loader_min') if key in entry]


def built_neoforge_mod_jar(mc_version: str) -> Path:
    """Build (if needed) and return the NeoForge mod jar that runs mc_version (a target in the CI
    matrix, or a version in a target's tested_versions)."""
    mc_version = neoforge_runtime_versions().get(mc_version, (mc_version,))[0]
    entry = neoforge_targets()[mc_version]
    jar = REPO / 'neoforge-mod' / 'build' / 'dist' / f'dragonbackup-{MOD_VERSION}-mc.{mc_version}-neoforge.jar'
    subprocess.run([fetch.gradlew(REPO / 'neoforge-mod'), *fetch.gradle_args(entry['java_release']), 'build', '--no-daemon', '-q', f'-Pminecraft_version={mc_version}',
                    f"-Pneo_version={entry['neo_version']}", f"-Pjava_release={entry['java_release']}",
                    *range_args(entry)], cwd=REPO / 'neoforge-mod', check=True)
    return jar


class held_lock:
    """Holds a file's lock as another program would: a store's write.lock held keeps a backup
    (the engine waits for it) from finishing, so a test can act while one runs."""

    def __init__(self, path: Path):
        self.file = open(path, 'a+b')

    def __enter__(self):
        if os.name == 'nt':
            import msvcrt
            self.file.seek(0)
            msvcrt.locking(self.file.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.lockf(self.file, fcntl.LOCK_EX)
        return self

    def __exit__(self, *exc):
        self.file.close()  # releases the lock
        return False


def restore_state_file(root: Path) -> Path:
    return root / '.dragonbackup-restore-sessions' / f'dragonbackup_restore_state_{root.name}.json'


def refuses_restore_while_open(server, store, snapshot=0) -> None:
    """The command line does not restore into the world this server has open, and changes nothing
    beside it: Minecraft's own lock says it is open from 1.16 on, the mod's before (WorldOpenLock)."""
    from java_cli import cli
    for command in (['restore-chunks', snapshot, server.world, '--from', '0,0', '--to', '0,0', '--force'],
                    ['restore', snapshot, server.world]):
        proc = cli('--store', store, *command)
        assert proc.returncode == 1 and 'Minecraft has the world' in proc.stderr, (command, proc.stdout + proc.stderr)
    assert not list(server.world.parent.glob(server.world.name + '.*')), 'something was moved aside or copied'


def wait_for_restore_state(root: Path, statuses, timeout: float = 600) -> dict:
    """The restore state the mod writes (restore_state_file), once its status is one of statuses. Any end but "swapped" is printed with why and the restore helper's log (pytest
    shows a failed test's output)."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            state = json.loads(restore_state_file(root).read_text())
        except (OSError, ValueError):
            state = {}
        if state.get('status') in statuses:
            if state['status'] != 'swapped':
                print_restore_failure(root, state)
            check_helpers_run_outside(root)
            return state
        time.sleep(1)
    raise TimeoutError(f'restore state never reached {statuses}')


def kept_by_restore(state: dict, record: str = 'kept_environment_files') -> set:
    """The files a restore that was swapped in left as they were (KeptFiles): the game folder's, or the world's (kept_files)."""
    return set(json.loads(Path(state[record]).read_text(encoding='utf-8'))['kept'])


def wait_until_gone(path: Path, timeout: float = 60) -> None:
    """Waits until what the mod deletes once the server has started is gone (a server answers
    commands a moment before that)."""
    deadline = time.monotonic() + timeout
    while path.exists():
        if time.monotonic() > deadline:
            raise TimeoutError(f'{path} is still there')
        time.sleep(0.1)


def stop_before_the_swap(server: 'TestServer', status: str, timeout: float = 600) -> None:
    """Kills the server, and any restore helper it started, once a restore it prepared has
    this status, as a power cut or a kill of everything would. Not for Windows."""
    state_file = restore_state_file(server.root)
    deadline = time.monotonic() + timeout
    while True:
        try:
            if json.loads(state_file.read_text()).get('status') == status:
                break
        except (OSError, ValueError):
            pass  # being written
        if time.monotonic() > deadline:
            raise TimeoutError(f'no restore was {status}')
        time.sleep(0.02)
    if status == 'prepared_external_swap':
        # The helper is started now, and first: it would swap as soon as the server is gone.
        # Its command line names this test's own server process.
        helper = ['pkill', '-KILL', '-f', re.escape(state_file.name) + '.*--wait-pid ' + str(server.process.pid)]
        while subprocess.run(helper).returncode != 0:
            if time.monotonic() > deadline:
                raise TimeoutError('no restore helper was started')
            time.sleep(0.02)
    server.process.kill()
    server.process.wait(timeout=60)
    server.stop()
    state = json.loads(state_file.read_text())
    assert state['status'] == status, f"swapped before it could be stopped: {state['status']}"
    lock = state_file.with_name(state_file.name + '.lock')
    if lock.exists():
        os.utime(lock, (time.time() - 600,) * 2)  # else the next start gives the helper a minute to appear


def check_helpers_run_outside(root: Path) -> None:
    """Fails if a restore helper ran its jar from a folder the swap moves: Windows refuses to
    move a folder holding an open file, so such a swap fails there (and only there). The store
    and .dragonbackup-restore-sessions/ stay in place, so restore sessions in them are fine."""
    log = root / 'harness-server.log'
    if not log.exists():
        return
    in_place = [(root / name).resolve() for name in ('dragon_backups', '.dragonbackup-restore-sessions')]
    for line in log.read_text(errors='replace').splitlines():
        if 'Spawned deferred' not in line or ' -jar ' not in line:
            continue
        jar = Path(line.split(' -jar ', 1)[1].split(' --', 1)[0]).resolve()
        if jar.is_relative_to(root.resolve()) and not any(jar.is_relative_to(d) for d in in_place):
            raise AssertionError(f'a restore helper runs from {jar}, inside a folder the swap moves: {line}')


def print_restore_failure(root: Path, state: dict) -> None:
    print(f"restore ended {state.get('status')}: {state.get('swap_failure_reason') or state.get('ignored_preserve_error')}")
    sessions = root / 'dragon_backups' / '.temp-copies' / 'restore-sessions'
    for log in [*root.glob('.dragonbackup-restore-sessions/dragonbackup_env_restore_*/*-restore-helper.log'),
                *sessions.glob('*/world-restore-helper.log'), *sessions.glob('*/gamefolder-restore-helper.log')]:
        print(f'--- {log}, last 40 lines')
        print('\n'.join(log.read_text(errors='replace').splitlines()[-40:]))
    for log in (root / 'dragon_backups').glob('*/private/logs/*.log'):
        helper = [line for line in log.read_text(errors='replace').splitlines() if 'restore-helper' in line]
        if helper:
            print(f'--- {log}, the restore helper\'s last 20 lines')
            print('\n'.join(helper[-20:]))


def copy_into(src: Path, dest: Path) -> None:
    """Copies src's contents into dest: as APFS clones on macOS (fast, and no extra space),
    else a plain copy."""
    if sys.platform == 'darwin':
        subprocess.run(['cp', '-c', '-R', f'{src}/.', str(dest)], check=True)
    else:
        shutil.copytree(src, dest, symlinks=True, dirs_exist_ok=True)


def gradle_env(entry: Dict[str, str]) -> Optional[Dict[str, str]]:
    """Environment for a CI matrix entry's Gradle build: JAVA_HOME set to its gradle_java
    (ForgeGradle 6 needs Gradle 8, which cannot run on the newest Java)."""
    if 'gradle_java' not in entry:
        return None
    java = fetch.java_for(int(entry['gradle_java']))
    return dict(os.environ, JAVA_HOME=str(java.parent.parent))


def built_forge_modern_mod_jar(mc_version: str) -> Path:
    """Build (if needed) and return the Forge 1.16.5-1.20.1 mod jar that runs mc_version (versions
    from the CI matrix, as for NeoForge; 1.16.5 is built by its own project, forge-1165)."""
    mc_version = forge_modern_runtime_versions().get(mc_version, (mc_version,))[0]
    entry = forge_modern_targets()[mc_version]
    project = REPO / entry.get('project', 'forge-modern')
    jar = project / 'build' / 'dist' / f'dragonbackup-{MOD_VERSION}-mc.{mc_version}-forge.jar'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(entry['java_release']), 'build', '--no-daemon', '-q', f'-Pminecraft_version={mc_version}',
                    f"-Pforge_version={entry['forge_version']}", f"-Pjava_release={entry['java_release']}",
                    *range_args(entry)], cwd=project, env=gradle_env(entry), check=True)
    return jar


def built_forge_legacy_mod_jar(mc_version: str) -> Path:
    """Build (if needed) and return the Forge 1.5.2 or 1.6.4 mod jar."""
    project = REPO / 'forge-legacy'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(), 'build', '--no-daemon', '-q', f'-Pmc_version={mc_version}'], cwd=project, check=True,
                   stdout=subprocess.DEVNULL)
    tag = mc_version.replace('.', '')
    return project_jar(project, f'dragonbackup-forge-{tag}')


def built_bukkit_plugin_jar() -> Path:
    """Build (if needed) and return the Bukkit plugin jar."""
    project = REPO / 'bukkit-plugin'
    subprocess.run([fetch.gradlew(project), *fetch.gradle_args(), 'build', '--no-daemon', '-q'], cwd=project, check=True, stdout=subprocess.DEVNULL)
    return project_jar(project, 'dragonbackup-bukkit')


def fabric_targets() -> Dict[str, Dict[str, str]]:
    """Minecraft version -> CI matrix entry of the Fabric mod (one jar per entry)."""
    return ci_targets('build-fabric')


def version_key(version: str):
    return tuple(int(p) if p.isdigit() else 0 for p in re.split(r'[.\-]', version))


def in_range(version: str, spec: str) -> bool:
    """Whether version satisfies a Fabric-style range: space-separated comparisons
    (">=1.21 <1.21.2"), "*", or one exact version."""
    if spec.strip() == '*':
        return True
    ops = {'>=': lambda a, b: a >= b, '<=': lambda a, b: a <= b, '>': lambda a, b: a > b,
           '<': lambda a, b: a < b, '=': lambda a, b: a == b}
    for part in spec.split():
        op = next((o for o in ('>=', '<=', '>', '<', '=') if part.startswith(o)), '=')
        if not ops[op](version_key(version), version_key(part[len(op):] if part.startswith(op) else part)):
            return False
    return True


def fabric_runtime_versions() -> Dict[str, str]:
    """Minecraft version -> Fabric target whose jar runs it in the tests: every target, plus
    each target's tested_versions (the ends of the range its jar declares)."""
    result = {}
    for target, entry in fabric_targets().items():
        result[target] = target
        for version in entry.get('tested_versions', '').split():
            result[version] = target
    # Trying a jar on versions it does not claim yet: DRAGONBACKUP_FABRIC_EXTRA="1.21=1.21.1 ..."
    # (with DRAGONBACKUP_FABRIC_RANGE='*' so the jar loads there).
    for pair in os.environ.get('DRAGONBACKUP_FABRIC_EXTRA', '').split():
        version, target = pair.split('=')
        result[version] = target
    return result


# Fabric API builds pinned for the tests; other versions use the newest release for them.
PINNED_FABRIC_API = {
    '1.14.1': '0.3.0-pre+build.157a',  # the build used in the 1.14.1 test pack
    '1.21.11': '0.141.3+1.21.11',
    '26.3': '0.161.0+26.3',
    '26.4.1': '0.170.1+26.4.1',
}


def fabric_api_jar_for(mc_version: str) -> Path:
    """The Fabric API jar the tests install next to the mod on mc_version."""
    return fetch.fabric_api_jar(PINNED_FABRIC_API.get(mc_version) or fetch.fabric_api_for(mc_version))


def built_fabric_mod_jar(mc_version: str) -> Path:
    """Build (if needed) and return the Fabric mod jar that runs mc_version (a target, or a
    version in a target's tested_versions). DRAGONBACKUP_FABRIC_RANGE overrides the declared
    Minecraft range (e.g. '*' to try a jar on versions it does not claim yet)."""
    mc_version = fabric_runtime_versions().get(mc_version, mc_version)
    jar = REPO / 'fabric-mod' / 'build' / 'dist' / f'dragonbackup-{MOD_VERSION}-mc.{mc_version}-fabric.jar'
    extra = ['--minecraft-range', os.environ['DRAGONBACKUP_FABRIC_RANGE']] if os.environ.get('DRAGONBACKUP_FABRIC_RANGE') else []
    subprocess.run([sys.executable, str(REPO / 'tools' / 'build_fabric_matrix.py'), '--task', 'build', *extra, mc_version],
                   check=True)
    if not jar.exists():
        raise FileNotFoundError(jar)
    return jar


class TestServer:
    """A throwaway server directory plus the running server process."""

    __test__ = False  # not a pytest test class

    def __init__(self, root: Path, mc_version: str, loader: str = 'fabric',
                 mods: Sequence[Path] = (), properties: Optional[Dict[str, str]] = None,
                 dragonbackup_config: Optional[Dict] = None, memory: str = '2G',
                 fabric_loader_version: Optional[str] = None, forge_version: Optional[str] = None,
                 neoforge_version: Optional[str] = None, server_args: Sequence[str] = (), jvm_args: Sequence[str] = ()):
        self.root = Path(root)
        self.server_args = list(server_args)  # after nogui, e.g. --forceUpgrade
        self.jvm_args = list(jvm_args)  # before the jar or argument file, e.g. -Dfml.queryResult=confirm
        # A log line that means the server will not get where a wait is waiting (a crash a JVM
        # that does not exit follows): the wait fails at once. None: off.
        self.fail_pattern: Optional[str] = None
        # What the server runs inside (a sandbox command) and its environment; empty, None: as this process.
        self.launch_prefix: List[str] = []
        self.launch_env: Optional[Dict[str, str]] = None
        self.mc_version = mc_version
        self.loader = loader
        self.mods = [Path(m) for m in mods]
        self.properties = dict(DEFAULT_PROPERTIES, **(properties or {}))
        self.dragonbackup_config = dragonbackup_config
        self.memory = memory
        self.fabric_loader_version = fabric_loader_version
        if loader == 'forge' and forge_version is None and mc_version in forge_modern_runtime_versions():
            forge_version = f"{mc_version}-{forge_modern_runtime_versions()[mc_version][1]}"
        self.forge_version = forge_version
        if loader == 'neoforge' and neoforge_version is None:
            neoforge_version = neoforge_runtime_versions()[mc_version][1]
        self.neoforge_version = neoforge_version
        self.process: Optional[subprocess.Popen] = None
        self.lines: List[str] = []
        self._rcon: Optional[RconClient] = None
        self._lock = threading.Lock()

    # -- setup ---------------------------------------------------------------

    @property
    def is_bukkit(self) -> bool:
        """A Bukkit-family server (plugins/ instead of mods/)."""
        return self.loader in ('paper', 'purpur', 'spigot')

    @property
    def world(self) -> Path:
        return self.root / self.properties['level-name']

    def prepare(self) -> None:
        self.root.mkdir(parents=True, exist_ok=True)
        (self.root / 'eula.txt').write_text('eula=true\n')
        self.properties.setdefault('server-port', str(free_port()))
        if self.uses_console:
            # Commands go through the console; an idle RCON connection would also block
            # these versions' shutdown (it joins the RCON client thread without closing it).
            self.properties['enable-rcon'] = 'false'
        self.properties.setdefault('rcon.port', str(free_port()))
        (self.root / 'server.properties').write_text(
            ''.join(f'{key}={value}\n' for key, value in self.properties.items()))
        shutil.copy2(fetch.vanilla_server_jar(self.mc_version), self.root / 'server.jar')
        if self.loader == 'forge':
            install = fetch.forge_server_dir(self.forge_version)
            copy_into(install, self.root)
            if not (self.root / fetch.forge_args_file(self.forge_version)).exists():
                self._launch_jar = fetch.forge_server_jar(install)
            forge_cfg = self.root / 'config' / 'forge.cfg'
            if fetch.release(self.mc_version) < (13, 0) and not forge_cfg.exists():
                # Forge's update check (HTTPS on its own thread) can deadlock with Netty loading
                # its Linux epoll library: each holds a lock the other waits for (seen on 1.12.2,
                # hanging at "Starting Minecraft server on"). Tests need no update check.
                forge_cfg.parent.mkdir(parents=True, exist_ok=True)
                forge_cfg.write_text('general {\n    B:versionCheck=false\n}\n\n'
                                     'version_checking {\n    B:Global=false\n}\n')
        if self.loader == 'neoforge':
            install = fetch.neoforge_server_dir(self.neoforge_version, self.mc_version)
            copy_into(install, self.root)
        if self.loader == 'fabric':
            install = fetch.fabric_server_dir(self.mc_version, self.fabric_loader_version)
            copy_into(install, self.root)
        if self.loader == 'paper':
            shutil.copy2(fetch.paper_server_jar(self.mc_version), self.root / 'paper.jar')
        if self.loader == 'purpur':
            shutil.copy2(fetch.purpur_server_jar(self.mc_version), self.root / 'paper.jar')
        if self.loader == 'spigot':
            shutil.copy2(fetch.spigot_server_jar(self.mc_version), self.root / 'paper.jar')
        if self.mods:
            mods_dir = self.root / ('plugins' if self.is_bukkit else 'mods')
            mods_dir.mkdir(exist_ok=True)
            for mod in self.mods:
                shutil.copy2(mod, mods_dir / mod.name)
        if self.dragonbackup_config is not None:
            # The Bukkit plugin keeps its files in its data folder.
            config_dir = self.root / 'plugins' / 'DragonBackup' if self.is_bukkit else self.root / 'config' / 'dragonbackup'
            config_dir.mkdir(parents=True, exist_ok=True)
            (config_dir / 'dragonbackup.json').write_text(json.dumps(self.dragonbackup_config, indent=2))

    @staticmethod
    def engine_config(**overrides) -> Dict:
        """dragonbackup.json for tests."""
        config = {
            'validate': True,
            'verbose': True,
            'backupStore': './dragon_backups',
        }
        config.update(overrides)
        return config

    # -- lifecycle -------------------------------------------------------------

    def java(self) -> Path:
        return fetch.java_for(fetch.required_java(self.mc_version))

    def start(self, timeout: float = 900) -> None:
        if self.loader == 'forge' and not hasattr(self, '_launch_jar') and \
                not (self.root / fetch.forge_args_file(self.forge_version)).exists():
            self._launch_jar = fetch.forge_server_jar(self.root)  # restarting a prepared server
        jar = {'fabric': 'fabric-server-launch.jar', 'forge': getattr(self, '_launch_jar', None),
               'paper': 'paper.jar', 'purpur': 'paper.jar', 'spigot': 'paper.jar'}.get(self.loader) or 'server.jar'
        # Paper (and its forks) waits 20 s at startup when its build is "outdated"; skip that.
        extra = ['-DIReallyKnowWhatIAmDoingISwear=true'] if self.is_bukkit else []
        jvm = [str(self.java()), f'-Xmx{self.memory}', *self.jvm_args]
        if self.loader == 'neoforge':
            cmd = [*jvm, f'@{fetch.neoforge_args_file(self.neoforge_version)}', 'nogui', *self.server_args]
        elif self.loader == 'forge' and (self.root / fetch.forge_args_file(self.forge_version)).exists():
            # Forge 1.17+ starts from the installer's argument file, not a jar.
            cmd = [*jvm, f'@{fetch.forge_args_file(self.forge_version)}', 'nogui', *self.server_args]
        else:
            cmd = [*jvm, *extra, '-jar', jar, 'nogui', *self.server_args]
        log = open(self.root / 'harness-server.log', 'w', encoding='utf-8', errors='replace')
        mark = self.line_count()  # a restart's lines follow the earlier run's, which say the same
        self.process = subprocess.Popen([*self.launch_prefix, *cmd], cwd=self.root, env=self.launch_env, stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, bufsize=0,
                                        start_new_session=True)
        _live_servers.add(self.process)

        def pump(process=self.process):
            # Read raw bytes and never stop early: if nothing drains the pipe, the server
            # blocks writing to stdout (old servers do not log UTF-8 on every platform).
            for raw in iter(process.stdout.readline, b''):
                try:
                    line = raw.decode('utf-8', errors='replace').rstrip('\r\n')
                    log.write(line + '\n')
                    log.flush()
                except Exception as e:  # keep draining no matter what
                    line = f'<harness could not record a line: {e!r}>'
                with self._lock:
                    self.lines.append(line)
            log.close()
            _close_pipes(process)

        threading.Thread(target=pump, daemon=True).start()
        if self.uses_console:
            self.wait_for_log(r'Done \(', timeout=timeout, start=mark)
            return
        # Vanilla logs RCON just after "Done (...)"; Paper starts it before its worlds and
        # plugins have finished starting, so wait for both.
        self.wait_for_log(r'RCON running on', timeout=timeout, start=mark)
        self.wait_for_log(r'Done \(', timeout=timeout, start=mark)
        for attempt in range(10):
            try:
                self._rcon = RconClient('127.0.0.1', int(self.properties['rcon.port']), RCON_PASSWORD, timeout=600)
                self._rcon.connect()
                break
            except (ConnectionResetError, ConnectionRefusedError, BrokenPipeError):
                if attempt == 9:
                    raise
                time.sleep(1)  # the listener can reset connections right after it starts

    @property
    def uses_console(self) -> bool:
        """Before 1.15, RCON runs commands on the RCON thread instead of the server thread,
        which corrupts saves and can crash the server; use the console there instead."""
        return fetch.release(self.mc_version)[0] < 15

    def _console_command(self, cmd: str) -> str:
        """Run a command via the server console; returns the log lines it produced."""
        mark = self.line_count()
        self.process.stdin.write((cmd + '\n' + 'list\n').encode('utf-8'))
        self.process.stdin.flush()
        # 'list' runs after cmd on the server thread; its output marks the end (vanilla's, or
        # that of a pack's mod that replaces /list).
        marker = self.wait_for_log(r'There are \d+|Players currently online', timeout=600, start=mark)
        with self._lock:
            lines = self.lines[mark:]
        return '\n'.join(line for line in lines[:lines.index(marker)] if 'players online' not in line)

    def command(self, cmd: str) -> str:
        if self.uses_console:
            return self._console_command(cmd)
        try:
            return self._rcon.command(cmd)
        except (ConnectionResetError, BrokenPipeError):
            # Some old servers drop RCON connections occasionally; reconnect once.
            self._rcon.disconnect()
            self._rcon = RconClient('127.0.0.1', int(self.properties['rcon.port']), RCON_PASSWORD, timeout=600)
            self._rcon.connect()
            return self._rcon.command(cmd)

    def wait_for_log(self, pattern: str, timeout: float = 600, start: int = 0) -> str:
        """Wait for a log line matching pattern at or after line index `start`."""
        regex = re.compile(pattern)
        failed = re.compile(self.fail_pattern) if self.fail_pattern else None
        deadline = time.monotonic() + timeout
        index = start
        while time.monotonic() < deadline:
            with self._lock:
                new = self.lines[index:]
            for line in new:
                index += 1
                if regex.search(line):
                    return line
                if failed and failed.search(line):
                    raise RuntimeError(f'{line.strip()[:200]}; see {self.root / "harness-server.log"}')
            if self.process is not None and self.process.poll() is not None:
                raise RuntimeError(f'Server exited ({exit_text(self.process.returncode)}) while waiting for {pattern!r}; '
                                   f'see {self.root / "harness-server.log"}')
            time.sleep(0.25)
        dump = self.thread_dump()
        raise TimeoutError(f'Timed out waiting for {pattern!r}; see {self.root / "harness-server.log"}'
                           + (f' and the thread dump in {dump}' if dump else ''))

    def thread_dump(self) -> Optional[Path]:
        """A stuck server's threads, for what it was waiting on (jstack beside its java, into
        harness-threads.txt, which failure_logs keeps); None if none could be taken."""
        if self.process is None or self.process.poll() is not None:
            return None
        try:
            java = Path(self.java())
            jstack = next((j for j in (java.parent / name for name in ('jstack', 'jstack.exe')) if j.exists()), None)
            if jstack is None:
                return None
            out = self.root / 'harness-threads.txt'
            p = subprocess.run([str(jstack), str(self.process.pid)], capture_output=True, text=True, timeout=60)
            out.write_text(p.stdout + p.stderr, encoding='utf-8', errors='replace')
            return out
        except (OSError, subprocess.SubprocessError, RuntimeError):
            return None

    def line_count(self) -> int:
        with self._lock:
            return len(self.lines)

    def lines_since(self, start: int, pattern: str) -> list:
        """The log lines from line start on that match pattern."""
        with self._lock:
            lines = self.lines[start:]
        return [line for line in lines if re.search(pattern, line)]

    def wait_for_exit(self, timeout: float = 900) -> None:
        """Wait for a server the mod is stopping (e.g. for a restore) to exit. The RCON
        connection is closed first: Minecraft 1.15 does not finish shutting down while an
        RCON client is still connected."""
        if self._rcon is not None:
            try:
                self._rcon.disconnect()
            except Exception:
                pass
            self._rcon = None
        self.process.wait(timeout=timeout)

    def stop(self, timeout: float = 300) -> None:
        if self.process is None or self.process.poll() is not None:
            return
        try:
            if self.uses_console:
                self.process.stdin.write(b'stop\n')
                self.process.stdin.flush()
            elif self._rcon is not None:
                self._rcon.command('stop')
        except Exception:
            try:
                self.process.stdin.write(b'stop\n')
                self.process.stdin.flush()
            except (OSError, ValueError):  # exited meanwhile: its pipes are closed (_close_pipes)
                pass
        finally:
            if self._rcon is not None:
                try:
                    self._rcon.disconnect()
                except Exception:
                    pass
        try:
            self.process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            _kill_group(self.process)
        _live_servers.discard(self.process)

    def __enter__(self):
        self.prepare()
        self.start()
        return self

    def __exit__(self, *exc):
        try:
            self.stop()
        finally:
            if self.process is not None and self.process.poll() is None:
                _kill_group(self.process)
        return False
