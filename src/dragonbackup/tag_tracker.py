"""
Tag tracking for NBT structure analysis.

Tracks tag names, types, and lengths across chunks and files to help
identify patterns for fixed-size lists, identity-indexed lists, etc.
"""

from collections import defaultdict
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple
import json

from .nbt import ByteArray, IntArray, LongArray
from .chunk_diff import FIXED_SIZE_LISTS, LIST_IDENTITY_KEYS


class TagTracker:
    """
    Tracks NBT tag statistics across chunks and files.
    
    Each unique (name, datatype, length) tuple is tracked with occurrence count.
    The 'name' can include parent tags up to a configurable depth.
    """
    
    def __init__(self, name_depth: int = 1):
        """
        Args:
            name_depth: Number of parent tags to include in the name.
                       1 = just the tag name
                       2 = parent.tag
                       3 = grandparent.parent.tag
                       etc.
        """
        self.name_depth = name_depth
        
        # Chunk tag stats: {(name, type, length): count}
        self.chunk_tags: Dict[Tuple[str, str, Optional[int]], int] = defaultdict(int)
        
        # File tag stats (separate tracking): {(name, type, length): count}
        self.file_tags: Dict[Tuple[str, str, Optional[int]], int] = defaultdict(int)
        
        # Track which chunks/files we've processed
        self.chunks_processed = 0
        self.files_processed = 0
    
    def _get_type_name(self, value: Any) -> str:
        """Get the NBT type name for a value."""
        if isinstance(value, dict):
            return "compound"
        elif isinstance(value, list):
            return "list"
        elif isinstance(value, ByteArray):
            return "byte_array"
        elif isinstance(value, IntArray):
            return "int_array"
        elif isinstance(value, LongArray):
            return "long_array"
        elif isinstance(value, str):
            return "string"
        elif isinstance(value, bool):
            return "byte"
        elif isinstance(value, float):
            return "double"
        elif isinstance(value, int):
            if -128 <= value <= 127:
                return "byte"
            elif -32768 <= value <= 32767:
                return "short"
            elif -2147483648 <= value <= 2147483647:
                return "int"
            else:
                return "long"
        else:
            return type(value).__name__
    
    def _get_length(self, value: Any) -> Optional[int]:
        """Get the length for arrays and lists, None for other types."""
        if isinstance(value, list):
            return len(value)
        elif isinstance(value, (ByteArray, IntArray, LongArray)):
            return len(value.data)
        return None
    
    def _build_name(self, path_parts: List[str]) -> str:
        """Build the tag name from path parts based on name_depth."""
        if not path_parts:
            return ""
        
        # Take the last name_depth parts
        relevant_parts = path_parts[-self.name_depth:]
        return ".".join(relevant_parts)
    
    def _track_value(self, value: Any, path_parts: List[str], 
                     stats: Dict[Tuple[str, str, Optional[int]], int]) -> None:
        """Recursively track a value and its children."""
        if not path_parts:
            return
        
        type_name = self._get_type_name(value)
        length = self._get_length(value)
        name = self._build_name(path_parts)
        
        stats[(name, type_name, length)] += 1
        
        # Recurse into children
        if isinstance(value, dict):
            for key, child in value.items():
                self._track_value(child, path_parts + [key], stats)
        elif isinstance(value, list):
            for i, child in enumerate(value):
                # Use # to indicate list index position
                self._track_value(child, path_parts + [f"#{i}"], stats)
    
    def track_chunk(self, nbt: Dict[str, Any]) -> None:
        """Track tags from a chunk NBT structure."""
        self.chunks_processed += 1
        
        for key, value in nbt.items():
            self._track_value(value, [key], self.chunk_tags)
    
    def track_file(self, nbt: Dict[str, Any]) -> None:
        """Track tags from a file NBT structure."""
        self.files_processed += 1
        
        for key, value in nbt.items():
            self._track_value(value, [key], self.file_tags)
    
    def write_report(self, output_path: Path) -> None:
        """Write the tag tracking report to a file."""
        with open(output_path, 'w') as f:
            f.write("# NBT Tag Tracking Report\n")
            f.write("#\n")
            f.write(f"# Chunks processed: {self.chunks_processed}\n")
            f.write(f"# Files processed: {self.files_processed}\n")
            f.write(f"# Name depth: {self.name_depth}\n")
            f.write("#\n\n")
            
            # Write known special lists at the top
            f.write("=" * 60 + "\n")
            f.write("KNOWN FIXED-SIZE LISTS\n")
            f.write("=" * 60 + "\n")
            for name, length in sorted(FIXED_SIZE_LISTS.items()):
                f.write(f"  {name}: {length}\n")
            f.write("\n")
            
            f.write("=" * 60 + "\n")
            f.write("KNOWN IDENTITY KEYS\n")
            f.write("=" * 60 + "\n")
            for key_variants, is_composite in LIST_IDENTITY_KEYS:
                composite_str = " (composite)" if is_composite else ""
                f.write(f"  {', '.join(key_variants)}{composite_str}\n")
            f.write("\n")
            
            # Write chunk tags
            f.write("=" * 60 + "\n")
            f.write("CHUNK TAG STATISTICS\n")
            f.write("=" * 60 + "\n")
            f.write("# Format: count | name | type | length\n\n")
            
            # Sort by count descending, then by name
            sorted_chunk_tags = sorted(
                self.chunk_tags.items(),
                key=lambda x: (-x[1], x[0][0])
            )
            
            for (name, type_name, length), count in sorted_chunk_tags:
                length_str = str(length) if length is not None else "-"
                f.write(f"{count:>10} | {name:<40} | {type_name:<12} | {length_str}\n")
            
            f.write("\n")
            
            # Write file tags
            f.write("=" * 60 + "\n")
            f.write("FILE TAG STATISTICS\n")
            f.write("=" * 60 + "\n")
            f.write("# Format: count | name | type | length\n\n")
            
            sorted_file_tags = sorted(
                self.file_tags.items(),
                key=lambda x: (-x[1], x[0][0])
            )
            
            for (name, type_name, length), count in sorted_file_tags:
                length_str = str(length) if length is not None else "-"
                f.write(f"{count:>10} | {name:<40} | {type_name:<12} | {length_str}\n")
            
            # Write list length analysis
            f.write("\n")
            f.write("=" * 60 + "\n")
            f.write("LIST LENGTH ANALYSIS (potential fixed-size lists)\n")
            f.write("=" * 60 + "\n")
            f.write("# Lists that always have the same length\n\n")
            
            # Analyze lists with consistent lengths
            list_lengths = self._analyze_list_lengths()
            for name, lengths in sorted(list_lengths.items()):
                if len(lengths) == 1:
                    length, count = list(lengths.items())[0]
                    f.write(f"  {name}: always {length} (seen {count} times)\n")
            
            f.write("\n# Lists with variable lengths:\n\n")
            for name, lengths in sorted(list_lengths.items()):
                if len(lengths) > 1:
                    total = sum(lengths.values())
                    length_info = ", ".join(f"{l}:{c}" for l, c in sorted(lengths.items()))
                    f.write(f"  {name}: {length_info} (total {total})\n")
    
    def _analyze_list_lengths(self) -> Dict[str, Dict[int, int]]:
        """Analyze list lengths across all tags."""
        list_lengths: Dict[str, Dict[int, int]] = defaultdict(lambda: defaultdict(int))
        
        for (name, type_name, length), count in self.chunk_tags.items():
            if type_name == "list" and length is not None:
                list_lengths[name][length] += count
        
        for (name, type_name, length), count in self.file_tags.items():
            if type_name == "list" and length is not None:
                list_lengths[name][length] += count
        
        return dict(list_lengths)
