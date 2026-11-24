#!/usr/bin/env python3
"""How much slower the engine's own deflate (its port of zlib, which rebuilds jars and, where
Java's zlib is not standard, restored chunks) is than Java's zlib on this machine.

    python3 tools/zlib_speed.py [FILE_OR_FOLDER ...]

Deflates, at levels 6 and 9, the test chunk corpus, the engine's own jar entry by entry, and
any jars, region files or folders given, with both, and prints the time each took, how many
times as long the port takes, and whether both wrote the same bytes. On an Apple M3 Pro it
took 1.26x at level 6 and 1.33x at level 9 on these inputs (1.18x on a large pack's jars); a
machine where the port takes much longer (a warning past 1.5x) recompresses and restores jars
more slowly. Only reads its inputs.
"""
import re
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from java_cli import CLI_JAR, java_env, java_executable  # noqa: E402


def main():
    inputs = [str(REPO / 'tests' / 'fixtures' / 'corpus'), str(CLI_JAR)] + sys.argv[1:]
    p = subprocess.run([java_executable(), '-Xmx2g', '-cp', str(CLI_JAR), 'io.github.dcc5480.dragonbackup.core.io.zlib.DeflateSpeed',
                        *inputs], env=java_env(), capture_output=True, text=True)
    print(p.stdout, end='')
    if p.returncode:
        print(p.stderr[-2000:], end='')
        sys.exit(p.returncode)
    ratios = [float(r) for r in re.findall(r'port takes ([0-9.]+)x', p.stdout)]
    if ratios and max(ratios) > 1.5:
        print(f'WARNING: the port takes {max(ratios):.2f}x as long as Java\'s zlib here (1.26-1.33x measured on macOS)')


if __name__ == '__main__':
    main()
