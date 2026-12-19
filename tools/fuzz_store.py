"""Fuzzes the engine with damaged and crafted copies of a small store.

    python3 tools/fuzz_store.py [--cases 300] [--seed N] [--workers 4] [--out DIR]

Backs up three versions of a small world (the test corpus's chunks, a growing log, a
copied file, a player file in the private section), then makes damaged copies of that store,
one change each: bytes changed, cut short or swapped in store.db, the manifests, payloads
or the private section; a stored row's data replaced (flipped bytes, cut short, another row's,
or a stream that inflates to a gigabyte); a row's numbers set to extremes; a manifest's path
replaced by one leading out of the folder. On each copy it runs list, verify --deep, a
restore, and one of restore-files, find, stats, remove, rewrite or delete, with a small
heap (--heap) and a time limit, and flags:

  crash     an error other than a clean refusal (the stack trace's exception is not an
            IOException or the store's own; out of memory; a stack overflow)
  hang      a command that ran past --timeout
  escape    a file written outside the restore's folder and the store
  silent    verify --deep and the restore succeeded, but the restored world differs from
            the one backed up (store data, not manifests: a manifest has no checksum, so
            a manifest change that still reads is restored as it says)

Noted, not flagged, as nothing records a checksum of them: a region's timestamp table
(region_timestamps) changed, and a chunk diff's compression (chunks.compression: what the
restore compresses the rebuilt chunk with, gzip or zlib, say). Either restores as changed:
the same chunks, with other save times or compressed another valid way. A restored region
file is not the backed-up file byte for byte (only its chunks and timestamps are), so its
whole-file hash cannot stand in. Minecraft does not read those times to load chunks.

Failing cases are kept under OUT/failures/<case>/ (the damaged store, the change, each
command's output); the rest are deleted. Prints a summary and writes OUT/summary.json.
Exits 1 if anything was flagged.
"""
import argparse
import hashlib
import json
import os
import random
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import zipfile
import zlib
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / 'tools'))
from java_cli import java_command, java_env  # noqa: E402
from make_store_fixture import write_world  # noqa: E402

# Exceptions a damaged store may end in: the engine's own refusals and I/O errors.
CLEAN = re.compile(r'^(java\.io\.\w+|java\.nio\.file\.\w+|java\.util\.zip\.\w+|java\.sql\.\w+|org\.sqlite\.\w+'
                   r'|io\.github\.dcc5480\.dragonbackup\.[\w.$]+)$')
EXCEPTION_LINE = re.compile(r'^(?:Exception in thread "[^"]*" |Caused by: )?([\w.$]+(?:Exception|Error))\b')
VERSIONS = 3


def make_world(root: Path, index: int) -> None:
    write_world(root, index)
    (root / 'notes.txt').write_text('hello world\n' * 200 * (index + 1))  # grows: an append diff
    (root / 'copy.txt').write_text('hello world\n' * 400)  # the same as notes.txt v1: stored once
    # A jar stored by entries: a class the same in every version, one that changes, in a file renamed each time.
    (root / 'mods').mkdir(exist_ok=True)
    for old_jar in (root / 'mods').glob('*.jar'):
        old_jar.unlink()
    with zipfile.ZipFile(root / 'mods' / f'example-{index}.jar', 'w', zipfile.ZIP_DEFLATED) as z:
        for name, text in (('com/example/Same.class', 'public static final ' * 300), ('com/example/Edited.class', 'getBlockState ' * 400 + str(index))):
            info = zipfile.ZipInfo(name, (2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, text)


def tree_hashes(root: Path) -> dict:
    return {p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(root.rglob('*')) if p.is_file()}


def run(cmd, cwd, timeout):
    start = time.monotonic()
    try:
        p = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, timeout=timeout,
                           env={**java_env(), 'DRAGONBACKUP_DEBUG': '1'}, errors='replace')
        return p.returncode, p.stdout, p.stderr, time.monotonic() - start
    except subprocess.TimeoutExpired as e:
        out = e.stdout.decode(errors='replace') if isinstance(e.stdout, bytes) else (e.stdout or '')
        err = e.stderr.decode(errors='replace') if isinstance(e.stderr, bytes) else (e.stderr or '')
        return None, out, err, time.monotonic() - start


def unclean(stderr: str):
    """The first exception in stderr that is not a clean refusal, or None."""
    for line in stderr.splitlines():
        m = EXCEPTION_LINE.match(line.strip())
        if m and not CLEAN.match(m.group(1)):
            return m.group(1)
    return None


# ------------------------------------------------------------------ changes to a store copy

def bomb(kind: str) -> bytes:
    """A stream that inflates to 1 GiB of zeros (about 1 MB)."""
    c = zlib.compressobj(9, zlib.DEFLATED, {'zlib': 15, 'raw': -15, 'gzip': 31}[kind])
    block = bytes(1 << 20)
    return b''.join(c.compress(block) for _ in range(1024)) + c.flush()


BOMBS = {}


def some_bomb(rng):
    kind = rng.choice(['zlib', 'raw', 'gzip', 'lz4'])
    if kind not in BOMBS:
        if kind == 'lz4':
            # An LZ4Block header claiming a 2 GB block (Minecraft's chunk type 4).
            BOMBS[kind] = b'LZ4Block' + bytes([0x26]) + (16).to_bytes(4, 'little') \
                + (0x7FFFFFF0).to_bytes(4, 'little') + bytes(4) + bytes(16)
        else:
            BOMBS[kind] = bomb(kind)
    return kind, BOMBS[kind]


def mutate_bytes(data: bytes, rng) -> (bytes, str):
    if not data:
        return b'\x00', 'empty file given a byte'
    how = rng.choice(['flip', 'flip', 'cut', 'zero', 'swap', 'garbage'])
    b = bytearray(data)
    if how == 'flip':
        n = rng.choice([1, 1, 2, 8, 64])
        for _ in range(n):
            i = rng.randrange(len(b))
            b[i] ^= 1 << rng.randrange(8)
        return bytes(b), f'{n} bit(s) flipped'
    if how == 'cut':
        at = rng.randrange(len(b))
        return bytes(b[:at]), f'cut to {at} of {len(b)} bytes'
    if how == 'zero':
        at = rng.randrange(len(b))
        n = min(len(b) - at, rng.choice([16, 512, 4096]))
        b[at:at + n] = bytes(n)
        return bytes(b), f'{n} bytes zeroed at {at}'
    if how == 'swap' and len(b) > 64:
        n = rng.choice([16, 512, 4096])
        n = min(n, len(b) // 2)
        i, j = rng.randrange(len(b) - n), rng.randrange(len(b) - n)
        b[i:i + n], b[j:j + n] = data[j:j + n], data[i:i + n]
        return bytes(b), f'{n} bytes at {i} and {j} swapped'
    at = rng.randrange(len(b))
    n = rng.choice([8, 100, 4096])
    b[at:at + n] = bytes(rng.randrange(256) for _ in range(n))
    return bytes(b), f'{n} random bytes at {at}'


ROW_TABLES = {  # table: (blob column, key columns, number columns)
    'chunks': ('data', ('region_id', 'cx', 'cz', 'version'), ('version', 'is_diff', 'compression', 'cx', 'cz')),
    'files': ('data', ('path', 'version'), ('version', 'is_diff', 'encoding', 'size', 'parts')),
    'file_parts': ('data', ('key',), ('encoding',)),
    'jar_groups': ('data', ('id',), ('id', 'hash')),
    'region_timestamps': ('data', ('region_id', 'version'), ('version',)),
    'chunk_volatile': ('data', ('region_id', 'version'), ('version',)),
}
EXTREMES = [-1, 0, 1, 2, 3, 4, 255, 65536, 2 ** 31 - 1, -2 ** 31, 2 ** 40]


def mutate_row(db: Path, rng) -> str:
    con = sqlite3.connect(db)
    try:
        tables = [t for t in ROW_TABLES if con.execute(f'SELECT count(*) FROM {t}').fetchone()[0]]
        if not tables:
            return 'no rows'
        table = rng.choice(tables)
        blob, keys, numbers = ROW_TABLES[table]
        if table == 'jar_groups':
            blob = rng.choice(['data', 'meta'])
        rowid = rng.choice([r[0] for r in con.execute(f'SELECT rowid FROM {table}')])
        row = con.execute(f'SELECT {", ".join(keys)}, {blob} FROM {table} WHERE rowid = ?', (rowid,)).fetchone()
        where = ', '.join(f'{k}={v!r}' if not isinstance(v, bytes) else f'{k}={v.hex()[:16]}' for k, v in zip(keys, row))
        how = rng.choice(['bytes', 'bytes', 'bomb', 'other', 'number', 'number'])
        if how == 'number':
            col = rng.choice(numbers)
            value = rng.choice(EXTREMES)
            try:
                con.execute(f'UPDATE {table} SET {col} = ? WHERE rowid = ?', (value, rowid))
            except sqlite3.IntegrityError:
                return f'{table} ({where}): {col} = {value} refused by SQLite'
            con.commit()
            return f'{table} ({where}): {col} = {value}'
        if how == 'bomb':
            kind, data = some_bomb(rng)
            prefix = row[-1][:rng.choice([0, 1, 5])] if row[-1] else b''
            new, what = prefix + data, f'a {kind} stream of 1 GiB after {len(prefix)} byte(s) of the old data'
        elif how == 'other':
            others = [r[0] for r in con.execute(f'SELECT {blob} FROM {table} WHERE rowid != ? LIMIT 50', (rowid,))]
            if not others:
                return 'no other row'
            new, what = rng.choice(others), "another row's data"
        else:
            new, what = mutate_bytes(row[-1] or b'', rng)
        con.execute(f'UPDATE {table} SET {blob} = ? WHERE rowid = ?', (new, rowid))
        con.commit()
        return f'{table} ({where}): {what}'
    finally:
        con.close()


ESCAPES = ['../escape.txt', '../../escape.txt', '../../../escape.txt', 'a/../../escape.txt', '/ESCAPE/escape.txt',
           '..', '.', '', 'a//b', 'C:\\escape.txt', '..\\escape.txt', 'region/../../escape.txt']


def mutate_json(path: Path, rng, outside: Path) -> str:
    raw = path.read_bytes()
    gz = path.suffix == '.gz'
    text = zlib.decompress(raw, 31) if gz else raw
    doc = json.loads(text)
    spots = []  # (container, key) of every value

    def walk(v):
        if isinstance(v, dict):
            for k in list(v):
                spots.append((v, k))
                walk(v[k])
        elif isinstance(v, list):
            for i in range(len(v)):
                spots.append((v, i))
                walk(v[i])
    walk(doc)
    if not spots:
        return 'nothing to change'
    how = rng.choice(['value', 'value', 'escape', 'drop'])
    container, key = rng.choice(spots)
    if how == 'escape':
        # A path key (or string value) replaced by one leading out of the folder.
        string_keys = [(c, k) for c, k in spots if isinstance(c, dict) and isinstance(k, str) and ('/' in k or '.' in k)]
        target = rng.choice(ESCAPES).replace('/ESCAPE', str(outside))
        if string_keys and rng.random() < 0.7:
            c, k = rng.choice(string_keys)
            c[target] = c.pop(k)
            what = f'key {k!r} renamed {target!r}'
        else:
            strings = [(c, k) for c, k in spots if isinstance(c[k], str)]
            if not strings:
                return 'no strings'
            c, k = rng.choice(strings)
            what = f'{k!r}: {c[k][:40]!r} -> {target!r}'
            c[k] = target
    elif how == 'drop':
        old = container[key]
        if isinstance(container, dict):
            del container[key]
        else:
            container.pop(key)
        what = f'{key!r} ({type(old).__name__}) dropped'
    else:
        old = container[key]
        new = rng.choice([None, True, -1, 0, 2 ** 31, 2 ** 63, 1e308, 'x', '', [], {}, [1, 2], {'a': 1}, 'a' * 10000])
        container[key] = new
        what = f'{key!r}: {json.dumps(old)[:40]} -> {json.dumps(new)[:40]}'
    out = json.dumps(doc).encode()
    path.write_bytes(_gzip(out) if gz else out)
    return what


def _gzip(data: bytes) -> bytes:
    c = zlib.compressobj(6, zlib.DEFLATED, 31)
    return c.compress(data) + c.flush()


def mutate(store: Path, rng, outside: Path) -> str:
    files = sorted(p for p in store.rglob('*') if p.is_file() and p.name != 'write.lock' and '/logs/' not in p.as_posix())
    dbs = [p for p in files if p.name == 'store.db']
    jsons = [p for p in files if p.name.endswith('.json') or p.name.endswith('.json.gz')]
    target = rng.choice(['row', 'row', 'row', 'db-bytes', 'json', 'json', 'json-bytes'])
    if target == 'row':
        db = rng.choice(dbs)
        return f'{db.relative_to(store)} row {mutate_row(db, rng)}'
    if target == 'json':
        p = rng.choice(jsons)
        return f'{p.relative_to(store)}: {mutate_json(p, rng, outside)}'
    p = rng.choice(dbs if target == 'db-bytes' else jsons)
    data, what = mutate_bytes(p.read_bytes(), rng)
    p.write_bytes(data)
    return f'{p.relative_to(store)}: {what}'


# ------------------------------------------------------------------ a case

EDITS = [
    ['restore-files', '{v}', 'out-files', '--path', 'logs/'],
    ['find', 'hello'],
    ['stats'],
    ['remove', '--path', 'logs/'],
    ['rewrite', 'hello', 'bye'],
    ['delete', '{v}'],
    ['move-private', '--path', 'notes.txt', '--leave-copies'],
]


def listing(root: Path, skip=()) -> set:
    out = set()
    for dirpath, dirnames, filenames in os.walk(root):
        rel = Path(dirpath).relative_to(root).as_posix()
        if any(rel == s or rel.startswith(s + '/') for s in skip):
            dirnames[:] = []
            continue
        out.update(f'{rel}/{n}' for n in filenames)
    return out


# The store and the restores' output folders (a failed restore's set aside as <folder>.incomplete).
OWN_FOLDERS = ('inner/store', 'inner/out', 'inner/out-files', 'inner/out.incomplete', 'inner/out-files.incomplete')


def run_case(n, args, base, originals, work):
    rng = random.Random(f'{args.seed}-{n}')
    case = work / f'case-{n}'
    outside = work / f'outside-{n}'
    outside.mkdir()
    (case / 'inner').mkdir(parents=True)
    store = case / 'inner' / 'store'
    shutil.copytree(base, store)
    change = mutate(store, rng, outside)
    data_change = 'row' in change.split(':')[0] or 'store.db' in change.split(':')[0]
    before = listing(case, skip=OWN_FOLDERS)
    java = java_command([f'-Xmx{args.heap}'])
    v = str(rng.randrange(VERSIONS))
    edit = [a.replace('{v}', v) for a in rng.choice(EDITS)]
    steps = [['list'], ['verify', 'all', '--deep'], ['restore', v, 'out'], edit]
    results, flags = [], []
    for step in steps:
        code, out, err, secs = run([*java, '-q', '--threads', '2', '--store', 'store', *step], case / 'inner', args.timeout)
        results.append({'command': step, 'exit': code, 'seconds': round(secs, 1),
                        'stdout': out[-2000:], 'stderr': err[-6000:]})
        if code is None:
            flags.append(('hang', ' '.join(step)))
        else:
            bad = unclean(err)
            if bad:
                flags.append(('crash', f'{" ".join(step)}: {bad}'))
    after = listing(case, skip=OWN_FOLDERS)
    escaped = sorted(after - before) + sorted(f'outside/{p}' for p in listing(outside))
    if escaped:
        flags.append(('escape', ', '.join(escaped[:5])))
    verify, restore = results[1], results[2]
    if data_change and verify['exit'] == 0 and restore['exit'] == 0:
        got = tree_hashes(case / 'inner' / 'out')
        if got != originals[int(v)]:
            diff = sorted(set(got.items()) ^ set(originals[int(v)].items()))
            kind = 'note' if 'row region_timestamps' in change or re.search(r'row chunks .*: compression = ', change) else 'silent'
            flags.append((kind, f'snapshot {v}: {", ".join(sorted({p for p, _ in diff}))[:200]}'))
    record = {'case': n, 'change': change, 'snapshot': v, 'flags': flags,
              'exits': [r['exit'] for r in results], 'messages': [first_error(r['stderr']) for r in results]}
    if any(kind != 'note' for kind, _ in flags) and args.keep_failures:
        dest = args.out / 'failures' / f'case-{n}'
        shutil.rmtree(dest, ignore_errors=True)
        shutil.copytree(case, dest, ignore=shutil.ignore_patterns('out', 'out-files'))
        (dest / 'case.json').write_text(json.dumps({**record, 'results': results}, indent=1))
    shutil.rmtree(case, ignore_errors=True)
    shutil.rmtree(outside, ignore_errors=True)
    return record


def first_error(stderr):
    for line in stderr.splitlines():
        if line.startswith('Error:'):
            return line[:200]
    return None


def main():
    ap = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    ap.add_argument('--cases', type=int, default=300)
    ap.add_argument('--seed', type=int, default=int(time.time()))
    ap.add_argument('--workers', type=int, default=max(1, min(4, (os.cpu_count() or 2) // 2)))
    ap.add_argument('--timeout', type=float, default=120, help='seconds per command (default 120)')
    ap.add_argument('--heap', default='256m', help="the engine's heap (default 256m)")
    ap.add_argument('--out', type=Path, default=REPO / 'tmp' / 'fuzz')
    ap.add_argument('--no-keep-failures', dest='keep_failures', action='store_false')
    args = ap.parse_args()
    args.out = args.out.resolve()
    args.out.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix='fuzz-', dir=args.out))
    try:
        world, base = work / 'world', work / 'base'
        world.mkdir()
        originals = []
        java = java_command()
        for i in range(VERSIONS):
            make_world(world, i)
            originals.append(tree_hashes(world))
            p = subprocess.run([*java, '-q', '--store', str(base), 'backup', str(world), '--no-environment'],
                               capture_output=True, text=True, env=java_env())
            if p.returncode:
                raise SystemExit(f'backup {i} failed: {p.stderr}')
        for i in range(VERSIONS):
            out = work / f'check-{i}'
            subprocess.run([*java, '-q', '--store', str(base), 'restore', str(i), str(out)], check=True,
                           capture_output=True, env=java_env())
            if tree_hashes(out) != originals[i]:
                raise SystemExit(f'the undamaged store does not restore snapshot {i} exactly')
            shutil.rmtree(out)
        print(f'seed {args.seed}, {args.cases} cases, {args.workers} workers, heap {args.heap}', flush=True)
        records, counts, start = [], {}, time.monotonic()
        with ThreadPoolExecutor(args.workers) as pool:
            futures = [pool.submit(run_case, n, args, base, originals, work) for n in range(args.cases)]
            for i, f in enumerate(futures, 1):
                r = f.result()
                records.append(r)
                for kind, detail in r['flags']:
                    counts[kind] = counts.get(kind, 0) + 1
                    print(f'  case {r["case"]}: {kind}: {detail}\n    change: {r["change"]}', flush=True)
                if i % 25 == 0:
                    print(f'{i}/{args.cases} cases, {time.monotonic() - start:.0f} s, flagged: {counts or "none"}', flush=True)
        refused = sum(1 for r in records if any(e not in (0, None) for e in r['exits'][:3]))
        summary = {'seed': args.seed, 'cases': args.cases, 'flagged': counts, 'refused_or_failed_cleanly': refused,
                   'seconds': round(time.monotonic() - start), 'records': records}
        (args.out / 'summary.json').write_text(json.dumps(summary, indent=1))
        print(f'done: {args.cases} cases in {summary["seconds"]} s; {refused} refused cleanly by verify, list or '
              f'restore; flagged: {counts or "none"}; {args.out / "summary.json"}')
        return 1 if any(k != 'note' for k in counts) else 0
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == '__main__':
    sys.exit(main())
