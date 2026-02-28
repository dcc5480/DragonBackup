#!/usr/bin/env python3
"""
NBT to human-readable format converter.

Converts NBT files (level.dat, playerdata/*.dat, chunk data, etc.)
to SNBT (Stringified NBT) or JSON for inspection and analysis.

Usage:
    # Convert level.dat to SNBT
    python -m mcbackup.nbt_dump level.dat
    
    # Convert to JSON
    python -m mcbackup.nbt_dump level.dat --format json
    
    # Extract and dump a single chunk from a region file
    python -m mcbackup.nbt_dump region.mca --chunk 0,0
    
    # Dump all chunks from a region file
    python -m mcbackup.nbt_dump region.mca --all-chunks
    
    # Decode block palettes (for chunk data)
    python -m mcbackup.nbt_dump region.mca --chunk 0,0 --decode-blocks
    
    # Full block data with coordinates (warning: large output)
    python -m mcbackup.nbt_dump region.mca --chunk 0,0 --full-blocks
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
    decode_chunk_blocks, get_chunk_block_palette, ChunkSection, BlockState, LegacyBlockData
)


def nbt_to_snbt(value: Any, indent: int = 0, indent_str: str = "  ", 
                no_truncate: bool = False) -> str:
    """
    Convert NBT value to SNBT (Stringified NBT) format.
    
    SNBT is Minecraft's text representation of NBT data.
    
    Args:
        value: NBT value to convert
        indent: Current indentation level
        indent_str: String to use for indentation
        no_truncate: If True, show full array contents without truncation
    """
    prefix = indent_str * indent
    
    if isinstance(value, dict):
        if not value:
            return "{}"
        items = []
        for k, v in sorted(value.items()):
            item_str = nbt_to_snbt(v, indent + 1, indent_str, no_truncate)
            items.append(f"{prefix}{indent_str}{k}: {item_str}")
        return "{\n" + ",\n".join(items) + f"\n{prefix}}}"
    
    elif isinstance(value, list):
        if not value:
            return "[]"
        # Check if simple list (all primitives)
        if all(isinstance(x, (int, float, str, bool)) for x in value):
            if len(value) <= 8 or no_truncate:
                return "[" + ", ".join(nbt_to_snbt(x, 0, "", no_truncate) for x in value) + "]"
        items = []
        for v in value:
            item_str = nbt_to_snbt(v, indent + 1, indent_str, no_truncate)
            items.append(f"{prefix}{indent_str}{item_str}")
        return "[\n" + ",\n".join(items) + f"\n{prefix}]"
    
    elif isinstance(value, ByteArray):
        if len(value.data) <= 16 or no_truncate:
            return f"[B; {', '.join(f'{b}b' for b in value.data)}]"
        return f"[B; {len(value.data)} bytes]"
    
    elif isinstance(value, IntArray):
        if len(value.data) <= 8 or no_truncate:
            return f"[I; {', '.join(str(x) for x in value.data)}]"
        return f"[I; {len(value.data)} ints]"
    
    elif isinstance(value, LongArray):
        if len(value.data) <= 4 or no_truncate:
            return f"[L; {', '.join(f'{x}L' for x in value.data)}]"
        return f"[L; {len(value.data)} longs]"
    
    elif isinstance(value, str):
        # Escape quotes
        escaped = value.replace('\\', '\\\\').replace('"', '\\"')
        return f'"{escaped}"'
    
    elif isinstance(value, bool):
        return "true" if value else "false"
    
    elif isinstance(value, float):
        return f"{value}d"
    
    elif isinstance(value, int):
        if -128 <= value <= 127:
            return f"{value}b"
        elif -32768 <= value <= 32767:
            return f"{value}s"
        elif -2147483648 <= value <= 2147483647:
            return str(value)
        else:
            return f"{value}L"
    
    else:
        return repr(value)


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
               full_blocks: bool = False, no_truncate: bool = False) -> None:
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
        output.write(nbt_to_snbt(nbt, no_truncate=no_truncate))
    
    output.write("\n")
    
    if decode_blocks or full_blocks:
        sections = decode_chunk_blocks(nbt)
        if sections:
            output.write(format_block_info(sections, full=full_blocks))
        else:
            output.write("\n# No block data found in sections\n")


def dump_region_all_chunks(region_path: Path, output_dir: Path, 
                           fmt: str = "snbt", decode_blocks: bool = False,
                           full_blocks: bool = False, no_truncate: bool = False) -> None:
    """Dump all chunks from a region file to separate files."""
    region = RegionFile(region_path)
    output_dir.mkdir(parents=True, exist_ok=True)
    
    count = 0
    for x, z, chunk in region.iter_chunks():
        ext = "json" if fmt == "json" else "snbt"
        output_path = output_dir / f"chunk_{x}_{z}.{ext}"
        
        with open(output_path, 'w') as f:
            dump_chunk(region, x, z, f, fmt, decode_blocks, full_blocks, no_truncate)
        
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
  python -m mcbackup.nbt_dump path/to/level.dat

  # Dump to JSON format
  python -m mcbackup.nbt_dump path/to/level.dat --format json

  # Dump a single chunk from a region file
  python -m mcbackup.nbt_dump path/to/r.0.0.mca --chunk 5,10

  # Dump chunk with block palette decoding (summary)
  python -m mcbackup.nbt_dump path/to/r.0.0.mca --chunk 0,0 --decode-blocks

  # Dump chunk with FULL block data including coordinates (large output!)
  python -m mcbackup.nbt_dump path/to/r.0.0.mca --chunk 0,0 --full-blocks

  # Dump with NO truncation (shows all array data - very large!)
  python -m mcbackup.nbt_dump path/to/r.0.0.mca --chunk 0,0 --no-truncate

  # Dump .mca as raw NBT file (no chunk/block parsing)
  python -m mcbackup.nbt_dump path/to/r.0.0.mca --raw

  # Dump all chunks to a directory
  python -m mcbackup.nbt_dump path/to/r.0.0.mca --all-chunks --output-dir ./chunks/

  # Save output to file
  python -m mcbackup.nbt_dump level.dat -o level.snbt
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
        
        if args.all_chunks:
            output_dir = args.output_dir or Path(f"{args.input.stem}_chunks")
            dump_region_all_chunks(args.input, output_dir, args.format, 
                                   decode, full, args.no_truncate)
        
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
                               decode, full, args.no_truncate)
            else:
                dump_chunk(region, x, z, sys.stdout, args.format, 
                           decode, full, args.no_truncate)
        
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
