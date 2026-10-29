#!/usr/bin/env python3
"""Compile (or build) the Fabric mod locally for entries of the CI matrix.

Reads the Fabric matrix from .github/workflows/build.yml so local checks and CI use the
same versions. Examples:

    python3 tools/build_fabric_matrix.py                  # compileJava for every entry
    python3 tools/build_fabric_matrix.py 1.14.1 1.21.11   # only these versions
    python3 tools/build_fabric_matrix.py --task build 1.14.1
"""
import argparse
import re
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
WORKFLOW = REPO / '.github' / 'workflows' / 'build.yml'
PROPS = ['mc_version', 'yarn_mappings', 'fabric_loader_version', 'fabric_version',
         'java_release', 'loom_version', 'yarn_use_v2']
OPTIONAL_PROPS = ['minecraft_range']


def fabric_matrix():
    text = WORKFLOW.read_text()
    section = text.split('build-fabric:', 1)[1].split('\n  build-', 1)[0]
    entries = []
    section = re.sub(r"^\s*#.*\n", "", section, flags=re.M)
    for block in re.split(r'\n\s*- mc_version:', section)[1:]:
        block = 'mc_version:' + block
        entry = dict(re.findall(r'(\w+):\s*"?([^"\n]+?)"?\s*$', block, re.M))
        entries.append(entry)
    return entries


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('versions', nargs='*', help='Minecraft versions to build (default: all)')
    parser.add_argument('--task', default='compileJava')
    parser.add_argument('--minecraft-range', help="override the Minecraft versions the jar accepts (e.g. '*')")
    args = parser.parse_args()

    entries = [e for e in fabric_matrix() if not args.versions or e['mc_version'] in args.versions]
    if not entries:
        sys.exit('No matching Fabric matrix entries')

    failed = []
    for entry in entries:
        # The wrapper as a full path: Windows looks up commands elsewhere, and needs gradlew.bat.
        cmd = [str(REPO / 'fabric-mod' / ('gradlew.bat' if sys.platform == 'win32' else 'gradlew')), args.task, '--no-daemon', '-q',
               f"-Pminecraft_version={entry['mc_version']}"]
        cmd += [f'-P{key}={entry[key]}' for key in PROPS[1:]]
        cmd += [f'-P{key}={entry[key]}' for key in OPTIONAL_PROPS if key in entry]
        if args.minecraft_range:
            cmd.append(f'-Pminecraft_range={args.minecraft_range}')
        log = REPO / 'tmp' / f"fabric-{args.task}-{entry['mc_version']}.log"
        log.parent.mkdir(exist_ok=True)
        with log.open('w') as fh:
            code = subprocess.call(cmd, cwd=REPO / 'fabric-mod', stdout=fh, stderr=subprocess.STDOUT)
        status = 'OK  ' if code == 0 else 'FAIL'
        print(f"{status} {entry['mc_version']:8s} (experimental={entry.get('experimental')}) log: {log.relative_to(REPO)}")
        if code != 0:
            failed.append(entry['mc_version'])
    sys.exit(1 if failed else 0)


if __name__ == '__main__':
    main()
