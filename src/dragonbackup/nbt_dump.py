#!/usr/bin/env python3
"""
NBT to human-readable format converter.

Converts NBT files (level.dat, playerdata/*.dat, chunk data, etc.)
to SNBT (Stringified NBT) or JSON for inspection and analysis.

Usage:
    # Convert level.dat to SNBT
    python -m dragonbackup.nbt_dump level.dat
    
    # Convert to JSON
    python -m dragonbackup.nbt_dump level.dat --format json
    
    # Extract and dump a single chunk from a region file
    python -m dragonbackup.nbt_dump region.mca --chunk 0,0
    
    # Dump all chunks from a region file
    python -m dragonbackup.nbt_dump region.mca --all-chunks
    
    # Decode block palettes (for chunk data)
    python -m dragonbackup.nbt_dump region.mca --chunk 0,0 --decode-blocks
    
    # Full block data with coordinates (warning: large output)
    python -m dragonbackup.nbt_dump region.mca --chunk 0,0 --full-blocks
"""

from __future__ import annotations

import argparse
import gzip
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, TextIO, Tuple

from .nbt import (
    parse_nbt, NBTReader, ByteArray, IntArray, LongArray
)
from .region import RegionFile
from .canonical import (
    decode_chunk_blocks, get_chunk_block_palette, ChunkSection, BlockState, LegacyBlockData,
    unpack_long_array
)


def _get_type_suffix(value: Any, show_types: bool) -> str:
    """Get type suffix for a value if show_types is enabled."""
    if not show_types:
        return ""
    
    if isinstance(value, dict):
        return " #compound"
    elif isinstance(value, list):
        return f" #list[{len(value)}]"
    elif isinstance(value, ByteArray):
        return f" #byte_array[{len(value.data)}]"
    elif isinstance(value, IntArray):
        return f" #int_array[{len(value.data)}]"
    elif isinstance(value, LongArray):
        return f" #long_array[{len(value.data)}]"
    elif isinstance(value, str):
        return " #string"
    elif isinstance(value, bool):
        return " #byte"  # Booleans are stored as bytes in NBT
    elif isinstance(value, float):
        return " #double"
    elif isinstance(value, int):
        if -128 <= value <= 127:
            return " #byte"
        elif -32768 <= value <= 32767:
            return " #short"
        elif -2147483648 <= value <= 2147483647:
            return " #int"
        else:
            return " #long"
    else:
        return f" #{type(value).__name__}"


def nbt_to_snbt(value: Any, indent: int = 0, indent_str: str = "  ", 
                no_truncate: bool = False, show_types: bool = False) -> str:
    """
    Convert NBT value to SNBT (Stringified NBT) format.
    
    SNBT is Minecraft's text representation of NBT data.
    
    Args:
        value: NBT value to convert
        indent: Current indentation level
        indent_str: String to use for indentation
        no_truncate: If True, show full array contents without truncation
        show_types: If True, append type indicators to values
    """
    prefix = indent_str * indent
    type_suffix = _get_type_suffix(value, show_types)
    
    if isinstance(value, dict):
        if not value:
            return "{}" + type_suffix
        items = []
        for k, v in sorted(value.items()):
            item_str = nbt_to_snbt(v, indent + 1, indent_str, no_truncate, show_types)
            items.append(f"{prefix}{indent_str}{k}: {item_str}")
        return "{\n" + ",\n".join(items) + f"\n{prefix}}}" + type_suffix
    
    elif isinstance(value, list):
        if not value:
            return "[]" + type_suffix
        # Check if simple list (all primitives)
        if all(isinstance(x, (int, float, str, bool)) for x in value):
            if len(value) <= 8 or no_truncate:
                return "[" + ", ".join(nbt_to_snbt(x, 0, "", no_truncate, show_types) for x in value) + "]" + type_suffix
        items = []
        for v in value:
            item_str = nbt_to_snbt(v, indent + 1, indent_str, no_truncate, show_types)
            items.append(f"{prefix}{indent_str}{item_str}")
        return "[\n" + ",\n".join(items) + f"\n{prefix}]" + type_suffix
    
    elif isinstance(value, ByteArray):
        if len(value.data) <= 16 or no_truncate:
            return f"[B; {', '.join(f'{b}b' for b in value.data)}]" + type_suffix
        return f"[B; {len(value.data)} bytes]" + type_suffix
    
    elif isinstance(value, IntArray):
        if len(value.data) <= 8 or no_truncate:
            return f"[I; {', '.join(str(x) for x in value.data)}]" + type_suffix
        return f"[I; {len(value.data)} ints]" + type_suffix
    
    elif isinstance(value, LongArray):
        if len(value.data) <= 4 or no_truncate:
            return f"[L; {', '.join(f'{x}L' for x in value.data)}]" + type_suffix
        return f"[L; {len(value.data)} longs]" + type_suffix
    
    elif isinstance(value, str):
        # Escape quotes
        escaped = value.replace('\\', '\\\\').replace('"', '\\"')
        return f'"{escaped}"' + type_suffix
    
    elif isinstance(value, bool):
        return ("true" if value else "false") + type_suffix
    
    elif isinstance(value, float):
        return f"{value}d" + type_suffix
    
    elif isinstance(value, int):
        if -128 <= value <= 127:
            return f"{value}b" + type_suffix
        elif -32768 <= value <= 32767:
            return f"{value}s" + type_suffix
        elif -2147483648 <= value <= 2147483647:
            return str(value) + type_suffix
        else:
            return f"{value}L" + type_suffix
    
    else:
        return repr(value) + type_suffix


def nbt_to_json_compatible(value: Any) -> Any:
    """Convert NBT value to JSON-compatible Python objects."""
    if isinstance(value, dict):
        return {k: nbt_to_json_compatible(v) for k, v in value.items()}
    elif isinstance(value, list):
        return [nbt_to_json_compatible(v) for v in value]
    elif isinstance(value, ByteArray):
        return {"__type__": "ByteArray", "length": len(value.data), 
                "preview": list(value.data[:16])}
    elif isinstance(value, IntArray):
        return {"__type__": "IntArray", "length": len(value.data),
                "data": value.data if len(value.data) <= 32 else value.data[:32]}
    elif isinstance(value, LongArray):
        return {"__type__": "LongArray", "length": len(value.data),
                "data": value.data if len(value.data) <= 16 else value.data[:16]}
    else:
        return value


def unpack_nibble_array(data: bytes) -> List[int]:
    """Unpack a nibble array (4 bits per entry) into a list of integers."""
    result = []
    for byte in data:
        result.append(byte & 0x0F)
        result.append((byte >> 4) & 0x0F)
    return result


def decode_heightmap(long_array: List[int], bits_per_entry: int = 9) -> List[int]:
    """Decode a heightmap from packed long array (256 entries for 16x16)."""
    return unpack_long_array(long_array, bits_per_entry, 256)


def format_decoded_data(nbt: Dict[str, Any]) -> str:
    """
    Format all decoded packed data structures from chunk NBT.
    Decodes heightmaps, lighting, biomes, and block data.
    """
    lines = []
    lines.append("\n" + "=" * 60)
    lines.append("DECODED PACKED DATA")
    lines.append("=" * 60)
    
    # Get Level compound (1.17 and earlier) or root (1.18+)
    level = nbt.get('Level', nbt)
    
    # Decode Biomes
    if 'Biomes' in level:
        biomes = level['Biomes']
        if hasattr(biomes, 'data'):
            biome_data = biomes.data
        else:
            biome_data = biomes
        lines.append(f"\n--- BIOMES ({len(biome_data)} entries) ---")
        # Format as 16x16 or 4x64x4 grid depending on size
        if len(biome_data) == 256:  # 1.14 and earlier: 16x16
            lines.append("  Layout: 16x16 (one per column)")
            for z in range(16):
                row = biome_data[z*16:(z+1)*16]
                lines.append(f"  z={z:2d}: {' '.join(f'{b:3d}' for b in row)}")
        elif len(biome_data) == 1024:  # 1.15-1.17: 4x64x4
            lines.append("  Layout: 4x64x4 (1024 entries)")
            lines.append(f"  Unique biomes: {sorted(set(biome_data))}")
        else:
            lines.append(f"  Raw: {biome_data[:32]}...")
    
    # Decode Heightmaps
    if 'Heightmaps' in level:
        heightmaps = level['Heightmaps']
        lines.append(f"\n--- HEIGHTMAPS ({len(heightmaps)} types) ---")
        for hm_name, hm_data in sorted(heightmaps.items()):
            if hasattr(hm_data, 'data'):
                longs = hm_data.data
            else:
                longs = hm_data
            try:
                heights = decode_heightmap(longs, 9)
                min_h, max_h = min(heights), max(heights)
                lines.append(f"  {hm_name}: min={min_h}, max={max_h}")
                # Show as 16x16 grid
                for z in range(16):
                    row = heights[z*16:(z+1)*16]
                    lines.append(f"    z={z:2d}: {' '.join(f'{h:3d}' for h in row)}")
            except Exception as e:
                lines.append(f"  {hm_name}: <decode error: {e}>")
    
    # Decode section lighting
    sections = level.get('Sections', level.get('sections', []))
    if sections:
        lines.append(f"\n--- SECTION LIGHTING ({len(sections)} sections) ---")
        for section in sorted(sections, key=lambda s: s.get('Y', 0)):
            y = section.get('Y', 0)
            has_block_light = 'BlockLight' in section
            has_sky_light = 'SkyLight' in section
            
            if has_block_light or has_sky_light:
                lines.append(f"\n  Section Y={y}:")
                
                if has_block_light:
                    bl_data = section['BlockLight']
                    if hasattr(bl_data, 'data'):
                        bl_bytes = bl_data.data
                    else:
                        bl_bytes = bytes(bl_data)
                    bl_values = unpack_nibble_array(bl_bytes)
                    non_zero = sum(1 for v in bl_values if v > 0)
                    max_bl = max(bl_values) if bl_values else 0
                    lines.append(f"    BlockLight: {non_zero}/4096 non-zero, max={max_bl}")
                
                if has_sky_light:
                    sl_data = section['SkyLight']
                    if hasattr(sl_data, 'data'):
                        sl_bytes = sl_data.data
                    else:
                        sl_bytes = bytes(sl_data)
                    sl_values = unpack_nibble_array(sl_bytes)
                    full_light = sum(1 for v in sl_values if v == 15)
                    lines.append(f"    SkyLight: {full_light}/4096 at max (15)")
    
    return "\n".join(lines)


def format_block_info(sections: List[ChunkSection], full: bool = False) -> str:
    """
    Format decoded block information for display.
    
    Args:
        sections: List of decoded chunk sections
        full: If True, output all 4096 block positions with coordinates
    """
    lines = []
    lines.append("\n" + "=" * 50)
    lines.append("DECODED BLOCK PALETTES" if not full else "FULL BLOCK DATA")
    lines.append("=" * 50)
    
    all_blocks = set()
    for section in sorted(sections, key=lambda s: s.y):
        section_y_base = section.y * 16  # World Y coordinate base for this section
        
        lines.append(f"\nSection Y={section.y} (world Y {section_y_base} to {section_y_base + 15}):")
        lines.append(f"  Format: {section.format_version}")
        
        # Handle palette-based formats (1.13+)
        if section.palette:
            lines.append(f"  Palette ({len(section.palette)} entries):")
            for i, block in enumerate(section.palette):
                lines.append(f"    [{i}] {block}")
                all_blocks.add(block)
            
            if section.block_states:
                if full:
                    # Output full block data with coordinates
                    lines.append(f"  Blocks (4096 entries, format: x,y,z -> block):")
                    for i, idx in enumerate(section.block_states):
                        # Index = y*256 + z*16 + x
                        local_y = i // 256
                        local_z = (i % 256) // 16
                        local_x = i % 16
                        world_y = section_y_base + local_y
                        
                        if idx < len(section.palette):
                            block = str(section.palette[idx])
                        else:
                            block = f"<invalid index {idx}>"
                        
                        lines.append(f"    {local_x},{world_y},{local_z} -> {block}")
                else:
                    # Summary mode: just counts
                    counts = {}
                    for idx in section.block_states:
                        if idx < len(section.palette):
                            block = str(section.palette[idx])
                            counts[block] = counts.get(block, 0) + 1
                    
                    lines.append(f"  Block counts (out of 4096):")
                    for block, count in sorted(counts.items(), key=lambda x: -x[1]):
                        pct = count / 4096 * 100
                        lines.append(f"    {block}: {count} ({pct:.1f}%)")
        
        # Handle pre-1.13 numeric format
        elif section.legacy_blocks:
            legacy = section.legacy_blocks
            lines.append(f"  Numeric block IDs (pre-1.13 format):")
            
            if full:
                # Output full block data with coordinates
                lines.append(f"  Blocks (4096 entries, format: x,y,z -> id:meta):")
                for i in range(4096):
                    local_y = i // 256
                    local_z = (i % 256) // 16
                    local_x = i % 16
                    world_y = section_y_base + local_y
                    
                    block_id = legacy.blocks[i] if i < len(legacy.blocks) else 0
                    meta = legacy.data[i] if i < len(legacy.data) else 0
                    
                    lines.append(f"    {local_x},{world_y},{local_z} -> {block_id}:{meta}")
            else:
                # Summary mode: count unique block_id:meta combinations
                counts = {}
                for i in range(min(len(legacy.blocks), 4096)):
                    block_id = legacy.blocks[i]
                    meta = legacy.data[i] if i < len(legacy.data) else 0
                    key = f"{block_id}:{meta}"
                    counts[key] = counts.get(key, 0) + 1
                
                lines.append(f"  Block counts (out of 4096):")
                for block, count in sorted(counts.items(), key=lambda x: -x[1])[:20]:
                    pct = count / 4096 * 100
                    lines.append(f"    {block}: {count} ({pct:.1f}%)")
                
                if len(counts) > 20:
                    lines.append(f"    ... and {len(counts) - 20} more unique block types")
    
    lines.append(f"\nTotal unique block states: {len(all_blocks)}")
    return "\n".join(lines)


def dump_nbt_file(path: Path, output: TextIO, fmt: str = "snbt",
                  no_truncate: bool = False) -> None:
    """Dump a standalone NBT file (level.dat, playerdata, etc.)."""
    with open(path, 'rb') as f:
        data = f.read()
    
    # Try to decompress (gzip is most common for standalone NBT)
    try:
        data = gzip.decompress(data)
    except gzip.BadGzipFile:
        pass
    
    import io
    stream = io.BytesIO(data)
    reader = NBTReader(stream)
    name, nbt = reader.read_named_tag()
    
    output.write(f"# Root tag name: '{name}'\n")
    output.write(f"# File: {path}\n\n")
    
    if fmt == "json":
        json.dump(nbt_to_json_compatible(nbt), output, indent=2, sort_keys=True)
    else:
        output.write(nbt_to_snbt(nbt, no_truncate=no_truncate))
    
    output.write("\n")


def dump_chunk(region: RegionFile, x: int, z: int, output: TextIO, 
               fmt: str = "snbt", decode_blocks: bool = False,
               full_blocks: bool = False, no_truncate: bool = False,
               decode_all: bool = False, show_types: bool = False) -> None:
    """
    Dump a single chunk from a region file.
    
    Args:
        region: RegionFile instance
        x, z: Chunk coordinates within region (0-31)
        output: Output stream
        fmt: Output format ('snbt' or 'json')
        decode_blocks: Show block palette summary
        full_blocks: Show all 4096 block positions with coordinates
        no_truncate: Show full array data without truncation
        decode_all: Decode and show all packed data (heightmaps, lighting, biomes)
    """
    chunk = region.get_chunk(x, z)
    if chunk is None:
        output.write(f"# Chunk ({x}, {z}) does not exist in this region\n")
        return
    
    name, nbt = chunk.parse_nbt()
    
    output.write(f"# Chunk ({x}, {z})\n")
    output.write(f"# Compression: {chunk.compression.name}\n")
    output.write(f"# Timestamp: {chunk.timestamp}\n")
    output.write(f"# Root tag name: '{name}'\n\n")
    
    if fmt == "json":
        json.dump(nbt_to_json_compatible(nbt), output, indent=2, sort_keys=True)
    else:
        output.write(nbt_to_snbt(nbt, no_truncate=no_truncate, show_types=show_types))
    
    output.write("\n")
    
    if decode_blocks or full_blocks:
        sections = decode_chunk_blocks(nbt)
        if sections:
            output.write(format_block_info(sections, full=full_blocks))
        else:
            output.write("\n# No block data found in sections\n")
    
    if decode_all:
        output.write(format_decoded_data(nbt))
        # Also decode blocks if not already done
        if not decode_blocks and not full_blocks:
            sections = decode_chunk_blocks(nbt)
            if sections:
                output.write(format_block_info(sections, full=False))


def dump_region_all_chunks(region_path: Path, output_dir: Path, 
                           fmt: str = "snbt", decode_blocks: bool = False,
                           full_blocks: bool = False, no_truncate: bool = False,
                           decode_all: bool = False) -> None:
    """Dump all chunks from a region file to separate files."""
    region = RegionFile(region_path)
    output_dir.mkdir(parents=True, exist_ok=True)
    
    count = 0
    for x, z, chunk in region.iter_chunks():
        ext = "json" if fmt == "json" else "snbt"
        output_path = output_dir / f"chunk_{x}_{z}.{ext}"
        
        with open(output_path, 'w') as f:
            dump_chunk(region, x, z, f, fmt, decode_blocks, full_blocks, no_truncate, decode_all)
        
        count += 1
        if count % 100 == 0:
            print(f"  Dumped {count} chunks...", file=sys.stderr)
    
    print(f"Dumped {count} chunks to {output_dir}", file=sys.stderr)


def main():
    parser = argparse.ArgumentParser(
        description='Convert NBT files to human-readable format',
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="""
Examples:
  # Dump level.dat to SNBT
  python -m dragonbackup.nbt_dump path/to/level.dat

  # Dump to JSON format
  python -m dragonbackup.nbt_dump path/to/level.dat --format json

  # Dump a single chunk from a region file
  python -m dragonbackup.nbt_dump path/to/r.0.0.mca --chunk 5,10

  # Dump chunk with block palette decoding (summary)
  python -m dragonbackup.nbt_dump path/to/r.0.0.mca --chunk 0,0 --decode-blocks

  # Dump chunk with FULL block data including coordinates (large output!)
  python -m dragonbackup.nbt_dump path/to/r.0.0.mca --chunk 0,0 --full-blocks

  # Dump with NO truncation (shows all array data - very large!)
  python -m dragonbackup.nbt_dump path/to/r.0.0.mca --chunk 0,0 --no-truncate

  # Decode ALL packed data (heightmaps, lighting, biomes, blocks)
  python -m dragonbackup.nbt_dump path/to/r.0.0.mca --chunk 0,0 --decode-all

  # Dump .mca as raw NBT file (no chunk/block parsing)
  python -m dragonbackup.nbt_dump path/to/r.0.0.mca --raw

  # Dump all chunks to a directory
  python -m dragonbackup.nbt_dump path/to/r.0.0.mca --all-chunks --output-dir ./chunks/

  # Save output to file
  python -m dragonbackup.nbt_dump level.dat -o level.snbt
"""
    )
    
    parser.add_argument('input', type=Path,
                        help='NBT file (.dat) or region file (.mca) to dump')
    parser.add_argument('-o', '--output', type=Path, default=None,
                        help='Output file (default: stdout)')
    parser.add_argument('--output-dir', type=Path, default=None,
                        help='Output directory for --all-chunks')
    parser.add_argument('-f', '--format', choices=['snbt', 'json'], default='snbt',
                        help='Output format (default: snbt)')
    parser.add_argument('--chunk', type=str, default=None,
                        help='Chunk coordinates as X,Z (for .mca files)')
    parser.add_argument('--all-chunks', action='store_true',
                        help='Dump all chunks from a region file')
    parser.add_argument('--decode-blocks', action='store_true',
                        help='Decode and display block palette summary')
    parser.add_argument('--full-blocks', action='store_true',
                        help='Decode and display ALL block positions with coordinates (warning: large output)')
    parser.add_argument('--no-truncate', action='store_true',
                        help='Show full array data without truncation (warning: very large output)')
    parser.add_argument('--raw', action='store_true',
                        help='Dump raw NBT only (no block/palette decoding, just SNBT/JSON)')
    parser.add_argument('--decode-all', action='store_true',
                        help='Decode ALL packed data (heightmaps, lighting, biomes, blocks)')
    parser.add_argument('--show-types', action='store_true',
                        help='Append data type indicators to values (e.g., #compound, #int, #list[5])')
    
    args = parser.parse_args()
    
    if not args.input.exists():
        print(f"Error: File not found: {args.input}", file=sys.stderr)
        sys.exit(1)
    
    # Handle region files
    if args.input.suffix == '.mca':
        region = RegionFile(args.input)
        # --raw disables block decoding
        decode = not args.raw and args.decode_blocks
        full = not args.raw and args.full_blocks
        decode_all = not args.raw and args.decode_all
        
        if args.all_chunks:
            output_dir = args.output_dir or Path(f"{args.input.stem}_chunks")
            dump_region_all_chunks(args.input, output_dir, args.format, 
                                   decode, full, args.no_truncate, decode_all)
        
        elif args.chunk:
            try:
                x, z = map(int, args.chunk.split(','))
            except ValueError:
                print(f"Error: Invalid chunk coordinates: {args.chunk}", file=sys.stderr)
                print("Expected format: X,Z (e.g., 0,0 or 5,10)", file=sys.stderr)
                sys.exit(1)
            
            if args.output:
                with open(args.output, 'w') as f:
                    dump_chunk(region, x, z, f, args.format, 
                               decode, full, args.no_truncate, decode_all, args.show_types)
            else:
                dump_chunk(region, x, z, sys.stdout, args.format, 
                           decode, full, args.no_truncate, decode_all, args.show_types)
        
        else:
            # Show region info and prompt for chunk
            print(f"Region file: {args.input}", file=sys.stderr)
            print(f"Chunks: {region.chunk_count()}", file=sys.stderr)
            print(file=sys.stderr)
            print("Available chunks:", file=sys.stderr)
            coords = []
            for x, z, _ in region.iter_chunks():
                coords.append(f"({x},{z})")
            # Print in rows of 10
            for i in range(0, len(coords), 10):
                print("  " + " ".join(coords[i:i+10]), file=sys.stderr)
            print(file=sys.stderr)
            print("Use --chunk X,Z to dump a specific chunk", file=sys.stderr)
            print("Use --all-chunks to dump all chunks", file=sys.stderr)
    
    # Handle standalone NBT files
    else:
        if args.output:
            with open(args.output, 'w') as f:
                dump_nbt_file(args.input, f, args.format, args.no_truncate)
        else:
            dump_nbt_file(args.input, sys.stdout, args.format, args.no_truncate)


if __name__ == '__main__':
    main()
