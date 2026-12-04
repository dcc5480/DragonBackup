"""Download and cache everything needed to run test servers.

Cache location: $DRAGONBACKUP_HARNESS_CACHE, default ~/.cache/dragonbackup-harness.
Nothing here needs credentials; all sources are public:
- Mojang version manifest (vanilla server jars)
- Fabric meta (server launcher) and Modrinth (Fabric API)
- Adoptium API (JDKs), used only when no suitable local JDK is found
"""
from __future__ import annotations

import hashlib
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path
from typing import List, Optional

CACHE = Path(os.environ.get('DRAGONBACKUP_HARNESS_CACHE', Path.home() / '.cache' / 'dragonbackup-harness'))
VERSION_MANIFEST = 'https://piston-meta.mojang.com/mc/game/version_manifest_v2.json'
FABRIC_META = 'https://meta.fabricmc.net/v2'
FABRIC_MAVEN = 'https://maven.fabricmc.net'
USER_AGENT = 'dragonbackup-test-harness (github.com/dcc5480/DragonBackup)'


def release(mc_version: str) -> tuple:
    """(minor, patch) of a release for version comparisons: 1.21.11 -> (21, 11). Releases
    from 2026 are numbered <year>.<drop> (26.3); they map past every 1.x: 26.3 -> (2603, 0)."""
    parts = [int(p) if p.isdigit() else 0 for p in re.split(r'[.-]', mc_version)[:3]] + [0, 0]
    if parts[0] == 1:
        return parts[1], parts[2]
    return parts[0] * 100 + parts[1], parts[2]


def _get(url: str, attempts: int = 5) -> bytes:
    request = urllib.request.Request(url, headers={'User-Agent': USER_AGENT})
    for attempt in range(attempts):
        try:
            with urllib.request.urlopen(request, timeout=120) as response:
                return response.read()
        except (OSError, urllib.error.URLError):
            if attempt == attempts - 1:
                raise
            time.sleep(2 ** attempt)  # transient resets and rate limits


def _get_json(url: str, cache_hours: float = 24):
    """Fetch JSON, reusing a cached copy for cache_hours (metadata APIs rate-limit)."""
    cache = CACHE / 'api' / (hashlib.sha1(url.encode()).hexdigest() + '.json')
    if cache.exists() and time.time() - cache.stat().st_mtime < cache_hours * 3600:
        return json.loads(cache.read_text())
    try:
        data = _get(url)
    except Exception:
        if cache.exists():
            return json.loads(cache.read_text())  # stale is better than failing offline
        raise
    cache.parent.mkdir(parents=True, exist_ok=True)
    cache.write_bytes(data)
    return json.loads(data)


def download(url: str, dest: Path, sha1: Optional[str] = None) -> Path:
    """Download url to dest once (verifying sha1 when given) and return dest."""
    if dest.exists() and (sha1 is None or hashlib.sha1(dest.read_bytes()).hexdigest() == sha1):
        return dest
    dest.parent.mkdir(parents=True, exist_ok=True)
    data = _get(url)
    if sha1 is not None and hashlib.sha1(data).hexdigest() != sha1:
        raise RuntimeError(f'SHA-1 mismatch for {url}')
    tmp = dest.with_suffix(dest.suffix + '.part')
    tmp.write_bytes(data)
    tmp.replace(dest)
    return dest


# ---------------------------------------------------------------------------
# Minecraft
# ---------------------------------------------------------------------------

def version_info(mc_version: str) -> dict:
    manifest_path = CACHE / 'version_manifest_v2.json'
    if not manifest_path.exists():
        download(VERSION_MANIFEST, manifest_path)
    manifest = json.loads(manifest_path.read_text())
    entry = next((v for v in manifest['versions'] if v['id'] == mc_version), None)
    if entry is None:
        # Manifest may be stale; refresh once.
        manifest_path.unlink()
        download(VERSION_MANIFEST, manifest_path)
        manifest = json.loads(manifest_path.read_text())
        entry = next((v for v in manifest['versions'] if v['id'] == mc_version), None)
    if entry is None:
        raise ValueError(f'Unknown Minecraft version {mc_version}')
    return json.loads(download(entry['url'], CACHE / 'versions' / f'{mc_version}.json', entry.get('sha1')).read_text())


def vanilla_server_jar(mc_version: str) -> Path:
    server = version_info(mc_version)['downloads']['server']
    return download(server['url'], CACHE / 'servers' / f'minecraft_server.{mc_version}.jar', server['sha1'])


def required_java(mc_version: str) -> int:
    """Major Java version Minecraft itself declares (javaVersion in the version JSON)."""
    info = version_info(mc_version)
    return int(info.get('javaVersion', {}).get('majorVersion', 8))


# ---------------------------------------------------------------------------
# Fabric
# ---------------------------------------------------------------------------

def modrinth_file(project: str, version_number: str) -> Path:
    """Download the primary file of a Modrinth project version (sha1-verified)."""
    import urllib.parse
    url = f'https://api.modrinth.com/v2/project/{project}/version/{urllib.parse.quote(version_number, safe="")}'
    try:
        info = _get_json(url)
    except Exception:
        versions = _get_json(f'https://api.modrinth.com/v2/project/{project}/version')
        info = next(v for v in versions if v['version_number'] == version_number)
    primary = next((f for f in info['files'] if f.get('primary')), info['files'][0])
    return download(primary['url'], CACHE / 'modrinth' / project / primary['filename'].replace('%2B', '+'),
                    primary['hashes'].get('sha1'))


def fabric_loader_version(mc_version: str) -> str:
    """The newest stable Fabric loader for mc_version, from Fabric's metadata (cached a day,
    and the cached answer reused when the network is down, so offline runs start too)."""
    loaders = _get_json(f'{FABRIC_META}/versions/loader/{mc_version}')
    return next(l['loader']['version'] for l in loaders if l['loader'].get('stable', True))


def fabric_server_dir(mc_version: str, loader_version: Optional[str] = None) -> Path:
    """A Fabric server installed once with the official installer (cached per version).

    Contains fabric-server-launch.jar, server.jar and libraries/, so starting it needs no
    network (the bare launcher downloads the game on every fresh directory)."""
    if loader_version is None:
        loader_version = fabric_loader_version(mc_version)
    target = CACHE / 'fabric-servers' / f'{mc_version}-{loader_version}'
    if (target / '.installed').exists():
        return target
    installer_info = next(i for i in _get_json(f'{FABRIC_META}/versions/installer') if i.get('stable', True))
    installer = download(installer_info['url'], CACHE / 'fabric' / f'fabric-installer-{installer_info["version"]}.jar')
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    # The installer only needs Java 8; before macOS 11 it must have an AWT that loads there.
    java = java_for(8) if _old_macos() else java_for(max(required_java(mc_version), 8), exact=False)
    result = subprocess.run([str(java), '-jar', str(installer), 'server', '-dir', str(target), '-mcversion', mc_version,
                             '-loader', loader_version], capture_output=True, text=True, timeout=1800)
    if result.returncode != 0 or not (target / 'fabric-server-launch.jar').exists():
        raise RuntimeError(f'Fabric installer failed:\n{result.stdout[-2000:]}{result.stderr[-2000:]}')
    # Use our cached, sha1-verified vanilla jar instead of the installer's own download.
    shutil.copy2(vanilla_server_jar(mc_version), target / 'server.jar')
    (target / '.installed').write_text('ok\n')
    return target


def modrinth_newest(project: str, mc_version: str, loader: str = 'fabric') -> str:
    """The newest release of a Modrinth project for mc_version and loader (its version number)."""
    import urllib.parse
    query = urllib.parse.urlencode({'game_versions': json.dumps([mc_version]), 'loaders': json.dumps([loader])})
    versions = _get_json(f'https://api.modrinth.com/v2/project/{project}/version?{query}')
    if not versions:
        raise LookupError(f'no {project} release for Minecraft {mc_version} ({loader})')
    return versions[0]['version_number']


def fabric_api_for(mc_version: str) -> str:
    """The newest Fabric API release on Modrinth for mc_version (its version number)."""
    return modrinth_newest('fabric-api', mc_version)


def fabric_api_jar(version: str) -> Path:
    """A Fabric API release as players install it (the bundled jar from Modrinth).
    Fabric's Maven only has stub jars for very old releases."""
    return modrinth_file('fabric-api', version)


# ---------------------------------------------------------------------------
# Forge
# ---------------------------------------------------------------------------

FORGE_MAVEN = 'https://maven.minecraftforge.net/net/minecraftforge/forge'


def forge_server_dir(forge_version: str) -> Path:
    """A Forge server installed with the official installer (cached per version).

    forge_version is the full Maven version, e.g. '1.7.10-10.13.4.1614-1.7.10'.
    Returns the install directory (libraries/, the vanilla jar and the Forge jar).
    """
    target = CACHE / 'forge' / forge_version
    marker = target / '.installed'
    if marker.exists():
        return target
    base = f'{FORGE_MAVEN}/{forge_version}/forge-{forge_version}-installer.jar'
    sha1 = _get(base + '.sha1').decode().split()[0]
    installer = download(base, CACHE / 'forge' / f'forge-{forge_version}-installer.jar', sha1=sha1)
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    mc_version = forge_version.split('-')[0]
    java = java_for(required_java(mc_version))
    result = subprocess.run([str(java), '-jar', str(installer), '--installServer'], cwd=target,
                            capture_output=True, text=True, timeout=1800)
    if result.returncode != 0:
        raise RuntimeError(f'Forge installer failed:\n{result.stdout[-2000:]}{result.stderr[-2000:]}')
    if mc_version == '1.5.2':
        _prepare_fml_152_server(target)
    marker.write_text('ok\n')
    return target


NEOFORGE_MAVEN = 'https://maven.neoforged.net/releases/net/neoforged/neoforge'


def neoforge_server_dir(neoforge_version: str, mc_version: str) -> Path:
    """A NeoForge server installed with the official installer (SHA-1 checked, cached).

    Returns the install directory: libraries/ and the launch argument files
    (libraries/net/neoforged/neoforge/<version>/unix_args.txt, win_args.txt).
    """
    target = CACHE / 'neoforge' / neoforge_version
    marker = target / '.installed'
    if marker.exists():
        return target
    base = f'{NEOFORGE_MAVEN}/{neoforge_version}/neoforge-{neoforge_version}-installer.jar'
    sha1 = _get(base + '.sha1').decode().split()[0]
    installer = download(base, CACHE / 'neoforge' / f'neoforge-{neoforge_version}-installer.jar', sha1=sha1)
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    java = java_for(required_java(mc_version))
    result = subprocess.run([str(java), '-jar', str(installer), '--install-server', str(target)], cwd=target,
                            capture_output=True, text=True, timeout=1800)
    if result.returncode != 0:
        raise RuntimeError(f'NeoForge installer failed:\n{result.stdout[-2000:]}{result.stderr[-2000:]}')
    marker.write_text('ok\n')
    return target


def neoforge_args_file(neoforge_version: str) -> str:
    """The installer's argument file for launching the server (relative to the server)."""
    name = 'win_args.txt' if platform.system() == 'Windows' else 'unix_args.txt'
    return f'libraries/net/neoforged/neoforge/{neoforge_version}/{name}'


# FML for 1.5.2 checks lib/ for these files (by SHA-1) and downloads missing ones from
# files.minecraftforge.net/fmllibs, which no longer exists. The installer fetched the jars
# into libraries/; the deobfuscation data survives on the Internet Archive, and its SHA-1
# is the one pinned in Forge's own fmlversion.properties.
_FML_152_LIBS = {
    'argo-small-3.2.jar': 'net/sourceforge/argo/argo/3.2-small/argo-3.2-small.jar',
    'guava-14.0-rc3.jar': 'com/google/guava/guava/14.0-rc3/guava-14.0-rc3.jar',
    'asm-all-4.1.jar': 'org/ow2/asm/asm-all/4.1/asm-all-4.1.jar',
    'bcprov-jdk15on-148.jar': 'org/bouncycastle/bcprov-jdk15on/148/bcprov-jdk15on-148.jar',
    'scala-library.jar': 'org/scala-lang/scala-library/2.10.0-custom/scala-library-2.10.0-custom.jar',
}
_FML_152_DEOBF_URL = ('https://web.archive.org/web/20140626042316id_/'
                      'http://files.minecraftforge.net/fmllibs/deobfuscation_data_1.5.2.zip')
_FML_152_DEOBF_SHA1 = '446e55cd986582c70fcf12cb27bc00114c5adfd9'


def fml_152_deobfuscation_data() -> Path:
    """FML 1.5.2's deobfuscation data, which a client needs in lib/ too."""
    return download(_FML_152_DEOBF_URL, CACHE / 'forge' / 'deobfuscation_data_1.5.2.zip', _FML_152_DEOBF_SHA1)


def _prepare_fml_152_server(target: Path) -> None:
    lib = target / 'lib'
    lib.mkdir(exist_ok=True)
    for name, path in _FML_152_LIBS.items():
        shutil.copy2(target / 'libraries' / path, lib / name)
    shutil.copy2(fml_152_deobfuscation_data(), lib / 'deobfuscation_data_1.5.2.zip')
    # The Forge jar's manifest puts minecraft_server.jar on its class path.
    shutil.copy2(target / 'minecraft_server.1.5.2.jar', target / 'minecraft_server.jar')


def forge_args_file(forge_version: str) -> str:
    """Forge 1.17+: the installer's argument file for launching the server (relative to it)."""
    name = 'win_args.txt' if platform.system() == 'Windows' else 'unix_args.txt'
    return f'libraries/net/minecraftforge/forge/{forge_version}/{name}'


def forge_server_jar(install_dir: Path) -> str:
    """Name of the jar that starts an installed Forge server."""
    # 1.7.10+: forge-<version>.jar; 1.5.2/1.6.4: minecraftforge-universal-<version>.jar.
    candidates = sorted(p.name for pattern in ('forge-*.jar', 'minecraftforge-universal-*.jar')
                        for p in install_dir.glob(pattern) if 'installer' not in p.name)
    if not candidates:
        raise FileNotFoundError(f'No Forge server jar in {install_dir}')
    return candidates[0]


# ---------------------------------------------------------------------------
# Paper
# ---------------------------------------------------------------------------

PAPER_API = 'https://fill.papermc.io/v3/projects/paper'


def paper_server_jar(mc_version: str) -> Path:
    """The newest stable Paper build for mc_version (cached; SHA-256 checked)."""
    cached = sorted((CACHE / 'paper').glob(f'paper-{mc_version}-*.jar')) if (CACHE / 'paper').exists() else []
    if cached:
        return cached[-1]
    builds = _get_json(f'{PAPER_API}/versions/{mc_version}/builds')
    build = next((b for b in builds if b.get('channel') == 'STABLE'), builds[0])
    download_info = build['downloads']['server:default']
    data = _get(download_info['url'])
    if hashlib.sha256(data).hexdigest() != download_info['checksums']['sha256']:
        raise RuntimeError(f'SHA-256 mismatch for {download_info["url"]}')
    dest = CACHE / 'paper' / download_info['name']
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_bytes(data)
    return dest


PURPUR_API = 'https://api.purpurmc.org/v2/purpur'


def purpur_server_jar(mc_version: str) -> Path:
    """The newest successful Purpur build for mc_version (cached; MD5 checked, the only
    checksum Purpur's API publishes)."""
    cached = sorted((CACHE / 'purpur').glob(f'purpur-{mc_version}-*.jar')) if (CACHE / 'purpur').exists() else []
    if cached:
        return cached[-1]
    build = _get_json(f'{PURPUR_API}/{mc_version}/latest')
    data = _get(f"{PURPUR_API}/{mc_version}/{build['build']}/download")
    if hashlib.md5(data).hexdigest() != build['md5']:
        raise RuntimeError(f"MD5 mismatch for Purpur {mc_version} build {build['build']}")
    dest = CACHE / 'purpur' / f"purpur-{mc_version}-{build['build']}.jar"
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_bytes(data)
    return dest


BUILDTOOLS_URL = 'https://hub.spigotmc.org/jenkins/job/BuildTools/lastSuccessfulBuild/artifact/target/BuildTools.jar'


def spigot_server_jar(mc_version: str) -> Path:
    """Spigot for mc_version, built with SpigotMC's BuildTools (Spigot publishes no server
    jars; BuildTools downloads Mojang's server and compiles Spigot locally). Cached; the
    first build of a version takes several minutes and needs git."""
    dest = CACHE / 'spigot' / f'spigot-{mc_version}.jar'
    if dest.exists():
        return dest
    work = CACHE / 'spigot' / 'buildtools'
    work.mkdir(parents=True, exist_ok=True)
    tools = work / 'BuildTools.jar'
    if not tools.exists():
        tools.write_bytes(_get(BUILDTOOLS_URL))
    java = java_for(required_java(mc_version))
    result = subprocess.run([str(java), '-jar', str(tools), '--rev', mc_version, '--output-dir', str(dest.parent),
                             '--disable-java-check'], cwd=work, capture_output=True, text=True, timeout=3600)
    if result.returncode != 0 or not dest.exists():
        raise RuntimeError(f'BuildTools failed for Spigot {mc_version}:\n{result.stdout[-3000:]}{result.stderr[-2000:]}')
    return dest


# ---------------------------------------------------------------------------
# Client launcher
# ---------------------------------------------------------------------------

def portablemc_command(mc_version: str) -> list:
    """Command prefix that runs portablemc for a client of mc_version.

    Minecraft 1.12.2 and older use LWJGL 2, which has no Apple Silicon natives, so on
    arm64 macOS those clients run under Rosetta: portablemc itself must then run as
    x86_64 so it installs Intel natives to match the (Intel) Java 8.
    """
    minor = release(mc_version)[0]
    run = str(Path(__file__).with_name('portablemc_run.py'))
    if not (platform.system() == 'Darwin' and platform.machine() == 'arm64' and minor <= 12):
        return [sys.executable, run]
    venv = CACHE / 'portablemc-x86_64'
    python = venv / 'bin' / 'python3'
    if not python.exists():
        subprocess.run(['arch', '-x86_64', '/usr/bin/python3', '-m', 'venv', str(venv)], check=True)
        subprocess.run(['arch', '-x86_64', str(python), '-m', 'pip', 'install', '-q', 'portablemc>=4.4,<5'], check=True)
    return ['arch', '-x86_64', str(python), run]


LWJGL2_090_MAC_NATIVES = 'https://libraries.minecraft.net/org/lwjgl/lwjgl/lwjgl-platform/2.9.0/lwjgl-platform-2.9.0-natives-osx.jar'
LWJGL2_090_MAC_NATIVES_SHA1 = '6621b382cb14cc409b041d8d72829156a87c31aa'
LWJGL2_MAC_NATIVES = ('https://libraries.minecraft.net/org/lwjgl/lwjgl/lwjgl-platform/2.9.2-nightly-20140822/'
                      'lwjgl-platform-2.9.2-nightly-20140822-natives-osx.jar')


GLFW_MAC = 'https://github.com/glfw/glfw/releases/download/3.3.8/glfw-3.3.8.bin.MACOS.zip'
GLFW_MAC_SHA1 = '68f75362e2dc8e52f31e83b4faef9fe21bf8aabb'


def glfw_mac_library() -> Path:
    """The official GLFW 3.3.8 macOS build (universal library), extracted once."""
    out = CACHE / 'natives' / 'glfw-3.3.8-macos' / 'libglfw.3.dylib'
    if not out.exists():
        archive = download(GLFW_MAC, CACHE / 'natives' / 'glfw-3.3.8.bin.MACOS.zip', GLFW_MAC_SHA1)
        with zipfile.ZipFile(archive) as z:
            data = z.read('glfw-3.3.8.bin.MACOS/lib-universal/libglfw.3.dylib')
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_bytes(data)
    return out


def portablemc_start_options(mc_version: str, loader: str = 'fabric') -> list:
    """Extra 'portablemc start' options a client needs on this machine.

    Profiles that pin LWJGL 2.9.1 (e.g. Forge 1.7.10) only ship liblwjgl.jnilib for macOS,
    which Java 8 does not load; Mojang's own macOS profiles use 2.9.2-nightly's .dylib.
    """
    minor = release(mc_version)[0]
    if platform.system() == 'Darwin' and platform.machine() == 'arm64' and 13 <= minor <= 18 \
            and required_java(mc_version) >= 17:
        # Java 17 runs natively on Apple Silicon, but these versions' LWJGL 3.2 has no
        # arm64 natives; portablemc swaps in LWJGL 3.3.1 (the version 1.19 ships).
        return ['--lwjgl', '3.3.1']
    if platform.system() == 'Darwin' and 13 <= minor <= 17 and (
            mc_version == '1.16.1' or minor == 17 or (loader in ('forge', 'neoforge') and minor <= 16)):
        # Their GLFW (in LWJGL 3.2) looks up display names in a way recent macOS fails
        # ("Failed to find service port for display"), and 1.16.1, 1.17.x and Forge's early
        # loading window (1.14-1.16) turn that GLFW error into a crash. GLFW 3.3.3+ asks
        # NSScreen instead, so LWJGL loads GLFW 3.3.8 (Java 8 and 16 run here as Intel, which
        # matches these versions' Intel-only LWJGL natives). Only there: under Rosetta it
        # draws some of 1.14.1's blocks with the missing-model stand-in (clay, snowy grass,
        # leaves), and the others only log the error and go on.
        return [f'--jvm-args=-Dorg.lwjgl.glfw.libname={glfw_mac_library()}']
    if platform.system() != 'Darwin' or minor > 12:
        return []
    if mc_version in ('1.5.2', '1.6.4'):
        # These profiles load LWJGL 2.9.0, whose classes crash against the 2.9.2 library;
        # use 2.9.0's own (a .jnilib, which Java 8 only loads named .dylib).
        jar = download(LWJGL2_090_MAC_NATIVES, CACHE / 'natives' / 'lwjgl-platform-2.9.0-natives-osx.jar',
                       LWJGL2_090_MAC_NATIVES_SHA1)
        out = CACHE / 'natives' / 'lwjgl-2.9.0-osx'
        if not (out / 'liblwjgl.dylib').exists():
            out.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(jar) as natives:
                (out / 'liblwjgl.dylib').write_bytes(natives.read('liblwjgl.jnilib'))
                (out / 'openal.dylib').write_bytes(natives.read('openal.dylib'))
    else:
        jar = download(LWJGL2_MAC_NATIVES, CACHE / 'natives' / 'lwjgl-platform-2.9.2-nightly-natives-osx.jar')
        out = CACHE / 'natives' / 'lwjgl-2.9.2-osx'
        if not (out / 'liblwjgl.dylib').exists():
            zipfile.ZipFile(jar).extractall(out)
    options = ['--exclude-lib', 'org.lwjgl.lwjgl:lwjgl-platform']
    for name in ('liblwjgl.dylib', 'openal.dylib'):
        options += ['--include-bin', str(out / name)]
    return options



def lwjgl2_java(java: Path) -> Path:
    """A wrapper around java that drops -XstartOnFirstThread, which portablemc passes on
    macOS for every version. That flag is meant for LWJGL 3; with LWJGL 2, Forge 1.12.2
    starts without a usable OpenGL context ("glGenLists returned an ID of 0"), and Forge
    1.5.2 never closes its setup window (AWT on the main thread)."""
    wrapper = CACHE / 'java-wrappers' / (hashlib.sha1(str(java).encode()).hexdigest()[:12] + '-lwjgl2-java')
    script = ('#!/bin/sh\n'
              'for a in "$@"; do shift; [ "$a" = "-XstartOnFirstThread" ] || set -- "$@" "$a"; done\n'
              f'exec "{java}" "$@"\n')
    if not wrapper.exists() or wrapper.read_text() != script:
        wrapper.parent.mkdir(parents=True, exist_ok=True)
        wrapper.write_text(script)
        wrapper.chmod(0o755)
    return wrapper

# ---------------------------------------------------------------------------
# Java
# ---------------------------------------------------------------------------

def _java_major(java: Path) -> Optional[int]:
    try:
        out = subprocess.run([str(java), '-version'], capture_output=True, text=True, timeout=180).stderr
    except (OSError, subprocess.TimeoutExpired):
        return None
    match = re.search(r'version "(\d+)(?:\.(\d+))?', out)
    if not match:
        return None
    major = int(match.group(1))
    return int(match.group(2)) if major == 1 and match.group(2) else major


def gradlew(project: Path) -> str:
    """A Gradle project's wrapper, as a full path (Windows looks up a command elsewhere than
    in the folder it runs in, and needs gradlew.bat)."""
    return str(Path(project) / ('gradlew.bat' if os.name == 'nt' else 'gradlew'))


def kill_tree(pid: int) -> None:
    """Kills a process the harness started in its own process group, and everything it
    started (the game JVM under a launcher): the group, or on Windows the process tree."""
    if os.name == 'nt':
        subprocess.run(['taskkill', '/T', '/F', '/PID', str(pid)], capture_output=True)
        return
    import signal
    try:
        os.killpg(pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        pass


JAVA = 'java.exe' if os.name == 'nt' else 'java'


def _javas_in(base: Path) -> list:
    """The java executables of the JDKs unpacked in base (macOS keeps them in Contents/Home)."""
    return list(base.glob(f'*/bin/{JAVA}')) + list(base.glob(f'*/Contents/Home/bin/{JAVA}'))


def _local_jdks():
    candidates = []
    for key, value in os.environ.items():
        if key.startswith('JAVA_HOME'):
            candidates.append(Path(value) / 'bin' / JAVA)
    if platform.system() == 'Darwin':
        out = subprocess.run(['/usr/libexec/java_home', '-V'], capture_output=True, text=True).stderr
        candidates += [Path(line.split('"')[-1].strip()) / 'bin' / 'java'
                       for line in out.splitlines() if line.strip().startswith(('1.', '2', '3', '4', '5', '6', '7', '8', '9'))]
    for base in (Path('/usr/lib/jvm'), Path('/Library/Java/JavaVirtualMachines'), CACHE / 'jdks'):
        candidates += _javas_in(base)
    return [c for c in candidates if c.exists()]


# Temurin from its January 2026 builds on (8u482, 17.0.18, 21.0.10; every 25) is built for
# macOS 11 and later: its AWT links frameworks macOS 10.15 has only inside JavaVM.framework, so
# whatever touches AWT there fails to load it (a world's icon, a 1.20.5+ client, the Fabric
# installer, NeoForm's source transformer). These are the last ones built for 10.9 or 10.12.
OLD_MACOS_JDKS = {8: 'jdk8u472-b08', 17: 'jdk-17.0.17+10', 21: 'jdk-21.0.9+10'}


def _old_macos() -> bool:
    return platform.system() == 'Darwin' and int(platform.mac_ver()[0].split('.')[0] or 11) < 11


def old_macos_limit(mc_version: str, what: str = 'its client') -> Optional[str]:
    """Why what (something of mc_version's that loads AWT: its client, a Forge or NeoForge mod
    build, Paper's server) cannot run on this Mac, or None: before macOS 11, Java 25's AWT
    does not load, and mc_version may need Java 25."""
    if _old_macos() and required_java(mc_version) >= 25:
        return f'{mc_version} needs Java 25, whose AWT ({what} loads it) needs macOS 11 or later'
    return None


MOJANG_RUNTIMES = 'https://launchermeta.mojang.com/v1/products/java-runtime/2ec0cc96c44e5a76b9c8b7c39df7210883d12871/all.json'


def legacy_client_java() -> Optional[Path]:
    """Before macOS 11, the java of Mojang's own Java 8 runtime (jre-legacy, what its launcher
    runs these clients with), for clients that need Java 8; elsewhere None. Built against the
    macOS 10.8 SDK, it keeps AppKit's older rules: a current Java 8 (built against 10.15's)
    gets 10.15's, under which LWJGL 2 setting up its window off the main thread (Forge's splash
    screen, or a game started without -XstartOnFirstThread) stops the game with SIGILL."""
    if not _old_macos():
        return None
    target = CACHE / 'jdks' / 'mojang-jre-legacy-mac-os'
    java = target / 'jre.bundle' / 'Contents' / 'Home' / 'bin' / 'java'
    if java.exists():
        return java
    entry = _get_json(MOJANG_RUNTIMES)['mac-os']['jre-legacy'][0]
    files = _get_json(entry['manifest']['url'])['files']
    staging = target.with_name(target.name + '.partial')
    for path, info in files.items():
        dest = staging / path
        if info['type'] == 'directory':
            dest.mkdir(parents=True, exist_ok=True)
        elif info['type'] == 'link':
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.unlink(missing_ok=True)
            dest.symlink_to(info['target'])
        else:
            raw = info['downloads']['raw']
            download(raw['url'], dest, raw['sha1'])
            if info.get('executable'):
                dest.chmod(0o755)
    staging.rename(target)
    return java


def gradle_args(java_release=None) -> List[str]:
    """Gradle options for the harness's mod builds: before macOS 11, the JDKs whose AWT loads
    there (OLD_MACOS_JDKS, and Java 25 for builds that do not need it) and none Gradle would
    download itself, whose AWT does not. A build whose toolchain is another release (Java 16
    for 1.17.1) names it, and gets that JDK too. Elsewhere none."""
    if not _old_macos():
        return []
    majors = {*OLD_MACOS_JDKS, 25} | ({int(java_release)} if java_release else set())
    homes = [str(java_for(major).resolve().parents[1]) for major in sorted(majors)]
    return ['-Porg.gradle.java.installations.auto-download=false', '-Porg.gradle.java.installations.auto-detect=false',
            '-Porg.gradle.java.installations.paths=' + ','.join(homes)]


def _download_jdk(major: int) -> Path:
    system = {'Darwin': 'mac', 'Linux': 'linux', 'Windows': 'windows'}[platform.system()]
    machine = platform.machine().lower()
    archs = ['aarch64', 'x64'] if machine in ('arm64', 'aarch64') else ['x64']
    pinned = OLD_MACOS_JDKS.get(major) if _old_macos() else None
    name = f'temurin-{pinned}' if pinned else f'temurin-{major}'
    last_error = None
    for arch in archs:  # Java 8 has no macOS aarch64 build; fall back to x64 (Rosetta)
        url = (f'https://api.adoptium.net/v3/binary/version/{urllib.parse.quote(pinned)}/{system}/{arch}/jdk/hotspot/normal/eclipse'
               if pinned else f'https://api.adoptium.net/v3/binary/latest/{major}/ga/{system}/{arch}/jdk/hotspot/normal/eclipse')
        archive = CACHE / 'jdks' / (f'{name}-{system}-{arch}' + ('.zip' if system == 'windows' else '.tar.gz'))
        target = CACHE / 'jdks' / f'{name}-{arch}'
        existing = _javas_in(target)
        if existing:
            # Already installed (its version check failed, e.g. timed out on a busy machine):
            # never delete a JDK another process may be running.
            return existing[0]
        try:
            download(url, archive)
        except Exception as e:  # noqa: BLE001 - try the next architecture
            last_error = e
            continue
        # Extract next to it and rename into place, so no process sees a half-written JDK.
        staging = target.with_name(f'{target.name}.{os.getpid()}.tmp')
        if staging.exists():
            shutil.rmtree(staging)
        if archive.suffix == '.zip':
            zipfile.ZipFile(archive).extractall(staging)
        else:
            tarfile.open(archive).extractall(staging, filter='tar')
        try:
            staging.rename(target)
        except OSError:  # another process installed it meanwhile
            shutil.rmtree(staging, ignore_errors=True)
        archive.unlink(missing_ok=True)  # 100-200 MB the unpacked JDK makes needless
        java = _javas_in(target)[0]
        java.chmod(0o755)
        return java
    raise RuntimeError(f'Could not download JDK {major}: {last_error}')


def java_for(major: int, exact: bool = True) -> Path:
    """A java executable of the given major version.

    By default the exact major version is used (a local JDK if one exists, otherwise a
    Temurin download), because old Minecraft versions and loaders break on newer Java.
    With exact=False the closest newer local JDK is accepted.
    """
    local = _local_jdks()
    if major in OLD_MACOS_JDKS and _old_macos():  # only the pinned one: newer builds' AWT does not load here
        pinned = CACHE / 'jdks' / f'temurin-{OLD_MACOS_JDKS[major]}-x64'
        local = [j for j in local if pinned in j.parents or _java_major(j) != major]
    found = [(v, j) for j in local if (v := _java_major(j)) is not None]
    exact_matches = [j for v, j in found if v == major]
    if exact_matches:
        return exact_matches[0]
    if not exact:
        newer = sorted((v, str(j)) for v, j in found if v > major)
        if newer:
            return Path(newer[0][1])
    return _download_jdk(major)
