#!/usr/bin/env python3
"""Check that the Java engine writes the same store as the Python engine.

For each world series, both engines back up every snapshot into separate stores. Then:
  * every stored chunk/file version must match: same full/diff choice, same content
    hash, same full bytes, and for diffs the same msgpack payload (before zlib);
  * the manifests must reference the same versions (region-file hash keys differ by
    design: Python records BLAKE3, Java XXH3);
  * each engine must restore the other's store exactly (compared with the source world).

    python3 tools/java_parity.py                     # all generated series
    python3 tools/java_parity.py 1.21.11 1.7.10       # selected versions
    python3 tools/java_parity.py --series DIR [DIR..] # explicit snapshot folders
"""
import argparse
import glob
import gzip
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
GENERATED = REPO / 'Sample Worlds' / 'Generated'
sys.path.insert(0, str(REPO / 'src'))
sys.path.insert(0, str(REPO / 'tools'))
from compare_worlds import compare  # noqa: E402

CLI_JAR = Path(os.environ.get('DRAGONBACKUP_CLI_JAR') or REPO / 'core' / 'build' / 'libs' / 'dragonbackup-cli.jar')
_frozen_jar = None
_command = None


def java_env():
    env = dict(os.environ)
    if 'JAVA_HOME' not in env:
        jdk = Path.home() / '.cache/dragonbackup-harness/jdks/temurin-21-aarch64'
        homes = sorted(jdk.glob('*/Contents/Home'))
        if homes:
            env['JAVA_HOME'] = str(homes[0])
    return env


def java_executable():
    home = java_env().get('JAVA_HOME')
    if home:
        exe = Path(home) / 'bin' / ('java.exe' if os.name == 'nt' else 'java')
        if exe.exists():
            return str(exe)
    return 'java'


def java_command():
    """[java, -jar, jar] for the Java CLI. The jar is copied once per run, so rebuilding
    it (e.g. by a mod build) cannot change the engine under a running comparison."""
    global _frozen_jar, _command
    if _command is not None:
        return _command
    if _frozen_jar is None:
        if not CLI_JAR.exists():
            raise SystemExit('Build the Java CLI first: (cd core && ./gradlew cliJar)')
        import tempfile
        _frozen_jar = Path(tempfile.mkdtemp(prefix='dragonbackup-cli-')) / 'dragonbackup-cli.jar'
        shutil.copy2(CLI_JAR, _frozen_jar)
    java = java_executable()
    flag = '--enable-native-access=ALL-UNNAMED'  # Java 17+; 24+ warns about sqlite-jdbc without it
    ok = subprocess.run([java, flag, '-version'], capture_output=True).returncode == 0
    _command = [java, *([flag] if ok else []), '-jar', str(_frozen_jar)]
    return _command


def run(cmd, env=None):
    start = time.perf_counter()
    proc = subprocess.run(cmd, capture_output=True, text=True, env=env)
    if proc.returncode != 0:
        err = proc.stderr if len(proc.stderr) < 6000 else proc.stderr[:3000] + '\n...\n' + proc.stderr[-2000:]
        raise SystemExit(f'FAILED: {" ".join(map(str, cmd))}\n{proc.stdout[-3000:]}{err}')
    return time.perf_counter() - start


def py_cli(store, *args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    return run([sys.executable, '-m', 'dragonbackup', '-q', '--store', str(store), *args], env)


def java_cli(store, *args, threads=None):
    extra = ['--threads', str(threads)] if threads else []
    return run([*java_command(), '-q', *extra, '--store', str(store), *args], java_env())


def rows(store, table):
    """Yields (key, (is_diff, data, content_hash)) ordered by key, streaming from SQLite."""
    conn = sqlite3.connect(store / 'store.db')
    try:
        if table == 'chunk_volatile':
            q = ('SELECT r.path, c.version, c.data FROM chunk_volatile c JOIN regions r ON r.region_id = c.region_id '
                 'ORDER BY r.path, c.version')
            for path, v, data in conn.execute(q):
                yield (path, v), (0, bytes(data), None)
        elif table == 'chunks':
            q = ('SELECT r.path, c.cx, c.cz, c.version, c.is_diff, c.data, c.content_hash '
                 'FROM chunks c JOIN regions r ON r.region_id = c.region_id ORDER BY r.path, c.cx, c.cz, c.version')
            for path, cx, cz, v, d, data, h in conn.execute(q):
                yield (path, cx, cz, v), (d, bytes(data), h)
        else:
            # Full versions as their content: the engines' zlib builds may compress the same
            # bytes differently, and a version stored as the same content as another is that
            # content (file_encoding.py).
            from dragonbackup.file_encoding import DEFLATE, SAME_AS, decode_same_as, inflate
            q = 'SELECT path, version, is_diff, data, content_hash, encoding FROM files ORDER BY path, version'
            for path, v, d, data, h, encoding in conn.execute(q):
                data = bytes(data)
                if encoding == SAME_AS:
                    target = conn.execute('SELECT data, encoding FROM files WHERE path = ? AND version = ?',
                                          decode_same_as(data)).fetchone()
                    data, encoding = (bytes(target[0]), target[1]) if target else (b'', 0)
                if encoding == DEFLATE:
                    data = inflate(data)
                yield (path, v), (d, data, h)
    finally:
        conn.close()


def merged(a, b):
    """Merge two key-ordered streams: yields (key, value_a or None, value_b or None)."""
    ia, ib = iter(a), iter(b)
    na, nb = next(ia, None), next(ib, None)
    while na is not None or nb is not None:
        if nb is None or (na is not None and na[0] < nb[0]):
            yield na[0], na[1], None
            na = next(ia, None)
        elif na is None or nb[0] < na[0]:
            yield nb[0], None, nb[1]
            nb = next(ib, None)
        else:
            yield na[0], na[1], nb[1]
            na, nb = next(ia, None), next(ib, None)


def payload(store, version):
    manifest_path = next(iter(glob.glob(str(store / 'snapshots' / f'*_{version}.json'))))
    manifest = json.load(open(manifest_path))
    from dragonbackup.snapshot_v2 import load_payload_file
    data = load_payload_file(store / 'snapshots', manifest['payload_file'])
    for entry in data['regions'].values():
        if isinstance(entry, dict):
            entry.pop('_file_hash', None)
            entry.pop('_file_xxh3', None)
    return manifest, data


def compare_stores(py_store, java_store, versions):
    problems = []
    counts = {}
    from dragonbackup.chunk_diff import decode_diff_payload
    from dragonbackup.file_encoding import append_base, decode_append, is_append
    for table in ('chunks', 'files', 'chunk_volatile'):
        counts[table] = 0
        for key, va, vb in merged(rows(py_store, table), rows(java_store, table)):
            counts[table] += 1
            if va is None or vb is None:
                problems.append(f'{table} {key}: only in {"python" if va is not None else "java"} store')
                continue
            (da, xa, ha), (db, xb, hb) = va, vb
            if da != db:
                problems.append(f'{table} {key}: python stored {"diff" if da else "full"}, java {"diff" if db else "full"}')
            elif ha != hb:
                problems.append(f'{table} {key}: content hash differs')
            elif da and (is_append(xa) or is_append(xb)):
                if not (is_append(xa) and is_append(xb) and append_base(xa, '')[:2] == append_base(xb, '')[:2]
                        and decode_append(xa) == decode_append(xb)):
                    problems.append(f'{table} {key}: append diff differs')
            elif da:
                if decode_diff_payload(xa) != decode_diff_payload(xb):
                    problems.append(f'{table} {key}: diff payload differs ({len(xa)} vs {len(xb)} bytes)')
            elif xa != xb:
                problems.append(f'{table} {key}: full data differs')
    print(f'    compared {counts["chunks"]} chunk rows, {counts["files"]} file rows and '
          f'{counts["chunk_volatile"]} re-saved chunk rows', flush=True)
    for v in versions:
        (ma, pa), (mb, pb) = payload(py_store, v), payload(java_store, v)
        if pa != pb:
            for section in ('regions', 'other_files'):
                for key in sorted(set(pa[section]) | set(pb[section])):
                    if pa[section].get(key) != pb[section].get(key):
                        problems.append(f'manifest v{v} {section}/{key}: {str(pa[section].get(key))[:120]} != {str(pb[section].get(key))[:120]}')
        for field in ('minecraft_version', 'data_version'):
            if ma.get(field) != mb.get(field):
                problems.append(f'manifest v{v} {field}: python {ma.get(field)!r}, java {mb.get(field)!r}')
        for field in ('resaved_chunks', 'resaved_chunks_size', 'unchanged_chunks', 'diff_chunks'):
            if ma['stats'].get(field) != mb['stats'].get(field):
                problems.append(f'manifest v{v} {field}: python {ma["stats"].get(field)}, java {mb["stats"].get(field)}')
        va, vb = ma['stats'].get('diff_verify'), mb['stats'].get('diff_verify')
        if va != vb:
            problems.append(f'manifest v{v} diff_verify: python {va}, java {vb}')
    return problems


def parity(label, snapshots, work, threads, keep=False):
    work = work / label
    shutil.rmtree(work, ignore_errors=True)
    world = work / 'world'
    stores = {'python': work / 'store-python', 'java': work / 'store-java'}
    times = {'python': 0.0, 'java': 0.0}
    for index, src in enumerate(snapshots):
        for engine, store in stores.items():
            shutil.rmtree(world, ignore_errors=True)
            world.parent.mkdir(parents=True, exist_ok=True)
            if sys.platform == 'darwin':
                subprocess.run(['cp', '-c', '-R', str(src), str(world)], check=True)
            else:
                shutil.copytree(src, world)
            if engine == 'python':
                times[engine] += py_cli(store, 'backup', str(world), '--no-environment')
            else:
                times[engine] += java_cli(store, 'backup', str(world), '--no-environment', threads=threads)
    problems = compare_stores(stores['python'], stores['java'], range(len(snapshots)))
    last = len(snapshots) - 1
    for reader, store in (('python', stores['java']), ('java', stores['python'])):
        out = work / f'restored-by-{reader}'
        (py_cli if reader == 'python' else java_cli)(store, 'restore', str(last), str(out))
        diffs, summary = compare(snapshots[last], out)
        if diffs:
            problems.append(f'{reader} restore of the other store: {summary}: {diffs[:3]}')
        (py_cli if reader == 'python' else java_cli)(store, 'verify', 'all', '--deep')
    size = {e: sum(p.stat().st_size for p in s.rglob('*') if p.is_file()) for e, s in stores.items()}
    status = 'IDENTICAL' if not problems else f'{len(problems)} DIFFERENCE(S)'
    print(f'{label:18s} {len(snapshots)} snapshots  python {times["python"]:6.1f}s {size["python"]/1e6:7.2f}MB  '
          f'java {times["java"]:6.1f}s {size["java"]/1e6:7.2f}MB  {status}', flush=True)
    for p in problems[:15]:
        print('   ', p)
    if not keep:
        shutil.rmtree(work, ignore_errors=True)
    return not problems


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('versions', nargs='*')
    parser.add_argument('--series', nargs='+', type=Path)
    parser.add_argument('--preset', choices=['lotr-1710', 'the-1710-pack'])
    parser.add_argument('--keep', action='store_true', help='keep stores and restored worlds')
    parser.add_argument('--work', type=Path, default=REPO / 'tmp' / 'java-parity')
    parser.add_argument('--threads', type=int, default=None)
    args = parser.parse_args()
    jobs = []
    if args.preset:
        from run_series import PRESETS
        jobs.append((args.preset, PRESETS[args.preset]))
    elif args.series:
        jobs.append((args.series[0].parent.name, args.series))
    else:
        versions = args.versions or sorted(p.name for p in GENERATED.iterdir() if (p / 'series').is_dir())
        for v in versions:
            snaps = sorted((p for p in (GENERATED / v / 'series').iterdir() if p.is_dir() and p.name.rsplit('-', 1)[-1].isdigit()),
                           key=lambda p: int(p.name.rsplit('-', 1)[1]))
            jobs.append((v, snaps))
    ok = all([parity(label, snaps, args.work, args.threads, args.keep) for label, snaps in jobs])
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()
