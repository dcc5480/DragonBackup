"""
Canonical chunk ordering for deterministic baseline generation.

Provides a spiral chunk ordering starting from a center point (typically world spawn).
The ordering is stable across snapshots: previously generated chunks always appear
in the same order, and new chunks are appended after them.
"""

from typing import List, Tuple, Optional, Set
import json
import os


def spiral_chunk_order(center_x: int = 0, center_z: int = 0, radius_chunks: int = 16) -> List[Tuple[int, int]]:
    """
    Generate chunk coordinates in a clockwise spiral pattern from center outward.
    
    The spiral starts at the center and expands outward:
    - Ring 0: just the center chunk
    - Ring 1: 8 chunks surrounding the center  
    - Ring N: 8*N chunks at distance N from center
    
    This ordering ensures that chunks closer to the center are generated first,
    which matches how Minecraft naturally generates chunks (spawn chunks first).
    
    Args:
        center_x: Center chunk X coordinate
        center_z: Center chunk Z coordinate
        radius_chunks: Radius in chunks from center (total diameter = 2*radius + 1)
        
    Returns:
        Ordered list of (chunk_x, chunk_z) tuples
    """
    coords = []
    
    # Ring 0: center chunk
    coords.append((center_x, center_z))
    
    # Rings 1 through radius_chunks
    for ring in range(1, radius_chunks + 1):
        x = center_x + ring
        z = center_z + ring
        
        # Move down (positive Z to negative Z)
        for _ in range(2 * ring):
            coords.append((x, z))
            z -= 1
        
        # Move left (positive X to negative X)
        for _ in range(2 * ring):
            coords.append((x, z))
            x -= 1
        
        # Move up (negative Z to positive Z)
        for _ in range(2 * ring):
            coords.append((x, z))
            z += 1
        
        # Move right (negative X to positive X)
        for _ in range(2 * ring):
            coords.append((x, z))
            x += 1
    
    return coords


class ChunkOrderTracker:
    """
    Tracks the canonical chunk generation order across snapshots.
    
    Ensures that chunks generated in previous snapshots maintain their order,
    and new chunks are always appended after existing ones.
    """
    
    def __init__(self, state_file: Optional[str] = None):
        self.ordered_chunks: List[Tuple[int, int]] = []
        self.chunk_set: Set[Tuple[int, int]] = set()
        self.state_file = state_file
        
        if state_file and os.path.exists(state_file):
            self.load_state(state_file)
    
    def get_generation_order(self, 
                              required_chunks: Set[Tuple[int, int]],
                              center_x: int = 0,
                              center_z: int = 0) -> List[Tuple[int, int]]:
        """
        Get the canonical generation order for a set of required chunks.
        
        Previously ordered chunks come first (in their original order),
        followed by any new chunks appended in spiral order.
        
        Args:
            required_chunks: Set of (chunk_x, chunk_z) that need to exist
            center_x: Center for spiral ordering of new chunks
            center_z: Center for spiral ordering of new chunks
            
        Returns:
            Ordered list of (chunk_x, chunk_z) to generate
        """
        result = []
        
        # First: all previously ordered chunks that are still required
        for chunk in self.ordered_chunks:
            if chunk in required_chunks:
                result.append(chunk)
        
        # Find new chunks not yet in our ordering
        existing = set(result)
        new_chunks = required_chunks - existing
        
        if new_chunks:
            # Sort new chunks by spiral distance from center, then append
            new_ordered = _sort_by_spiral_distance(new_chunks, center_x, center_z)
            result.extend(new_ordered)
        
        return result
    
    def update_order(self, generation_order: List[Tuple[int, int]]):
        """
        Update the tracked order after a successful generation.
        New chunks are appended to the canonical ordering.
        """
        for chunk in generation_order:
            if chunk not in self.chunk_set:
                self.ordered_chunks.append(chunk)
                self.chunk_set.add(chunk)
        
        if self.state_file:
            self.save_state(self.state_file)
    
    def save_state(self, path: str):
        """Save the chunk ordering state to a JSON file."""
        data = {
            'version': 1,
            'chunks': self.ordered_chunks
        }
        os.makedirs(os.path.dirname(path) if os.path.dirname(path) else '.', exist_ok=True)
        with open(path, 'w') as f:
            json.dump(data, f)
    
    def load_state(self, path: str):
        """Load the chunk ordering state from a JSON file."""
        with open(path, 'r') as f:
            data = json.load(f)
        
        self.ordered_chunks = [tuple(c) for c in data.get('chunks', [])]
        self.chunk_set = set(self.ordered_chunks)


def _sort_by_spiral_distance(chunks: Set[Tuple[int, int]], 
                              center_x: int, center_z: int) -> List[Tuple[int, int]]:
    """
    Sort chunks by their Chebyshev distance from center (spiral ring order),
    then by angle within each ring for consistent ordering.
    """
    import math
    
    def sort_key(chunk):
        dx = chunk[0] - center_x
        dz = chunk[1] - center_z
        # Chebyshev distance = spiral ring number
        ring = max(abs(dx), abs(dz))
        # Angle for ordering within ring (clockwise from top-right)
        angle = math.atan2(-dz, dx)
        return (ring, angle)
    
    return sorted(chunks, key=sort_key)


def chunks_in_radius(center_x: int, center_z: int, radius: int) -> Set[Tuple[int, int]]:
    """Get all chunk coordinates within a square radius of the center."""
    chunks = set()
    for x in range(center_x - radius, center_x + radius + 1):
        for z in range(center_z - radius, center_z + radius + 1):
            chunks.add((x, z))
    return chunks
