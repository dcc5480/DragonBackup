"""Makes a store with an older engine, for tests/ci/test_store_upgrades.py.

    python3 tools/make_store_fixture.py COMMIT OUT.zip

Builds that commit's command-line tool (a git worktree, removed after), backs up three
versions of a small world made from the test corpus with it, and writes OUT.zip: the
store, and expected.json with the SHA-256 of every file of each version, which the test
compares restores with after the current engine has read (and upgraded) the store.
"""
import hashlib
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import zipfile
from collections import defaultdict
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from mcdata.region import RegionFileWriter  # noqa: E402

CORPUS = REPO / 'tests' / 'fixtures' / 'corpus' / '1.21.11'
UUID = '0e8b1e9c-1f2a-4c3b-9d4e-5f6a7b8c9d0e'


def write_world(root: Path, index: int) -> None:
    """Version index of the world: the corpus series' chunks, level.dat, a player file (the
    private section from format 10 on) and a log that grows (an append diff from format 8 on)."""
    groups = defaultdict(dict)
    for i, path in enumerate(sorted((CORPUS / 'series').glob(f'*.{index}.bin'))):
        folder = 'entities' if path.name.startswith('entities_') else 'region'
        groups[f'{folder}/r.0.0.mca'][(i % 32, i // 32)] = path.read_bytes()
    for rel, chunks in groups.items():
        writer = RegionFileWriter(root / rel)
        for (x, z), blob in chunks.items():
            writer.add_chunk(x, z, blob, timestamp=1700000000 + index)
        writer.finalize()
    (root / 'level.dat').write_bytes((CORPUS / 'files' / f'{index % 2}_level.dat').read_bytes())
    (root / 'playerdata').mkdir(exist_ok=True)
    (root / 'playerdata' / f'{UUID}.dat').write_bytes(bytes([index]) * 300)
    (root / 'logs').mkdir(exist_ok=True)
    (root / 'logs' / 'latest.log').write_text(''.join(f'[{i:02d}:00:00] line {i}\n' for i in range(40 * (index + 1))))


def hashes(root: Path) -> dict:
    return {p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(root.rglob('*')) if p.is_file()}


def main():
    commit, out = sys.argv[1], Path(sys.argv[2]).resolve()
    # Snapshots record the world's path: /tmp names no user or machine, unlike the usual temporary folder.
    work = Path(tempfile.mkdtemp(prefix='store-fixture-', dir='/tmp' if os.path.isdir('/tmp') else None))
    tree = work / 'tree'
    subprocess.run(['git', 'worktree', 'add', '--detach', str(tree), commit], cwd=REPO, check=True)
    try:
        subprocess.run(['./gradlew', '-q', 'cliJar'], cwd=tree / 'core', check=True)
        jar = tree / 'core' / 'build' / 'libs' / 'dragonbackup-cli.jar'
        world, store = work / 'world', work / 'store'
        world.mkdir()
        # The option's name in commits before 2026-12-31.
        help_text = (tree / 'core' / 'src' / 'main' / 'resources' / 'dragonbackup' / 'cli-help.txt').read_text(encoding='utf-8')
        world_only = '--no-game-folder' if '--no-game-folder' in help_text else '--no-environment'
        expected = []
        for index in range(3):
            write_world(world, index)
            subprocess.run(['java', '-jar', str(jar), '--store', str(store), 'backup', str(world), world_only],
                           check=True, stdout=subprocess.DEVNULL)
            expected.append(hashes(world))
        for db in store.rglob('store.db'):
            with sqlite3.connect(db) as conn:  # the write-ahead log into the database, so it is one file
                conn.execute('PRAGMA wal_checkpoint(TRUNCATE)')
        out.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
            z.writestr('expected.json', json.dumps({'commit': commit, 'snapshots': expected}, indent=1, sort_keys=True))
            for p in sorted(store.rglob('*')):
                # Not the logs, which name this machine's temporary folder.
                if p.is_file() and p.name not in ('write.lock', 'store.db-wal', 'store.db-shm') and 'logs' not in p.parts:
                    info = zipfile.ZipInfo('store/' + p.relative_to(store).as_posix(), (2026, 1, 1, 0, 0, 0))
                    info.compress_type = zipfile.ZIP_DEFLATED
                    z.writestr(info, p.read_bytes())
        print(f'{out}: {out.stat().st_size} bytes')
    finally:
        subprocess.run(['git', 'worktree', 'remove', '--force', str(tree)], cwd=REPO)
        shutil.rmtree(work, ignore_errors=True)


if __name__ == '__main__':
    main()
