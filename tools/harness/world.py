"""Read blocks, entities and level data straight from a world on disk (test assertions)."""
from __future__ import annotations

from pathlib import Path
from typing import Dict, List, Optional

from . import server as _server  # noqa: F401 -- importing it puts src/ on sys.path
from mcbackup.chunk_diff import _decode_palette_indices_array, _uses_padded_packing
from mcbackup.hashing import decompress_chunk_blob
from mcbackup.nbt import decompress_nbt_container, parse_nbt
from mcbackup.region import RegionFile


def read_chunk(world: Path, cx: int, cz: int, folder: str = 'region') -> Optional[Dict]:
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
            return palette[0]['Name']
        bits = max(4, (len(palette) - 1).bit_length())
        index = (y & 15) * 256 + (z & 15) * 16 + (x & 15)
        return palette[int(_decode_palette_indices_array(data, bits, 4096, padded)[index])]['Name']
    return 'minecraft:air'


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
