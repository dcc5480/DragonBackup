#!/usr/bin/env python3
"""Build a diff dictionary from backup stores (how src/dragonbackup/data/diff-dictionary-<id>.bin were made).

    python3 tools/build_diff_dictionary.py --out NEW.bin STORE [STORE ...]

Every stored diff is rewritten in the current layout (store format 4's compact layout;
--layout 3 for the format 3 maps dictionary 1 was trained on), with its base named by
version only. Each store contributes equally: up to 200 KB of diff msgpack (the first
2 KiB of each diff, chunk and NBT file diffs alike), drawn with a fixed seed. zstd's dictionary trainer
(Python 3.14's compression.zstd) picks the most useful segments, and the last 32 KiB of
its content (where it puts the best ones) becomes the zlib preset dictionary.

Shipped dictionaries never change: stored diffs name the dictionary they were compressed
with. A better dictionary is added under the next id (see dragonbackup.chunk_diff), and both
engines keep reading the old ones.

Dictionary 1 (format 3 layout) was built from 18 series: the 12 generated series (Alpha
to 1.21.11), the LOTR and the-1710-pack modded 1.7.10 worlds, and vanilla 1.14.1 and
1.21.11 worlds (normal and flat). Built without a given world, it compressed that world's
diffs to 42.8% of their former size on average (with the shorter base reference of
format 3).

Dictionary 2 (format 4 layout) was built from 20 stores: those series plus the 26.3 and
modded 1.21.11 series (tools/compare_diff_dictionaries.py has the measurements).
"""
import argparse
import random
import sqlite3
import sys
import zlib
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / 'src'))

SIZE = 32768
PER_SOURCE = 200_000
PREFIX = 2048


def store_samples(store: Path, layout: int = 4) -> list:
    """The msgpack payloads of every stored diff in the given layout, base named by version only."""
    from dragonbackup.chunk_diff import decode_diff_payload, deserialize_diff, pack_compact_diff, uses_compact_diff
    conn = sqlite3.connect(store / 'store.db')
    try:
        rows = [bytes(d) for (d,) in conn.execute('SELECT data FROM chunks WHERE is_diff = 1')]
        rows += [bytes(d) for (d,) in conn.execute('SELECT data FROM files WHERE is_diff = 1')
                 if bytes(d)[:1] not in (b'\x03', b'\x04')]  # not append diffs (file_encoding.py)
    finally:
        conn.close()
    out = []
    for data in rows:
        diff = deserialize_diff(data)
        diff.base_hash = ':' + str(diff.base_hash).rsplit(':', 1)[-1]
        if layout == 4:
            out.append(pack_compact_diff(diff))
        else:
            out.append(format3_msgpack(diff))
    return out


def format3_msgpack(diff) -> bytes:
    import msgpack
    from dragonbackup.chunk_diff import _pack_ext, _serialize_value
    data = {'base': diff.base_hash, 'ops': [{'p': p, 'o': o.value, 'v': _serialize_value(v)} for p, o, v in diff.operations]}
    if diff.file_meta:
        data['file'] = diff.file_meta
    return msgpack.packb(data, use_bin_type=True, default=_pack_ext)


def build(sources: dict) -> bytes:
    """A dictionary from {source name: [diff msgpack, ...]}."""
    from compression.zstd import train_dict
    samples = []
    for name in sorted(sources):
        items = list(sources[name])
        random.Random(zlib.crc32(name.encode())).shuffle(items)
        taken = 0
        for item in items:
            samples.append(item[:PREFIX])
            taken += min(len(item), PREFIX)
            if taken >= PER_SOURCE:
                break
    return train_dict(samples, SIZE + 2048).dict_content[-SIZE:]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('stores', nargs='+', type=Path)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--layout', type=int, choices=(3, 4), default=4)
    args = parser.parse_args()
    sources = {store.resolve().as_posix(): store_samples(store, args.layout) for store in args.stores}
    args.out.write_bytes(build(sources))
    print(f'Wrote {args.out} from {sum(map(len, sources.values()))} diffs in {len(sources)} stores')


if __name__ == '__main__':
    main()
