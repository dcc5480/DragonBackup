"""Back up two versions of a world, restore, and require a byte-exact match.

Worlds are assembled from the corpus: version A holds the '.a' side of every chunk
pair, version B the '.b' side, plus unchanged chunks, an empty region file, NBT files
and a binary file. Everything runs through the real CLI.
"""
import os
import struct
import subprocess
import sys
from collections import defaultdict
from pathlib import Path

import pytest
from conftest import CORPUS, REPO, corpus_versions

from compare_worlds import compare
from mcbackup.restore_v2 import RegionFileWriter


def write_world(root: Path, version: str, side: str):
    regions = defaultdict(dict)
    pairs = sorted((CORPUS / version / 'pairs').glob(f'*.{side}.bin')) if (CORPUS / version / 'pairs').exists() else []
    chunks = sorted((CORPUS / version / 'chunks').glob('*.bin'))
    # Changed chunks go in region r.0.0, unchanged corpus chunks in r.1.0.
    for i, path in enumerate(pairs):
        regions['region/r.0.0.mca'][(i % 32, i // 32)] = path.read_bytes()
    for i, path in enumerate(chunks):
        if side == 'b' and i % 5 == 0:
            continue  # some chunks disappear in version B
        regions['region/r.1.0.mca'][(i % 32, i // 32)] = path.read_bytes()
    for rel, chunk_map in regions.items():
        writer = RegionFileWriter(root / rel)
        for (x, z), blob in chunk_map.items():
            writer.add_chunk(x, z, blob, timestamp=1700000000 + x * 7 + z + (side == 'b'))
        writer.finalize()
    empty = RegionFileWriter(root / 'poi' / 'r.5.5.mca')
    empty.timestamps[3] = 12345
    empty.finalize()
    (root / 'region' / 'r.9.9.mca').write_bytes(b'')  # zero-byte region file
    files = sorted((CORPUS / version / 'files').glob('*_level.dat'))
    if files:
        (root / 'level.dat').write_bytes(files[0 if side == 'a' else -1].read_bytes())
    (root / 'icon.png').write_bytes(b'\x89PNG' + (side * 100).encode())


def mcbackup(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    proc = subprocess.run([sys.executable, '-m', 'mcbackup', '-q', *args], env=env,
                          capture_output=True, text=True)
    return proc


@pytest.mark.parametrize('version', corpus_versions())
def test_backup_restore_is_byte_exact(tmp_path, version):
    store, world = tmp_path / 'store', tmp_path / 'world'
    for side in 'ab':
        if world.exists():
            import shutil
            shutil.rmtree(world)
        write_world(world, version, side)
        proc = mcbackup('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr

    proc = mcbackup('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr

    for snapshot, side in ((0, 'a'), (1, 'b')):
        expected = tmp_path / f'expected-{side}'
        write_world(expected, version, side)
        out = tmp_path / f'restored-{snapshot}'
        proc = mcbackup('--store', str(store), 'restore', str(snapshot), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        problems, summary = compare(expected, out)
        assert not problems, f'{summary}: {problems[:5]}'

        # Validation must pass against the restored world (slow path: region bytes differ).
        proc = mcbackup('--store', str(store), 'validate', str(snapshot), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr


def test_validation_detects_corrupted_store(tmp_path):
    import sqlite3
    version = corpus_versions()[0]
    store, world = tmp_path / 'store', tmp_path / 'world'
    write_world(world, version, 'a')
    assert mcbackup('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    out = tmp_path / 'restored'
    assert mcbackup('--store', str(store), 'restore', '0', str(out)).returncode == 0

    conn = sqlite3.connect(store / 'store.db')
    rowid, data = conn.execute('SELECT rowid, data FROM chunks LIMIT 1').fetchone()
    raw = bytearray(__import__('zlib').decompress(data[5:]))
    raw[-2] ^= 0x01  # flip one bit inside the NBT payload
    comp = __import__('zlib').compress(bytes(raw), 6)
    conn.execute('UPDATE chunks SET data = ? WHERE rowid = ?',
                 (struct.pack('>I', len(comp) + 1) + data[4:5] + comp, rowid))
    conn.commit()
    conn.close()
    assert mcbackup('--store', str(store), 'verify', '0').returncode == 0  # rows still exist
    assert mcbackup('--store', str(store), 'verify', 'all', '--deep').returncode != 0
