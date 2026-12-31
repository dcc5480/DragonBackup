"""NBT nested deeper than the engine reads (Nbt.MAX_DEPTH, Minecraft's own limit since 1.7):
a mod, or an old version without the limit, may still write it. Such a chunk or file is
stored whole instead of as a diff, and restores byte for byte."""
import gzip
import struct
import zlib

from conftest import cli
from mcdata.region import RegionFileWriter


def _deep_nbt(depth: int, value: int) -> bytes:
    out = bytearray(b'\x0a\x00\x00')                      # root compound, no name
    out += b'\x03\x00\x0bDataVersion' + struct.pack('>i', 1976)
    out += b'\x0a\x00\x01d' * depth                       # compounds nested in compounds
    out += b'\x03\x00\x01v' + struct.pack('>i', value)
    out += b'\x00' * (depth + 1)
    return bytes(out)


def _write(world, value):
    data = zlib.compress(_deep_nbt(600, value))
    writer = RegionFileWriter(world / 'region' / 'r.0.0.mca')
    writer.add_chunk(0, 0, struct.pack('>IB', len(data) + 1, 2) + data, timestamp=1700000000 + value)
    writer.finalize()
    (world / 'data').mkdir(parents=True, exist_ok=True)
    (world / 'data' / 'deep.dat').write_bytes(gzip.compress(_deep_nbt(600, value), mtime=0))


def test_nbt_deeper_than_the_engine_reads_is_kept_whole(tmp_path):
    store, world = tmp_path / 'store', tmp_path / 'world'
    expected = []
    for value in (1, 2):
        _write(world, value)
        proc = cli('--store', str(store), 'backup', str(world), '--no-game-folder')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        expected.append({p: (world / p).read_bytes() for p in ('region/r.0.0.mca', 'data/deep.dat')})
    for index, files in enumerate(expected):
        out = tmp_path / f'out{index}'
        proc = cli('--store', str(store), 'restore', str(index), str(out))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        for rel, data in files.items():
            assert (out / rel).read_bytes() == data, (index, rel)
