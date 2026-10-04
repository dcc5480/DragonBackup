#!/usr/bin/env python3
"""Convert a generated Anvil series (1.7.10, numeric block ids) into pre-1.2 formats.

No official server jars exist before 1.2.5, so to test the older storage formats this
rewrites each snapshot of Sample Worlds/Generated/1.7.10/series into:

- mcregion: region/r.X.Z.mcr with McRegion chunks (Beta 1.3 - 1.1): a flat 32768-byte
  Blocks array (x*2048 + z*128 + y), nibble arrays, 128 blocks tall.
- alpha: one gzipped NBT file per chunk, <x mod 64 in base 36>/<z mod 64>/c.<x>.<z>.dat
  (Alpha and Beta 1.0 - 1.2).

The block, entity and light data is real game output; only the container layout is
converted. Output: Sample Worlds/Generated/legacy-<format>/series/gen-<i>/.
"""
import shutil
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / 'src'))

from dragonbackup.hashing import decompress_chunk_blob  # noqa: E402
from dragonbackup.nbt import Byte, ByteArray, Int, Long, parse_nbt, serialize_nbt, compress_nbt_container  # noqa: E402
from dragonbackup.region import RegionFile  # noqa: E402
from dragonbackup.restore_v2 import RegionFileWriter  # noqa: E402
from dragonbackup.chunk_diff import compress_chunk_payload  # noqa: E402

SOURCE = REPO / 'Sample Worlds' / 'Generated' / '1.7.10' / 'series'
OUT = REPO / 'Sample Worlds' / 'Generated'


def base36(value: int) -> str:
    digits = '0123456789abcdefghijklmnopqrstuvwxyz'
    negative, value = value < 0, abs(value)
    out = ''
    while True:
        out = digits[value % 36] + out
        value //= 36
        if value == 0:
            break
    return ('-' if negative else '') + out


def nibble(array: bytes, index: int) -> int:
    return (array[index >> 1] >> ((index & 1) * 4)) & 15


def to_legacy_level(anvil_level: dict) -> dict:
    blocks = bytearray(32768)
    data, sky, light = bytearray(16384), bytearray(16384), bytearray(16384)
    for section in anvil_level.get('Sections', []):
        base_y = int(section['Y']) * 16
        if base_y >= 128:
            continue
        s_blocks, s_data = section['Blocks'].data, section['Data'].data
        s_sky, s_light = section['SkyLight'].data, section['BlockLight'].data
        for i in range(4096):
            y, z, x = base_y + (i >> 8), (i >> 4) & 15, i & 15
            j = x * 2048 + z * 128 + y
            blocks[j] = s_blocks[i]
            for dest, src in ((data, s_data), (sky, s_sky), (light, s_light)):
                dest[j >> 1] |= nibble(src, i) << ((j & 1) * 4)
    heights = bytes(min(int(h), 127) for h in anvil_level['HeightMap'].data)
    return {
        'Data': ByteArray(bytes(data)), 'Entities': anvil_level.get('Entities', []),
        'LastUpdate': Long(int(anvil_level['LastUpdate'])), 'xPos': Int(int(anvil_level['xPos'])),
        'zPos': Int(int(anvil_level['zPos'])), 'TileEntities': anvil_level.get('TileEntities', []),
        'TerrainPopulated': Byte(1), 'SkyLight': ByteArray(bytes(sky)), 'HeightMap': ByteArray(heights),
        'BlockLight': ByteArray(bytes(light)), 'Blocks': ByteArray(bytes(blocks)),
    }


def convert(snapshot: Path, dest: Path, fmt: str):
    if dest.exists():
        shutil.rmtree(dest)
    dest.mkdir(parents=True)
    shutil.copy2(snapshot / 'level.dat', dest / 'level.dat')
    for region_path in sorted((snapshot / 'region').glob('*.mca')):
        region = RegionFile(region_path)
        writer = RegionFileWriter(dest / 'region' / region_path.name.replace('.mca', '.mcr')) if fmt == 'mcregion' else None
        for x in range(32):
            for z in range(32):
                raw = region.get_chunk_raw(x, z)
                if not raw:
                    continue
                name, root = parse_nbt(decompress_chunk_blob(raw[0] if isinstance(raw, tuple) else raw), compressed=False)
                legacy = {'Level': to_legacy_level(root['Level'])}
                payload = serialize_nbt(name, legacy, compress=False)
                if writer is not None:
                    writer.add_chunk(x, z, compress_chunk_payload(payload, 2), timestamp=int(legacy['Level']['LastUpdate']) // 20)
                else:
                    cx, cz = int(legacy['Level']['xPos']), int(legacy['Level']['zPos'])
                    path = dest / base36(cx % 64) / base36(cz % 64) / f'c.{base36(cx)}.{base36(cz)}.dat'
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_bytes(compress_nbt_container(payload, 'gzip:0'))
        if writer is not None:
            writer.finalize()


def main():
    snapshots = sorted(SOURCE.glob('gen-*'), key=lambda p: int(p.name.split('-')[1]))
    for fmt in ('mcregion', 'alpha'):
        for snapshot in snapshots:
            convert(snapshot, OUT / f'legacy-{fmt}' / 'series' / snapshot.name, fmt)
        print(f'legacy-{fmt}: {len(snapshots)} snapshots')


if __name__ == '__main__':
    main()
