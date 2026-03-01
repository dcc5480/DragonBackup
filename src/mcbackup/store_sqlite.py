"""
SQLite-based content-addressable storage for chunks, files, and diffs.

Provides the same interface as store.py but uses a single SQLite database,
eliminating filesystem overhead from many small files.

Database schema:
    chunks(hash TEXT PRIMARY KEY, data BLOB)
    files(hash TEXT PRIMARY KEY, data BLOB)  
    diffs(hash TEXT PRIMARY KEY, data BLOB)
"""

import sqlite3
import shutil
from pathlib import Path
from typing import Optional, Set

from .hashing import hash_bytes, hash_file, hash_chunk_content


class SQLiteChunkStore:
    """
    SQLite-based content-addressable storage for compressed chunk blobs.
    """
    
    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn
        self._ensure_table()
    
    def _ensure_table(self):
        self.conn.execute("""
            CREATE TABLE IF NOT EXISTS chunks (
                hash TEXT PRIMARY KEY,
                data BLOB NOT NULL
            )
        """)
        self.conn.commit()
    
    def has(self, hash_hex: str) -> bool:
        """Check if a chunk exists in the store."""
        cursor = self.conn.execute(
            "SELECT 1 FROM chunks WHERE hash = ?", (hash_hex,)
        )
        return cursor.fetchone() is not None
    
    def put(self, compressed_blob: bytes, content_hash: Optional[str] = None) -> str:
        """
        Store a compressed chunk blob.
        
        Args:
            compressed_blob: Raw compressed chunk data
            content_hash: Pre-computed content hash (if None, computed from decompressed content)
            
        Returns:
            Content hash of the stored chunk
        """
        hash_hex = content_hash or hash_chunk_content(compressed_blob)
        
        if not self.has(hash_hex):
            self.conn.execute(
                "INSERT INTO chunks (hash, data) VALUES (?, ?)",
                (hash_hex, compressed_blob)
            )
            self.conn.commit()
        
        return hash_hex
    
    def update(self, content_hash: str, compressed_blob: bytes) -> bool:
        """
        Update an existing chunk with new compression.
        
        Returns:
            True if updated, False if chunk doesn't exist
        """
        if self.has(content_hash):
            self.conn.execute(
                "UPDATE chunks SET data = ? WHERE hash = ?",
                (compressed_blob, content_hash)
            )
            self.conn.commit()
            return True
        return False
    
    def get(self, hash_hex: str) -> Optional[bytes]:
        """Retrieve a chunk by its hash."""
        cursor = self.conn.execute(
            "SELECT data FROM chunks WHERE hash = ?", (hash_hex,)
        )
        row = cursor.fetchone()
        return row[0] if row else None
    
    def list_hashes(self) -> Set[str]:
        """List all chunk hashes in the store."""
        cursor = self.conn.execute("SELECT hash FROM chunks")
        return {row[0] for row in cursor.fetchall()}
    
    def count(self) -> int:
        """Return number of chunks in the store."""
        cursor = self.conn.execute("SELECT COUNT(*) FROM chunks")
        return cursor.fetchone()[0]
    
    def total_size(self) -> int:
        """Return total size of all chunk data in bytes."""
        cursor = self.conn.execute("SELECT COALESCE(SUM(LENGTH(data)), 0) FROM chunks")
        return cursor.fetchone()[0]


class SQLiteFileStore:
    """
    SQLite-based content-addressable storage for non-region files.
    """
    
    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn
        self._ensure_table()
    
    def _ensure_table(self):
        self.conn.execute("""
            CREATE TABLE IF NOT EXISTS files (
                hash TEXT PRIMARY KEY,
                data BLOB NOT NULL
            )
        """)
        self.conn.commit()
    
    def has(self, hash_hex: str) -> bool:
        """Check if a file exists in the store."""
        cursor = self.conn.execute(
            "SELECT 1 FROM files WHERE hash = ?", (hash_hex,)
        )
        return cursor.fetchone() is not None
    
    def put_bytes(self, data: bytes) -> str:
        """Store raw bytes."""
        hash_hex = hash_bytes(data)
        
        if not self.has(hash_hex):
            self.conn.execute(
                "INSERT INTO files (hash, data) VALUES (?, ?)",
                (hash_hex, data)
            )
            self.conn.commit()
        
        return hash_hex
    
    def put_file(self, source_path: Path) -> str:
        """Store a file from disk."""
        hash_hex = hash_file(source_path)
        
        if not self.has(hash_hex):
            data = source_path.read_bytes()
            self.conn.execute(
                "INSERT INTO files (hash, data) VALUES (?, ?)",
                (hash_hex, data)
            )
            self.conn.commit()
        
        return hash_hex
    
    def get(self, hash_hex: str) -> Optional[bytes]:
        """Retrieve file contents by hash."""
        cursor = self.conn.execute(
            "SELECT data FROM files WHERE hash = ?", (hash_hex,)
        )
        row = cursor.fetchone()
        return row[0] if row else None
    
    def copy_to(self, hash_hex: str, dest_path: Path) -> bool:
        """Copy a stored file to a destination path."""
        data = self.get(hash_hex)
        if data is not None:
            dest_path.parent.mkdir(parents=True, exist_ok=True)
            dest_path.write_bytes(data)
            return True
        return False
    
    def list_hashes(self) -> Set[str]:
        """List all file hashes in the store."""
        cursor = self.conn.execute("SELECT hash FROM files")
        return {row[0] for row in cursor.fetchall()}
    
    def count(self) -> int:
        """Return number of files in the store."""
        cursor = self.conn.execute("SELECT COUNT(*) FROM files")
        return cursor.fetchone()[0]
    
    def total_size(self) -> int:
        """Return total size of all file data in bytes."""
        cursor = self.conn.execute("SELECT COALESCE(SUM(LENGTH(data)), 0) FROM files")
        return cursor.fetchone()[0]


class SQLiteDiffStore:
    """
    SQLite-based content-addressable storage for chunk diffs.
    """
    
    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn
        self._ensure_table()
    
    def _ensure_table(self):
        self.conn.execute("""
            CREATE TABLE IF NOT EXISTS diffs (
                hash TEXT PRIMARY KEY,
                data BLOB NOT NULL
            )
        """)
        self.conn.commit()
    
    def has(self, target_hash: str) -> bool:
        """Check if a diff exists for the target hash."""
        cursor = self.conn.execute(
            "SELECT 1 FROM diffs WHERE hash = ?", (target_hash,)
        )
        return cursor.fetchone() is not None
    
    def put(self, target_hash: str, diff_data: bytes) -> None:
        """Store a diff for a target chunk."""
        if not self.has(target_hash):
            self.conn.execute(
                "INSERT INTO diffs (hash, data) VALUES (?, ?)",
                (target_hash, diff_data)
            )
            self.conn.commit()
    
    def get(self, target_hash: str) -> Optional[bytes]:
        """Retrieve diff data by target hash."""
        cursor = self.conn.execute(
            "SELECT data FROM diffs WHERE hash = ?", (target_hash,)
        )
        row = cursor.fetchone()
        return row[0] if row else None
    
    def list_hashes(self) -> Set[str]:
        """List all target hashes that have diffs."""
        cursor = self.conn.execute("SELECT hash FROM diffs")
        return {row[0] for row in cursor.fetchall()}
    
    def count(self) -> int:
        cursor = self.conn.execute("SELECT COUNT(*) FROM diffs")
        return cursor.fetchone()[0]
    
    def total_size(self) -> int:
        cursor = self.conn.execute("SELECT COALESCE(SUM(LENGTH(data)), 0) FROM diffs")
        return cursor.fetchone()[0]


class SQLiteBackupStore:
    """
    Combined SQLite-based store managing chunks, files, and diffs.
    
    Storage layout:
        backup_store/
          store.db          <- All chunks, files, diffs
          snapshots/
            2024-01-15T10-30-00Z.json
    """
    
    DB_FILENAME = "store.db"
    
    def __init__(self, store_path: Path):
        """
        Initialize combined backup store.
        
        Args:
            store_path: Root directory for all backup data
        """
        self.store_path = Path(store_path)
        self.store_path.mkdir(parents=True, exist_ok=True)
        
        db_path = self.store_path / self.DB_FILENAME
        self.conn = sqlite3.connect(str(db_path), check_same_thread=False)
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA synchronous=NORMAL")
        
        self.chunks = SQLiteChunkStore(self.conn)
        self.files = SQLiteFileStore(self.conn)
        self.diffs = SQLiteDiffStore(self.conn)
        self.snapshots_path = self.store_path / "snapshots"
        self.snapshots_path.mkdir(parents=True, exist_ok=True)
    
    def get_snapshot_path(self, snapshot_id: str) -> Path:
        """Get path for a snapshot manifest file."""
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
    
    def vacuum(self):
        """Reclaim unused space in the database."""
        self.conn.execute("VACUUM")
    
    def close(self):
        """Close database connection."""
        self.conn.close()


def migrate_to_sqlite(file_store_path: Path, sqlite_store_path: Path, verbose: bool = True) -> dict:
    """
    Migrate a file-based BackupStore to SQLite-based storage.
    
    Args:
        file_store_path: Path to existing file-based store
        sqlite_store_path: Path for new SQLite-based store
        verbose: Print progress messages
        
    Returns:
        Statistics dict with counts of migrated items
    """
    from .store import BackupStore as FileBackupStore
    
    if not file_store_path.exists():
        raise ValueError(f"Source store not found: {file_store_path}")
    
    if sqlite_store_path.exists() and (sqlite_store_path / SQLiteBackupStore.DB_FILENAME).exists():
        raise ValueError(f"Destination already has a database: {sqlite_store_path}")
    
    file_store = FileBackupStore(file_store_path)
    sqlite_store = SQLiteBackupStore(sqlite_store_path)
    
    stats = {"chunks": 0, "files": 0, "diffs": 0, "snapshots": 0}
    
    # Migrate chunks
    chunk_hashes = file_store.chunks.list_hashes()
    if verbose:
        print(f"Migrating {len(chunk_hashes)} chunks...")
    for i, h in enumerate(chunk_hashes):
        data = file_store.chunks.get(h)
        if data:
            sqlite_store.chunks.put(data, content_hash=h)
            stats["chunks"] += 1
        if verbose and (i + 1) % 1000 == 0:
            print(f"  {i + 1}/{len(chunk_hashes)} chunks")
    
    # Migrate files
    file_hashes = file_store.files.list_hashes()
    if verbose:
        print(f"Migrating {len(file_hashes)} files...")
    for h in file_hashes:
        data = file_store.files.get(h)
        if data:
            sqlite_store.conn.execute(
                "INSERT OR IGNORE INTO files (hash, data) VALUES (?, ?)",
                (h, data)
            )
            stats["files"] += 1
    sqlite_store.conn.commit()
    
    # Migrate diffs
    diff_hashes = file_store.diffs.list_hashes()
    if verbose:
        print(f"Migrating {len(diff_hashes)} diffs...")
    for h in diff_hashes:
        data = file_store.diffs.get(h)
        if data:
            sqlite_store.diffs.put(h, data)
            stats["diffs"] += 1
    
    # Copy snapshot manifests
    if verbose:
        print("Copying snapshot manifests...")
    for snapshot_file in file_store.snapshots_path.glob("*.json"):
        dest = sqlite_store.snapshots_path / snapshot_file.name
        shutil.copy2(snapshot_file, dest)
        stats["snapshots"] += 1
    
    if verbose:
        print("Running VACUUM to optimize database...")
    sqlite_store.vacuum()
    sqlite_store.close()
    
    return stats
