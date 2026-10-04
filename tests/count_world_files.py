#!/usr/bin/env python3
"""
Count files in a Minecraft world by type to verify validation counts.
Excludes region files (handled separately as chunks).
"""

import sys
import os
from pathlib import Path

# Add src to path
sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.nbt import parse_nbt

# NBT file extensions (same as used in backup code)
NBT_EXTENSIONS = {'.dat', '.dat_old', '.nbt', '.dat_mcr', '.schematic'}

# Files to exclude (same as backup code)
EXCLUDED_FILES = {
    'session.lock',      # Minecraft lock file
    '.DS_Store',         # macOS folder metadata
    'Thumbs.db',         # Windows thumbnail cache
    'desktop.ini',       # Windows folder settings
    '.gitignore',        # Git ignore file
}

def is_nbt_file(file_path: Path) -> bool:
    """Try to parse file as NBT to determine if it's actually NBT content."""
    try:
        with open(file_path, 'rb') as f:
            data = f.read()
        parse_nbt(data, compressed=True)
        return True
    except:
        pass
    
    try:
        with open(file_path, 'rb') as f:
            data = f.read()
        parse_nbt(data, compressed=False)
        return True
    except:
        pass
    
    return False

def count_world_files(world_path: str):
    """Count files in world by type."""
    world = Path(world_path)
    
    if not world.exists():
        print(f"World not found: {world_path}")
        return
    
    total_files = 0
    nbt_ext_nbt_content = 0      # NBT extension, NBT content
    nbt_ext_binary_content = 0   # NBT extension, NOT NBT content
    binary_ext_files = 0         # Non-NBT extension
    
    # Files with NBT extension that aren't NBT
    non_nbt_with_nbt_ext = []
    
    for root, dirs, files in os.walk(world):
        # Skip region directories (chunks handled separately)
        if 'region' in root.split(os.sep):
            continue
        
        for file in files:
            file_path = Path(root) / file
            rel_path = file_path.relative_to(world)
            ext = file_path.suffix.lower()
            
            # Skip region files
            if ext == '.mca' or ext == '.mcr':
                continue
            
            # Skip excluded files
            if file in EXCLUDED_FILES:
                continue
            
            total_files += 1
            
            if ext in NBT_EXTENSIONS:
                # Has NBT extension - check if content is actually NBT
                if is_nbt_file(file_path):
                    nbt_ext_nbt_content += 1
                else:
                    nbt_ext_binary_content += 1
                    non_nbt_with_nbt_ext.append(str(rel_path))
            else:
                binary_ext_files += 1
    
    print(f"\nWorld: {world_path}")
    print(f"{'='*60}")
    print(f"Total files (excluding regions): {total_files}")
    print(f"")
    print(f"By extension and content:")
    print(f"  NBT extension + NBT content:     {nbt_ext_nbt_content}")
    print(f"  NBT extension + binary content:  {nbt_ext_binary_content}")
    print(f"  Non-NBT extension:               {binary_ext_files}")
    print(f"")
    print(f"Expected validation counts:")
    print(f"  files_total:       {total_files}")
    print(f"  nbt_files_total:   {nbt_ext_nbt_content} (actual NBT)")
    print(f"  binary_files_total: {binary_ext_files + nbt_ext_binary_content} (non-NBT ext + NBT ext with binary content)")
    print(f"")
    print(f"Sum check: {nbt_ext_nbt_content} + {binary_ext_files + nbt_ext_binary_content} = {nbt_ext_nbt_content + binary_ext_files + nbt_ext_binary_content} (should equal {total_files})")
    
    if non_nbt_with_nbt_ext:
        print(f"\nFiles with NBT extension but binary content ({len(non_nbt_with_nbt_ext)}):")
        for f in non_nbt_with_nbt_ext[:20]:
            print(f"  {f}")
        if len(non_nbt_with_nbt_ext) > 20:
            print(f"  ... and {len(non_nbt_with_nbt_ext) - 20} more")

if __name__ == '__main__':
    if len(sys.argv) < 2:
        # Default to monthly.11
        world_path = 'Sample Worlds/Tests/the-1710-pack/world-monthly.11'
    else:
        world_path = sys.argv[1]
    
    count_world_files(world_path)
