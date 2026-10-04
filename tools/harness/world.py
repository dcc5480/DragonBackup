"""Read blocks, entities and level data straight from a world on disk (test assertions)."""
from __future__ import annotations

from pathlib import Path
from typing import Dict, List, Optional

from . import server as _server  # noqa: F401 -- importing it puts src/ on sys.path
from dragonbackup.chunk_diff import _decode_palette_indices_array, _uses_padded_packing
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.nbt import decompress_nbt_container, parse_nbt
from dragonbackup.region import RegionFile


def dimension(world: Path, name: str = 'overworld') -> Path:
    """Folder holding a dimension's region/, entities/ and poi/ folders.

    From Minecraft 26.1 every dimension is in <save>/dimensions/minecraft/<name>; before
    that the overworld is the save folder itself, the nether DIM-1 and the end DIM1 (on
    Bukkit, inside separate <save>_nether and <save>_the_end folders).
    """
    if (world / 'dimensions').is_dir():
        return world / 'dimensions' / 'minecraft' / name
    return world / {'overworld': '.', 'the_nether': 'DIM-1', 'the_end': 'DIM1'}[name]


def read_chunk(world: Path, cx: int, cz: int, folder: str = 'region') -> Optional[Dict]:
    """A chunk of the overworld of a save, or of the dimension folder given as world."""
    if (world / 'dimensions').is_dir():
        world = dimension(world)
    path = world / folder / f'r.{cx >> 5}.{cz >> 5}.mca'
    if not path.exists():
        return None
    raw = RegionFile(path).get_chunk_raw(cx & 31, cz & 31)
    if not raw:
        return None
    return parse_nbt(decompress_chunk_blob(raw[0] if isinstance(raw, tuple) else raw), compressed=False)[1]


def block_at(world: Path, x: int, y: int, z: int) -> Optional[str]:
    """Block at world coordinates: a name for 1.13+ worlds, '#<numeric id>' before 1.13."""
    chunk = read_chunk(world, x >> 4, z >> 4)
    if chunk is None:
        return None
    level = chunk.get('Level', chunk)
    for section in level.get('Sections', level.get('sections', [])):
        if section.get('Y') != y >> 4:
            continue
        if 'Blocks' in section:  # pre-1.13: byte ids plus optional 'Add' high nibbles
            index = (y & 15) * 256 + (z & 15) * 16 + (x & 15)
            block_id = section['Blocks'].data[index]
            if 'Add' in section:
                block_id |= ((section['Add'].data[index >> 1] >> ((index & 1) * 4)) & 15) << 8
            return f'#{block_id}'
        if 'block_states' in section:
            palette = section['block_states'].get('palette', [])
            data = section['block_states'].get('data')
            padded = True
        else:
            palette = section.get('Palette', [])
            data = section.get('BlockStates')
            padded = _uses_padded_packing(chunk)
        if not palette:
            return None
        if data is None:
            return _block_name(palette[0])
        bits = max(4, (len(palette) - 1).bit_length())
        index = (y & 15) * 256 + (z & 15) * 16 + (x & 15)
        return _block_name(palette[int(_decode_palette_indices_array(data, bits, 4096, padded)[index])])
    return 'minecraft:air'


def _block_name(entry) -> str:
    """Palette entries are compounds with a Name; from 26.1 a block state without
    properties is just its name."""
    return entry if isinstance(entry, str) else entry['Name']


def day_time(world: Path) -> int:
    """Time of day of the overworld: level.dat's DayTime, or from 26.1 the overworld clock
    in data/minecraft/world_clocks.dat (Paper keeps one in each dimension's data/)."""
    for clocks in (dimension(world) / 'data' / 'minecraft' / 'world_clocks.dat',
                   world / 'data' / 'minecraft' / 'world_clocks.dat'):
        if not clocks.exists():
            continue
        raw, _ = decompress_nbt_container(clocks.read_bytes())
        root = parse_nbt(raw, compressed=False)[1]
        return int(root['data']['minecraft:overworld']['total_ticks'])
    return int(level_data(world)['DayTime'])


def entities_in_chunk(world: Path, cx: int, cz: int) -> List[Dict]:
    chunk = read_chunk(world, cx, cz)
    entities = list((chunk or {}).get('Level', {}).get('Entities', []) or [])
    entity_chunk = read_chunk(world, cx, cz, folder='entities')  # 1.17+
    if entity_chunk:
        entities += list(entity_chunk.get('Entities', []))
    return entities


def level_data(world: Path) -> Dict:
    raw, _ = decompress_nbt_container((world / 'level.dat').read_bytes())
    return parse_nbt(raw, compressed=False)[1]['Data']
