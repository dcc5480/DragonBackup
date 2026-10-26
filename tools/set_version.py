"""Set Dragon Backup's version everywhere it is written: every loader's and the plugin's
gradle.properties (mod_version), the engine's core/build.gradle, and RULES_VERSION (the
version the rule files' comments name). The test mods keep their own version.

    python3 tools/set_version.py 0.2.0

Versions follow docs/building.md#versions. A CLI test checks that they all agree.
"""
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
SEMVER = re.compile(r'^\d+\.\d+\.\d+(-[0-9A-Za-z.-]+)?$')


def replace(path: Path, pattern: str, value: str) -> None:
    text = path.read_text()
    new, n = re.subn(pattern, lambda m: m.group(1) + value + m.group(2), text, flags=re.M)
    if n != 1:
        sys.exit(f'{path}: expected one version line, found {n}')
    if new != text:
        path.write_text(new)
        print(f'{path.relative_to(REPO)}: {value}')


def main() -> None:
    if len(sys.argv) != 2 or not SEMVER.match(sys.argv[1]):
        sys.exit('usage: set_version.py MAJOR.MINOR.PATCH[-PRERELEASE]')
    version = sys.argv[1]
    for props in sorted(REPO.glob('*/gradle.properties')):
        if re.search(r'^mod_version\s*=', props.read_text(), re.M):
            replace(props, r'^(mod_version\s*=\s*)\S+()', version)
    replace(REPO / 'core' / 'build.gradle', r"^(version = ')[^']+(')", version)
    replace(REPO / 'mod-common' / 'src' / 'main' / 'java' / 'io' / 'github' / 'dcc5480' / 'dragonbackup' / 'DragonBackupConfig.java',
            r'(RULES_VERSION = ")[^"]+(")', version)


if __name__ == '__main__':
    main()
