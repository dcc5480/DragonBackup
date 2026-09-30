"""Download and cache everything needed to run test servers.

Cache location: $MCBACKUP_HARNESS_CACHE, default ~/.cache/mcbackup-harness.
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
import tarfile
import urllib.request
import zipfile
from pathlib import Path
from typing import Optional

CACHE = Path(os.environ.get('MCBACKUP_HARNESS_CACHE', Path.home() / '.cache' / 'mcbackup-harness'))
VERSION_MANIFEST = 'https://piston-meta.mojang.com/mc/game/version_manifest_v2.json'
FABRIC_META = 'https://meta.fabricmc.net/v2'
FABRIC_MAVEN = 'https://maven.fabricmc.net'
USER_AGENT = 'mcbackup-test-harness (github.com/dcc5480/Minecraft-Compression)'


def _get(url: str) -> bytes:
    request = urllib.request.Request(url, headers={'User-Agent': USER_AGENT})
    with urllib.request.urlopen(request, timeout=120) as response:
        return response.read()


def _get_json(url: str):
    return json.loads(_get(url))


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

def fabric_server_jar(mc_version: str, loader_version: Optional[str] = None) -> Path:
    """Fabric's server launcher for mc_version (downloads the game on first start)."""
    if loader_version is None:
        loaders = _get_json(f'{FABRIC_META}/versions/loader/{mc_version}')
        loader_version = next(l['loader']['version'] for l in loaders if l['loader'].get('stable', True))
    installers = _get_json(f'{FABRIC_META}/versions/installer')
    installer = next(i['version'] for i in installers if i.get('stable', True))
    url = f'{FABRIC_META}/versions/loader/{mc_version}/{loader_version}/{installer}/server/jar'
    return download(url, CACHE / 'fabric' / f'fabric-server-{mc_version}-{loader_version}-{installer}.jar')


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
    installer = download(f'{FORGE_MAVEN}/{forge_version}/forge-{forge_version}-installer.jar',
                         CACHE / 'forge' / f'forge-{forge_version}-installer.jar')
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    mc_version = forge_version.split('-')[0]
    java = java_for(required_java(mc_version))
    result = subprocess.run([str(java), '-jar', str(installer), '--installServer'], cwd=target,
                            capture_output=True, text=True, timeout=1800)
    if result.returncode != 0:
        raise RuntimeError(f'Forge installer failed:\n{result.stdout[-2000:]}{result.stderr[-2000:]}')
    marker.write_text('ok\n')
    return target


def forge_server_jar(install_dir: Path) -> str:
    """Name of the jar that starts an installed Forge server."""
    candidates = sorted(p.name for p in install_dir.glob('forge-*.jar') if 'installer' not in p.name)
    if not candidates:
        raise FileNotFoundError(f'No Forge server jar in {install_dir}')
    return candidates[0]


# ---------------------------------------------------------------------------
# Java
# ---------------------------------------------------------------------------

def _java_major(java: Path) -> Optional[int]:
    try:
        out = subprocess.run([str(java), '-version'], capture_output=True, text=True, timeout=30).stderr
    except (OSError, subprocess.TimeoutExpired):
        return None
    match = re.search(r'version "(\d+)(?:\.(\d+))?', out)
    if not match:
        return None
    major = int(match.group(1))
    return int(match.group(2)) if major == 1 and match.group(2) else major


def _local_jdks():
    candidates = []
    for key, value in os.environ.items():
        if key.startswith('JAVA_HOME'):
            candidates.append(Path(value) / 'bin' / 'java')
    if platform.system() == 'Darwin':
        out = subprocess.run(['/usr/libexec/java_home', '-V'], capture_output=True, text=True).stderr
        candidates += [Path(line.split('"')[-1].strip()) / 'bin' / 'java'
                       for line in out.splitlines() if line.strip().startswith(('1.', '2', '3', '4', '5', '6', '7', '8', '9'))]
    for base in (Path('/usr/lib/jvm'), Path('/Library/Java/JavaVirtualMachines')):
        if base.exists():
            candidates += list(base.glob('*/bin/java')) + list(base.glob('*/Contents/Home/bin/java'))
    candidates += list((CACHE / 'jdks').glob('*/bin/java')) + list((CACHE / 'jdks').glob('*/Contents/Home/bin/java'))
    return [c for c in candidates if c.exists()]


def _download_jdk(major: int) -> Path:
    system = {'Darwin': 'mac', 'Linux': 'linux', 'Windows': 'windows'}[platform.system()]
    machine = platform.machine().lower()
    archs = ['aarch64', 'x64'] if machine in ('arm64', 'aarch64') else ['x64']
    last_error = None
    for arch in archs:  # Java 8 has no macOS aarch64 build; fall back to x64 (Rosetta)
        url = f'https://api.adoptium.net/v3/binary/latest/{major}/ga/{system}/{arch}/jdk/hotspot/normal/eclipse'
        archive = CACHE / 'jdks' / (f'temurin-{major}-{system}-{arch}' + ('.zip' if system == 'windows' else '.tar.gz'))
        try:
            download(url, archive)
        except Exception as e:  # noqa: BLE001 - try the next architecture
            last_error = e
            continue
        target = CACHE / 'jdks' / f'temurin-{major}-{arch}'
        if target.exists():
            shutil.rmtree(target)
        if archive.suffix == '.zip':
            zipfile.ZipFile(archive).extractall(target)
        else:
            tarfile.open(archive).extractall(target, filter='tar')
        java = next(iter(list(target.glob('*/bin/java')) + list(target.glob('*/Contents/Home/bin/java'))))
        java.chmod(0o755)
        return java
    raise RuntimeError(f'Could not download JDK {major}: {last_error}')


def java_for(major: int, exact: bool = True) -> Path:
    """A java executable of the given major version.

    By default the exact major version is used (a local JDK if one exists, otherwise a
    Temurin download), because old Minecraft versions and loaders break on newer Java.
    With exact=False the closest newer local JDK is accepted.
    """
    found = [(v, j) for j in _local_jdks() if (v := _java_major(j)) is not None]
    exact_matches = [j for v, j in found if v == major]
    if exact_matches:
        return exact_matches[0]
    if not exact:
        newer = sorted((v, str(j)) for v, j in found if v > major)
        if newer:
            return Path(newer[0][1])
    return _download_jdk(major)
