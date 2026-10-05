"""
Region file (.mca) parser and writer for Minecraft worlds.

Region files store chunks in a compact format with:
- 4KB location table (1024 entries)
- 4KB timestamp table (1024 entries)
- Variable chunk data sectors

Each chunk is compressed (gzip, zlib, or LZ4) and stored as NBT.
"""

from __future__ import annotations

import gzip
import io
import re
import struct
import zlib
from dataclasses import dataclass
from enum import IntEnum
from pathlib import Path
from typing import BinaryIO, Dict, Iterator, List, Optional, Tuple

try:
    import lz4.block as lz4_block
    HAS_LZ4 = True
except ImportError:
    HAS_LZ4 = False

from .nbt import parse_nbt, serialize_nbt, NBTReader, NBTWriter


class CompressionType(IntEnum):
    """Chunk compression types used in region files."""
    GZIP = 1
    ZLIB = 2
    UNCOMPRESSED = 3
    LZ4 = 4


# A chunk too large for its region file is stored in c.<x>.<z>.mcc beside it; its entry
# holds only the compression byte, with this bit set. Backups keep that entry and the .mcc
# file (an ordinary file) exactly as they are.
EXTERNAL_CHUNK_FLAG = 0x80


@dataclass
class ChunkData:
    """
    Represents a single chunk extracted from a region file.
    
    Attributes:
        x: Chunk X coordinate (0-31 within region)
        z: Chunk Z coordinate (0-31 within region)
        compression: Compression type used
        compressed_data: Raw compressed chunk data
        timestamp: Last modification timestamp
    """
    x: int
    z: int
    compression: CompressionType
    compressed_data: bytes
    timestamp: int
    external: bool = False  # the data is in the chunk's .mcc file (see EXTERNAL_CHUNK_FLAG)
    
    def decompress(self) -> bytes:
        """Decompress the chunk data."""
        if self.compression == CompressionType.GZIP:
            return gzip.decompress(self.compressed_data)
        elif self.compression == CompressionType.ZLIB:
            return zlib.decompress(self.compressed_data)
        elif self.compression == CompressionType.UNCOMPRESSED:
            return self.compressed_data
        elif self.compression == CompressionType.LZ4:
            if not HAS_LZ4:
                raise ImportError("LZ4 support requires the 'lz4' package")
            return lz4_block.decompress(self.compressed_data)
        else:
            raise ValueError(f"Unknown compression type: {self.compression}")
    
    def parse_nbt(self) -> Tuple[str, Dict]:
        """Decompress and parse the chunk as NBT."""
        decompressed = self.decompress()
        stream = io.BytesIO(decompressed)
        reader = NBTReader(stream)
        return reader.read_named_tag()
    
    def recompress(self, data: bytes, compression: Optional[CompressionType] = None) -> bytes:
        """
        Recompress data using specified or original compression.
        
        Args:
            data: Uncompressed NBT data
            compression: Compression type (uses original if None)
        
        Returns:
            Compressed data
        """
        comp = compression or self.compression
        
        if comp == CompressionType.GZIP:
            return gzip.compress(data)
        elif comp == CompressionType.ZLIB:
            return zlib.compress(data)
        elif comp == CompressionType.UNCOMPRESSED:
            return data
        elif comp == CompressionType.LZ4:
            if not HAS_LZ4:
                raise ImportError("LZ4 support requires the 'lz4' package")
            return lz4_block.compress(data)
        else:
            raise ValueError(f"Unknown compression type: {comp}")
    
    def get_raw_blob(self) -> bytes:
        """
        Get the raw chunk blob for storage (length + compression + data).
        
        Returns:
            Bytes in region file format: 4-byte length + 1-byte compression + data
        """
        length = len(self.compressed_data) + 1  # +1 for compression byte
        flag = EXTERNAL_CHUNK_FLAG if self.external else 0
        return struct.pack('>I', length) + bytes([self.compression | flag]) + self.compressed_data


class RegionFile:
    """
    Parser for Minecraft region files (.mca).
    
    Region files contain up to 1024 chunks arranged in a 32x32 grid.
    The file format consists of:
    - 4096 bytes: Location table (1024 entries × 4 bytes)
    - 4096 bytes: Timestamp table (1024 entries × 4 bytes)  
    - Variable: Chunk data in 4KB sectors
    
    Usage:
        region = RegionFile(Path("r.0.0.mca"))
        for x, z, chunk in region.iter_chunks():
            name, nbt = chunk.parse_nbt()
            # Process chunk...
    """
    
    SECTOR_SIZE = 4096
    HEADER_SIZE = 8192  # Location + timestamp tables
    
    def __init__(self, path: Path, allow_empty: bool = True):
        self.path = path
        self.locations: List[Tuple[int, int]] = []  # (offset, sector_count)
        self.timestamps: List[int] = []
        self.is_empty = False  # True if file is too small to contain valid data
        self._parse_header(allow_empty)
    
    def _parse_header(self, allow_empty: bool = True) -> None:
        """Parse the location and timestamp tables."""
        with open(self.path, 'rb') as f:
            # Read location table
            location_data = f.read(self.SECTOR_SIZE)
            if len(location_data) < self.SECTOR_SIZE:
                if allow_empty:
                    # Mark as empty region file - has no valid chunks
                    self.is_empty = True
                    # Initialize empty location/timestamp tables
                    self.locations = [(0, 0)] * 1024
                    self.timestamps = [0] * 1024
                    return
                raise ValueError(f"Region file too small: {self.path}")
            
            for i in range(1024):
                offset = i * 4
                entry = struct.unpack('>I', location_data[offset:offset + 4])[0]
                sector_offset = entry >> 8
                sector_count = entry & 0xFF
                self.locations.append((sector_offset, sector_count))
            
            # Read timestamp table
            timestamp_data = f.read(self.SECTOR_SIZE)
            if len(timestamp_data) < self.SECTOR_SIZE:
                # Some files may not have full timestamp table
                timestamp_data = timestamp_data.ljust(self.SECTOR_SIZE, b'\x00')
            
            for i in range(1024):
                offset = i * 4
                self.timestamps.append(
                    struct.unpack('>I', timestamp_data[offset:offset + 4])[0]
                )
    
    @staticmethod
    def chunk_index(x: int, z: int) -> int:
        """Convert chunk coordinates to location table index."""
        return (x & 31) + (z & 31) * 32
    
    @staticmethod
    def region_coords_from_path(path: Path) -> Tuple[int, int]:
        """Extract region coordinates from filename (e.g., r.0.-1.mca -> (0, -1))."""
        name = path.stem
        parts = name.split('.')
        if len(parts) >= 3 and parts[0] == 'r':
            return int(parts[1]), int(parts[2])
        raise ValueError(f"Invalid region filename: {path.name}")
    
    def has_chunk(self, x: int, z: int) -> bool:
        """Check if a chunk exists at the given coordinates."""
        idx = self.chunk_index(x, z)
        offset, count = self.locations[idx]
        return offset != 0 and count != 0
    
    def get_chunk(self, x: int, z: int) -> Optional[ChunkData]:
        """
        Get chunk data at the given coordinates.
        
        Args:
            x: Chunk X coordinate (0-31)
            z: Chunk Z coordinate (0-31)
        
        Returns:
            ChunkData if chunk exists, None otherwise
        """
        idx = self.chunk_index(x, z)
        sector_offset, sector_count = self.locations[idx]
        
        if sector_offset == 0 or sector_count == 0:
            return None
        
        byte_offset = sector_offset * self.SECTOR_SIZE

        with open(self.path, 'rb') as f:
            blob, compression = self._read_chunk_blob_at(f, byte_offset, x, z)
            if blob is None or compression is None:
                return None
        data = blob[5:]
        if blob[4] & EXTERNAL_CHUNK_FLAG:
            external = self.external_chunk_path(x, z)
            if external is None or not external.exists():
                raise ValueError(f"Chunk ({x}, {z}) is in a missing external file {external}")
            data = external.read_bytes()

        return ChunkData(
            x=x,
            z=z,
            compression=compression,
            compressed_data=data,
            timestamp=self.timestamps[idx]
        )
    
    def get_chunk_raw(self, x: int, z: int) -> Optional[Tuple[bytes, CompressionType]]:
        """
        Get raw chunk blob (header + compressed data) for storage.
        
        Returns the exact bytes that should be stored, including the
        length and compression type header.
        """
        idx = self.chunk_index(x, z)
        sector_offset, sector_count = self.locations[idx]
        
        if sector_offset == 0 or sector_count == 0:
            return None
        
        byte_offset = sector_offset * self.SECTOR_SIZE

        with open(self.path, 'rb') as f:
            return self._read_chunk_blob_at(f, byte_offset, x, z)
    
    def iter_chunks(self) -> Iterator[Tuple[int, int, ChunkData]]:
        """
        Iterate over all chunks in the region.
        
        Yields:
            Tuples of (x, z, ChunkData) for each existing chunk
        """
        with open(self.path, 'rb') as f:
            for z in range(32):
                for x in range(32):
                    idx = self.chunk_index(x, z)
                    sector_offset, sector_count = self.locations[idx]
                    if sector_offset == 0 or sector_count == 0:
                        continue

                    blob, compression = self._read_chunk_blob_at(
                        f,
                        sector_offset * self.SECTOR_SIZE,
                        x,
                        z,
                    )
                    if blob is None or compression is None:
                        continue

                    yield x, z, ChunkData(
                        x=x,
                        z=z,
                        compression=compression,
                        compressed_data=blob[5:],
                        timestamp=self.timestamps[idx],
                        external=bool(blob[4] & EXTERNAL_CHUNK_FLAG),
                    )
    
    def find_damage(self) -> Optional[str]:
        """Why this file cannot be read as a region file (a chunk whose data runs past the end
        of the file, e.g. cut off by a crash), or None."""
        if self.is_empty:
            return None
        size = Path(self.path).stat().st_size
        with open(self.path, 'rb') as f:
            for z in range(32):
                for x in range(32):
                    sector_offset, sector_count = self.locations[self.chunk_index(x, z)]
                    byte_offset = sector_offset * self.SECTOR_SIZE
                    if sector_offset == 0 or sector_count == 0 or byte_offset + 5 > size:
                        continue  # absent, as for the readers
                    f.seek(byte_offset)
                    if byte_offset + 4 + struct.unpack('>I', f.read(4))[0] > size:
                        return f"Truncated chunk data at ({x}, {z})"
        return None

    def chunk_count(self) -> int:
        """Count the number of chunks in this region."""
        count = 0
        for offset, sector_count in self.locations:
            if offset != 0 and sector_count != 0:
                count += 1
        return count

    def _read_chunk_blob_at(
        self,
        handle: BinaryIO,
        byte_offset: int,
        x: int,
        z: int,
    ) -> Tuple[Optional[bytes], Optional[CompressionType]]:
        """Read a full chunk blob from an already-open region file handle."""
        handle.seek(byte_offset)

        header = handle.read(5)
        if len(header) < 5:
            return None, None

        length = struct.unpack('>I', header[:4])[0]
        compression = CompressionType(header[4] & ~EXTERNAL_CHUNK_FLAG)
        handle.seek(byte_offset)
        blob = handle.read(4 + length)
        if len(blob) < 4 + length:
            raise ValueError(f"Truncated chunk data at ({x}, {z})")
        return blob, compression

    def external_chunk_path(self, x: int, z: int) -> Optional[Path]:
        """The c.<x>.<z>.mcc file of local chunk (x, z) (None if the name is not r.<x>.<z>.mc?)."""
        return external_chunk_path(Path(self.path), x, z)


def external_chunk_path(region_path: Path, x: int, z: int) -> Optional[Path]:
    """The c.<x>.<z>.mcc file of local chunk (x, z) of a region file (None if its name is
    not r.<x>.<z>.mc?)."""
    m = re.match(r'r\.(-?\d+)\.(-?\d+)\.mc[ar]$', Path(region_path).name)
    if not m:
        return None
    return Path(region_path).parent / f'c.{int(m.group(1)) * 32 + x}.{int(m.group(2)) * 32 + z}.mcc'


class RegionFileWriter:
    """
    Writer for Minecraft region files (.mca).
    
    Usage:
        writer = RegionFileWriter(Path("r.0.0.mca"))
        writer.add_chunk(0, 0, compressed_data, CompressionType.ZLIB, timestamp)
        writer.add_chunk(1, 0, compressed_data, CompressionType.ZLIB, timestamp)
        writer.finalize()
    """
    
    SECTOR_SIZE = 4096
    
    def __init__(self, path: Path):
        self.path = path
        self.chunks: Dict[Tuple[int, int], Tuple[bytes, CompressionType, int]] = {}
    
    def add_chunk(self, x: int, z: int, compressed_data: bytes, 
                  compression: CompressionType, timestamp: int = 0) -> None:
        """
        Add a chunk to be written.
        
        Args:
            x: Chunk X coordinate (0-31)
            z: Chunk Z coordinate (0-31)
            compressed_data: Already compressed chunk NBT data
            compression: Compression type used
            timestamp: Modification timestamp
        """
        self.chunks[(x, z)] = (compressed_data, compression, timestamp)
    
    def add_chunk_blob(self, x: int, z: int, blob: bytes, timestamp: int = 0) -> None:
        """
        Add a chunk from a stored blob (includes length + compression header).
        
        Args:
            x: Chunk X coordinate (0-31)
            z: Chunk Z coordinate (0-31)
            blob: Full chunk blob as stored
            timestamp: Modification timestamp
        """
        if len(blob) < 5:
            raise ValueError("Blob too small")
        
        length = struct.unpack('>I', blob[:4])[0]
        compression = CompressionType(blob[4])
        compressed_data = blob[5:4 + length]
        
        self.chunks[(x, z)] = (compressed_data, compression, timestamp)
    
    def finalize(self) -> None:
        """Write all chunks to the region file."""
        # Calculate sector assignments
        locations: List[Tuple[int, int]] = [(0, 0)] * 1024
        timestamps: List[int] = [0] * 1024
        
        current_sector = 2  # First 2 sectors are headers
        chunk_data_list: List[Tuple[int, int, bytes]] = []  # (x, z, full_data)
        
        for (x, z), (compressed, compression, timestamp) in self.chunks.items():
            idx = (x & 31) + (z & 31) * 32
            
            # Build chunk data: length (4 bytes) + compression (1 byte) + data
            length = len(compressed) + 1
            chunk_bytes = struct.pack('>I', length) + bytes([compression]) + compressed
            
            # Pad to sector boundary
            padded_length = ((len(chunk_bytes) + self.SECTOR_SIZE - 1) 
                            // self.SECTOR_SIZE * self.SECTOR_SIZE)
            chunk_bytes = chunk_bytes.ljust(padded_length, b'\x00')
            
            sector_count = len(chunk_bytes) // self.SECTOR_SIZE
            
            locations[idx] = (current_sector, sector_count)
            timestamps[idx] = timestamp
            chunk_data_list.append((current_sector, idx, chunk_bytes))
            
            current_sector += sector_count
        
        # Write file
        with open(self.path, 'wb') as f:
            # Write location table
            for offset, count in locations:
                entry = (offset << 8) | (count & 0xFF)
                f.write(struct.pack('>I', entry))
            
            # Write timestamp table
            for ts in timestamps:
                f.write(struct.pack('>I', ts))
            
            # Write chunk data (already in sector order)
            chunk_data_list.sort(key=lambda x: x[0])
            for sector, idx, data in chunk_data_list:
                expected_pos = sector * self.SECTOR_SIZE
                current_pos = f.tell()
                if current_pos < expected_pos:
                    f.write(b'\x00' * (expected_pos - current_pos))
                f.write(data)


def find_region_files(world_path: Path) -> Iterator[Tuple[str, Path]]:
    """
    Find all region files in a world directory.
    
    Yields:
        Tuples of (region_type, path) where region_type is 'region', 'entities', or 'poi'
    """
    # Main overworld
    for region_type in ['region', 'entities', 'poi']:
        region_dir = world_path / region_type
        if region_dir.exists():
            for mca in region_dir.glob('*.mca'):
                yield region_type, mca
    
    # Dimensions (DIM-1 = Nether, DIM1 = End, DIM* = modded)
    for dim_dir in world_path.iterdir():
        if dim_dir.is_dir() and dim_dir.name.startswith('DIM'):
            for region_type in ['region', 'entities', 'poi']:
                region_dir = dim_dir / region_type
                if region_dir.exists():
                    for mca in region_dir.glob('*.mca'):
                        yield f"{dim_dir.name}/{region_type}", mca
