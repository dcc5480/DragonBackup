"""
Content-addressable storage for chunks and files.

Provides two stores:
- ChunkStore: For compressed chunk blobs from region files
- FileStore: For non-region files (level.dat, player data, etc.)

File-based storage uses BLAKE3 hashes as keys with 2-character prefix directories.
SQLite-based storage uses a single database file for better space efficiency.

Use BackupStore() for auto-detection, or explicitly use:
- FileBackupStore for file-based storage
- SQLiteBackupStore for SQLite-based storage (from store_sqlite module)
"""

import shutil
from pathlib import Path
from typing import Optional, Set

from .hashing import hash_bytes, hash_file, get_store_path, hash_chunk_content


class ChunkStore:
    """
    Content-addressable storage for compressed chunk blobs.
    
    Storage layout:
        chunk_store/
          ab/
            abc123def456....chunk
          cd/
            cdef789012....chunk
    """
    
    def __init__(self, store_path: Path):
        """
        Initialize chunk store.
        
        Args:
            store_path: Root directory for chunk storage
        """
        self.store_path = Path(store_path)
        self.store_path.mkdir(parents=True, exist_ok=True)
    
    def _get_chunk_path(self, hash_hex: str) -> Path:
        """Get full path for a chunk by its hash."""
        return self.store_path / hash_hex[:2] / hash_hex / f"{hash_hex}.chunk"
    
    def has(self, hash_hex: str) -> bool:
        """Check if a chunk exists in the store."""
        return self._get_chunk_path(hash_hex).exists()
    
    def put(self, compressed_blob: bytes, content_hash: Optional[str] = None) -> str:
        """
        Store a compressed chunk blob.
        
        Args:
            compressed_blob: Raw compressed chunk data
            content_hash: Pre-computed content hash (if None, computed from decompressed content)
            
        Returns:
            Content hash of the stored chunk
        """
        # Use content-based hash (compression-agnostic)
        hash_hex = content_hash or hash_chunk_content(compressed_blob)
        chunk_path = self._get_chunk_path(hash_hex)
        
        if not chunk_path.exists():
            chunk_path.parent.mkdir(parents=True, exist_ok=True)
            chunk_path.write_bytes(compressed_blob)
        else:
            # Content exists - can update compression if desired
            # For now, keep existing (first stored wins)
            pass
        
        return hash_hex
    
    def update(self, content_hash: str, compressed_blob: bytes) -> bool:
        """
        Update an existing chunk with new compression.
        
        Args:
            content_hash: The content hash (key) of the chunk
            compressed_blob: New compressed data to store
            
        Returns:
            True if updated, False if chunk doesn't exist
        """
        chunk_path = self._get_chunk_path(content_hash)
        if chunk_path.exists():
            chunk_path.write_bytes(compressed_blob)
            return True
        return False
    
    def get(self, hash_hex: str) -> Optional[bytes]:
        """
        Retrieve a chunk by its hash.
        
        Args:
            hash_hex: Hash of the chunk to retrieve
            
        Returns:
            Compressed chunk blob, or None if not found
        """
        chunk_path = self._get_chunk_path(hash_hex)
        if chunk_path.exists():
            return chunk_path.read_bytes()
        return None
    
    def list_hashes(self) -> Set[str]:
        """List all chunk hashes in the store."""
        hashes = set()
        for prefix_dir in self.store_path.iterdir():
            if prefix_dir.is_dir() and len(prefix_dir.name) == 2:
                for chunk_file in prefix_dir.glob("**/*.chunk"):
                    hashes.add(chunk_file.stem)
        return hashes
    
    def count(self) -> int:
        """Return number of chunks in the store."""
        return len(self.list_hashes())
    
    def total_size(self) -> int:
        """Return total size of all chunks in bytes."""
        total = 0
        for prefix_dir in self.store_path.iterdir():
            if prefix_dir.is_dir():
                for chunk_file in prefix_dir.glob("**/*.chunk"):
                    total += chunk_file.stat().st_size
        return total


class FileStore:
    """
    Content-addressable storage for non-region files.
    
    Storage layout:
        file_store/
          ab/
            abc123def456....blob
    """
    
    def __init__(self, store_path: Path):
        """
        Initialize file store.
        
        Args:
            store_path: Root directory for file storage
        """
        self.store_path = Path(store_path)
        self.store_path.mkdir(parents=True, exist_ok=True)
    
    def _get_file_path(self, hash_hex: str) -> Path:
        """Get full path for a file by its hash."""
        return self.store_path / hash_hex[:2] / hash_hex / f"{hash_hex}.blob"
    
    def has(self, hash_hex: str) -> bool:
        """Check if a file exists in the store."""
        return self._get_file_path(hash_hex).exists()
    
    def put_bytes(self, data: bytes) -> str:
        """
        Store raw bytes.
        
        Args:
            data: File contents
            
        Returns:
            Hash of the stored file
        """
        hash_hex = hash_bytes(data)
        file_path = self._get_file_path(hash_hex)
        
        if not file_path.exists():
            file_path.parent.mkdir(parents=True, exist_ok=True)
            file_path.write_bytes(data)
        
        return hash_hex
    
    def put_file(self, source_path: Path) -> str:
        """
        Store a file from disk.
        
        Args:
            source_path: Path to file to store
            
        Returns:
            Hash of the stored file
        """
        hash_hex = hash_file(source_path)
        file_path = self._get_file_path(hash_hex)
        
        if not file_path.exists():
            file_path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source_path, file_path)
        
        return hash_hex
    
    def get(self, hash_hex: str) -> Optional[bytes]:
        """
        Retrieve file contents by hash.
        
        Args:
            hash_hex: Hash of the file to retrieve
            
        Returns:
            File contents, or None if not found
        """
        file_path = self._get_file_path(hash_hex)
        if file_path.exists():
            return file_path.read_bytes()
        return None
    
    def copy_to(self, hash_hex: str, dest_path: Path) -> bool:
        """
        Copy a stored file to a destination path.
        
        Args:
            hash_hex: Hash of the file to copy
            dest_path: Destination path
            
        Returns:
            True if successful, False if file not found
        """
        file_path = self._get_file_path(hash_hex)
        if file_path.exists():
            dest_path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(file_path, dest_path)
            return True
        return False
    
    def list_hashes(self) -> Set[str]:
        """List all file hashes in the store."""
        hashes = set()
        for prefix_dir in self.store_path.iterdir():
            if prefix_dir.is_dir() and len(prefix_dir.name) == 2:
                for blob_file in prefix_dir.glob("**/*.blob"):
                    hashes.add(blob_file.stem)
        return hashes
    
    def count(self) -> int:
        """Return number of files in the store."""
        return len(self.list_hashes())
    
    def total_size(self) -> int:
        """Return total size of all files in bytes."""
        total = 0
        for prefix_dir in self.store_path.iterdir():
            if prefix_dir.is_dir():
                for blob_file in prefix_dir.glob("**/*.blob"):
                    total += blob_file.stat().st_size
        return total


class DiffStore:
    """
    Content-addressable storage for chunk diffs.
    
    Storage layout:
        diff_store/
          ab/
            abc123def456....diff
    
    Diff files are compressed JSON containing:
    - base_hash: Hash of the base chunk
    - operations: List of diff operations
    """
    
    def __init__(self, store_path: Path):
        self.store_path = Path(store_path)
        self.store_path.mkdir(parents=True, exist_ok=True)
    
    def _get_diff_path(self, target_hash: str) -> Path:
        """Get full path for a diff by target chunk hash."""
        return self.store_path / target_hash[:2] / target_hash / f"{target_hash}.diff"
    
    def has(self, target_hash: str) -> bool:
        """Check if a diff exists for the target hash."""
        return self._get_diff_path(target_hash).exists()
    
    def put(self, target_hash: str, diff_data: bytes) -> None:
        """
        Store a diff for a target chunk.
        
        Args:
            target_hash: Hash of the target chunk (result of applying diff)
            diff_data: Serialized diff data
        """
        diff_path = self._get_diff_path(target_hash)
        if not diff_path.exists():
            diff_path.parent.mkdir(parents=True, exist_ok=True)
            diff_path.write_bytes(diff_data)
    
    def get(self, target_hash: str) -> Optional[bytes]:
        """Retrieve diff data by target hash."""
        diff_path = self._get_diff_path(target_hash)
        if diff_path.exists():
            return diff_path.read_bytes()
        return None
    
    def list_hashes(self) -> Set[str]:
        """List all target hashes that have diffs."""
        hashes = set()
        for prefix_dir in self.store_path.iterdir():
            if prefix_dir.is_dir() and len(prefix_dir.name) == 2:
                for diff_file in prefix_dir.glob("**/*.diff"):
                    hashes.add(diff_file.stem)
        return hashes
    
    def count(self) -> int:
        return len(self.list_hashes())
    
    def total_size(self) -> int:
        total = 0
        for prefix_dir in self.store_path.iterdir():
            if prefix_dir.is_dir():
                for diff_file in prefix_dir.glob("**/*.diff"):
                    total += diff_file.stat().st_size
        return total


class FileBackupStore:
    """
    File-based combined store managing chunks, files, and diffs.
    
    Directory layout:
        backup_store/
          chunks/
            ab/abc123....chunk
          files/
            cd/cdef78....blob
          diffs/
            ef/efgh90....diff
          snapshots/
            2024-01-15T10-30-00Z.json
    """
    
    def __init__(self, store_path: Path):
        """
        Initialize combined backup store.
        
        Args:
            store_path: Root directory for all backup data
        """
        self.store_path = Path(store_path)
        self.store_path.mkdir(parents=True, exist_ok=True)
        
        self.chunks = ChunkStore(self.store_path / "chunks")
        self.files = FileStore(self.store_path / "files")
        self.diffs = DiffStore(self.store_path / "diffs")
        self.snapshots_path = self.store_path / "snapshots"
        self.snapshots_path.mkdir(parents=True, exist_ok=True)
    
    def get_snapshot_path(self, snapshot_id: str) -> Path:
        """Get path for a snapshot manifest file."""
        # Sanitize snapshot_id for filesystem
        safe_id = snapshot_id.replace(":", "-").replace("/", "-")
        return self.snapshots_path / f"{safe_id}.json"
    
    def list_snapshots(self) -> list:
        """List all snapshot IDs."""
        return [p.stem for p in self.snapshots_path.glob("*.json")]
    
    def stats(self) -> dict:
        """Get storage statistics."""
        return {
            "chunks": self.chunks.count(),
            "chunks_size": self.chunks.total_size(),
            "files": self.files.count(),
            "files_size": self.files.total_size(),
            "diffs": self.diffs.count(),
            "diffs_size": self.diffs.total_size(),
            "snapshots": len(self.list_snapshots()),
        }


def BackupStore(store_path: Path, storage_type: str = "auto"):
    """
    Factory function to create the appropriate backup store.
    
    Args:
        store_path: Root directory for backup data
        storage_type: "auto" (detect), "sqlite", or "files"
        
    Returns:
        FileBackupStore or SQLiteBackupStore instance
    """
    store_path = Path(store_path)
    
    if storage_type == "auto":
        # Auto-detect: check for store.db (SQLite) or chunks/ directory (file-based)
        if (store_path / "store.db").exists():
            storage_type = "sqlite"
        elif (store_path / "chunks").exists():
            storage_type = "files"
        else:
            # New store - default to SQLite for better space efficiency
            storage_type = "sqlite"
    
    if storage_type == "sqlite":
        from .store_sqlite import SQLiteBackupStore
        return SQLiteBackupStore(store_path)
    else:
        return FileBackupStore(store_path)
