#!/usr/bin/env python3
"""Compare ways of building a diff dictionary, leave-one-out (see docs/java-engine.md).

For each store in STORES_DIR, a dictionary is built from the other stores and measured on
that store's diffs (raw deflate level 6, as stored), relative to no dictionary. Build the
stores with tools/run_series.py --keep, one per world series, copying each store.db to
STORES_DIR/<name>/store.db.

    python3 tools/compare_diff_dictionaries.py [STORES_DIR]     # default tmp/dict2
"""
import random
import re
import sqlite3
import sys
import zlib
from collections import Counter, defaultdict
from pathlib import Path

import msgpack

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / 'src'))
sys.path.insert(0, str(REPO / 'tools'))
from build_diff_dictionary import build as zstd_build, SIZE  # noqa: E402
from dragonbackup.chunk_diff import decode_diff_payload, diff_dictionary  # noqa: E402

STORES = Path(sys.argv[1]) if len(sys.argv) > 1 else REPO / 'tmp' / 'dict2'
EVAL_CAP = 4000


def samples(store):
    conn = sqlite3.connect(store / 'store.db')
    rows = [bytes(d) for (d,) in conn.execute('SELECT data FROM chunks WHERE is_diff = 1')]
    rows += [bytes(d) for (d,) in conn.execute('SELECT data FROM files WHERE is_diff = 1')
                 if bytes(d)[:1] not in (b'\x03', b'\x04')]  # not append diffs (file_encoding.py)
    conn.close()
    return [decode_diff_payload(d) for d in rows]


def strings(obj, out):
    if isinstance(obj, str):
        out.add(obj)
    elif isinstance(obj, dict):
        for k, v in obj.items():
            strings(k, out)
            strings(v, out)
    elif isinstance(obj, (list, tuple)):
        for v in obj:
            strings(v, out)
    return out


INDEX = re.compile(r'\[(?:Y=)?-?\d+\]|\[(?:xyz|slot|uuid|uuid_pair)=[^\]]*\]')


def candidates(payload):
    """Byte strings worth having in the dictionary from one diff: every string with its
    msgpack header, plus paths cut before each numeric index (Level.TileTicks[54] gives
    Level.TileTicks[ and what follows the index)."""
    obj = msgpack.unpackb(payload, raw=False, strict_map_key=False, ext_hook=msgpack.ExtType)
    out = set()
    for s in strings(obj, set()):
        if len(s) < 3 or len(s) > 200:
            continue
        if INDEX.search(s):
            for part in INDEX.split(s):
                if len(part) >= 3:
                    out.add(part.encode('utf-8', 'surrogatepass'))
            first = INDEX.search(s)
            out.add(s[:first.start() + 1].encode('utf-8', 'surrogatepass'))
        else:
            out.add(msgpack.packb(s))
    return out


DF = {}


def source_df(name, items):
    if name not in DF:
        df = Counter()
        for p in items:
            df.update(candidates(p))
        DF[name] = {t: n / len(items) for t, n in df.items()}
    return DF[name]


def curated(sources, size):
    """Greedy selection by document frequency averaged over sources (each world counts
    equally), skipping strings already contained in a selected one; best last."""
    score = defaultdict(float)
    for name, items in sources.items():
        for token, f in source_df(name, items).items():
            score[token] += f
    for token in score:
        score[token] = (score[token] / len(sources)) * max(0, len(token) - 3)
    chosen, used = [], 0
    for token, sc in sorted(score.items(), key=lambda kv: -kv[1]):
        if sc <= 0 or used + len(token) > size:
            continue
        if any(token in c for c in chosen):
            continue
        absorbed = [c for c in chosen if c in token]
        for c in absorbed:
            chosen.remove(c)
            used -= len(c)
        chosen.append(token)
        used += len(token)
    return b''.join(reversed(chosen))  # best at the end (shortest distances)


def hybrid(sources, curated_size):
    cur = curated(sources, curated_size)
    trained = zstd_build(sources)
    return (trained[-(SIZE - len(cur)):] if len(cur) < SIZE else b'') + cur


def deflated(data, zdict=None):
    c = zlib.compressobj(6, zlib.DEFLATED, -15, zdict=zdict) if zdict else zlib.compressobj(6, zlib.DEFLATED, -15)
    return len(c.compress(data) + c.flush())


def evaluate(items, zdict):
    return sum(deflated(p, zdict) for p in items)


def main():
    names = sorted(p.name for p in STORES.iterdir() if (p / 'store.db').exists())
    data = {n: samples(STORES / n) for n in names}
    data = {n: v for n, v in data.items() if v}
    print('sources:', {n: len(v) for n, v in data.items()})
    methods = {
        'dict1 (shipped)': lambda train: diff_dictionary(1),
        'zstd trainer': lambda train: zstd_build(train),
        'curated 32K': lambda train: curated(train, SIZE),
        'hybrid 8K': lambda train: hybrid(train, 8192),
        'hybrid 16K': lambda train: hybrid(train, 16384),
    }
    totals = defaultdict(list)
    for held in data:
        train = {n: v for n, v in data.items() if n != held}
        items = list(data[held])
        random.Random(1).shuffle(items)
        items = items[:EVAL_CAP]
        base = evaluate(items, None)
        row = [f'{held:20s} {base / 1024:8.0f} KiB']
        for label, make in methods.items():
            ratio = evaluate(items, make(train)) / base
            totals[label].append(ratio)
            row.append(f'{label}: {ratio:5.1%}')
        print('  '.join(row), flush=True)
    print()
    for label, ratios in totals.items():
        print(f'{label:16s} mean {sum(ratios) / len(ratios):6.1%}  worst {max(ratios):6.1%}')


if __name__ == '__main__':
    main()
