"""
Version-based hierarchical SQLite storage for chunks and files.

Schema:
- regions(region_id, path): Maps region file paths to integer IDs
- chunks(region_id, cx, cz, version, is_diff, data): Chunk data indexed by location + version
- files(path, version, data): Non-chunk files indexed by path + version

Version numbers correspond to snapshot numbers (0-indexed).
"""

import sqlite3
import re
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional, Set, Tuple, Dict, List


class RegionStore:
    """Manages region path to ID mapping."""
    
    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn
        self._cache: Dict[str, int] = {}  # path -> region_id
        self._reverse_cache: Dict[int, str] = {}  # region_id -> path
        self._ensure_table()
        self._load_cache()
    
    def _ensure_table(self):
        self.conn.execute("""
            CREATE TABLE IF NOT EXISTS regions (
                region_id INTEGER PRIMARY KEY AUTOINCREMENT,
                path TEXT UNIQUE NOT NULL
            )
        """)
        self.conn.commit()
    
    def _load_cache(self):
        """Load all region mappings into memory (small table)."""
        cursor = self.conn.execute("SELECT region_id, path FROM regions")
        for region_id, path in cursor.fetchall():
            self._cache[path] = region_id
            self._reverse_cache[region_id] = path
    
    def get_or_create(self, path: str) -> int:
        """Get region_id for a path, creating if necessary."""
        if path in self._cache:
            return self._cache[path]
        
        cursor = self.conn.execute(
            "INSERT INTO regions (path) VALUES (?) RETURNING region_id",
            (path,)
        )
        region_id = cursor.fetchone()[0]
        self.conn.commit()
        
        self._cache[path] = region_id
        self._reverse_cache[region_id] = path
        return region_id
    
    def get_id(self, path: str) -> Optional[int]:
        """Get region_id for a path, or None if not exists."""
        return self._cache.get(path)
    
    def get_path(self, region_id: int) -> Optional[str]:
        """Get path for a region_id, or None if not exists."""
        return self._reverse_cache.get(region_id)
    
    def list_all(self) -> List[Tuple[int, str]]:
        """List all (region_id, path) pairs."""
        return list(self._reverse_cache.items())


class ChunkStoreV2:
    """
    Version-based chunk storage with hierarchical indexing.
    
    Chunks are indexed by (region_id, cx, cz, version) where:
    - region_id: Integer ID from RegionStore
    - cx, cz: Chunk coordinates within region (0-31)
    - version: Snapshot number when this chunk version was created
    """
    
    def __init__(self, conn: sqlite3.Connection, regions: RegionStore):
        self.conn = conn
        self.regions = regions
        self._ensure_table()
    
    def _ensure_table(self):
        self.conn.execute("""
            CREATE TABLE IF NOT EXISTS chunks (
                region_id INTEGER NOT NULL,
                cx INTEGER NOT NULL,
                cz INTEGER NOT NULL,
                version INTEGER NOT NULL,
                is_diff INTEGER NOT NULL DEFAULT 0,
                data BLOB NOT NULL,
                PRIMARY KEY (region_id, cx, cz, version)
            )
        """)
        self.conn.commit()
    
    def has(self, region_path: str, cx: int, cz: int, version: int) -> bool:
        """Check if a specific chunk version exists."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return False
        
        cursor = self.conn.execute(
            "SELECT 1 FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?",
            (region_id, cx, cz, version)
        )
        return cursor.fetchone() is not None
    
    def put(self, region_path: str, cx: int, cz: int, version: int, 
            data: bytes, is_diff: bool = False) -> None:
        """Store a chunk version."""
        region_id = self.regions.get_or_create(region_path)
        
        self.conn.execute(
            """INSERT OR REPLACE INTO chunks 
               (region_id, cx, cz, version, is_diff, data) 
               VALUES (?, ?, ?, ?, ?, ?)""",
            (region_id, cx, cz, version, 1 if is_diff else 0, data)
        )
        self.conn.commit()
    
    def get(self, region_path: str, cx: int, cz: int, version: int) -> Optional[bytes]:
        """Retrieve a specific chunk version."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return None
        
        cursor = self.conn.execute(
            "SELECT data FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?",
            (region_id, cx, cz, version)
        )
        row = cursor.fetchone()
        return row[0] if row else None
    
    def is_diff(self, region_path: str, cx: int, cz: int, version: int) -> bool:
        """Check if a chunk version is stored as a diff."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return False
        
        cursor = self.conn.execute(
            "SELECT is_diff FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?",
            (region_id, cx, cz, version)
        )
        row = cursor.fetchone()
        return bool(row[0]) if row else False
    
    def get_latest_version(self, region_path: str, cx: int, cz: int, 
                           max_version: Optional[int] = None) -> Optional[int]:
        """Get the latest version number for a chunk, optionally up to max_version."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return None
        
        if max_version is not None:
            cursor = self.conn.execute(
                """SELECT MAX(version) FROM chunks 
                   WHERE region_id = ? AND cx = ? AND cz = ? AND version <= ?""",
                (region_id, cx, cz, max_version)
            )
        else:
            cursor = self.conn.execute(
                "SELECT MAX(version) FROM chunks WHERE region_id = ? AND cx = ? AND cz = ?",
                (region_id, cx, cz)
            )
        
        row = cursor.fetchone()
        return row[0] if row and row[0] is not None else None
    
    def get_previous_version(self, region_path: str, cx: int, cz: int, 
                             version: int) -> Optional[int]:
        """Get the version before the given version for a chunk."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return None
        
        cursor = self.conn.execute(
            """SELECT MAX(version) FROM chunks 
               WHERE region_id = ? AND cx = ? AND cz = ? AND version < ?""",
            (region_id, cx, cz, version)
        )
        row = cursor.fetchone()
        return row[0] if row and row[0] is not None else None
    
    def get_region_chunks(self, region_path: str, version: int) -> Dict[Tuple[int, int], Tuple[int, bool]]:
        """
        Get all chunks in a region at a specific snapshot version.
        
        Returns dict of (cx, cz) -> (chunk_version, is_diff)
        where chunk_version is the latest version <= snapshot version.
        """
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return {}
        
        # Get latest version of each chunk up to the given version
        cursor = self.conn.execute(
            """SELECT cx, cz, MAX(version), is_diff FROM chunks
               WHERE region_id = ? AND version <= ?
               GROUP BY cx, cz""",
            (region_id, version)
        )
        
        result = {}
        for cx, cz, chunk_ver, is_diff in cursor.fetchall():
            result[(cx, cz)] = (chunk_ver, bool(is_diff))
        
        return result
    
    def count(self) -> int:
        """Return total number of chunk versions stored."""
        cursor = self.conn.execute("SELECT COUNT(*) FROM chunks")
        return cursor.fetchone()[0]
    
    def total_size(self) -> int:
        """Return total size of all chunk data in bytes."""
        cursor = self.conn.execute("SELECT COALESCE(SUM(LENGTH(data)), 0) FROM chunks")
        return cursor.fetchone()[0]


class FileStoreV2:
    """
    Version-based file storage for non-chunk files.
    
    Files are indexed by (path, version) where:
    - path: Relative file path (e.g., "level.dat", "playerdata/uuid.dat")
    - version: Snapshot number when this file version was created
    """
    
    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn
        self._ensure_table()
    
    def _ensure_table(self):
        self.conn.execute("""
            CREATE TABLE IF NOT EXISTS files (
                path TEXT NOT NULL,
                version INTEGER NOT NULL,
                data BLOB NOT NULL,
                PRIMARY KEY (path, version)
            )
        """)
        self.conn.commit()
    
    def has(self, path: str, version: int) -> bool:
        """Check if a specific file version exists."""
        cursor = self.conn.execute(
            "SELECT 1 FROM files WHERE path = ? AND version = ?",
            (path, version)
        )
        return cursor.fetchone() is not None
    
    def put(self, path: str, version: int, data: bytes) -> None:
        """Store a file version."""
        self.conn.execute(
            "INSERT OR REPLACE INTO files (path, version, data) VALUES (?, ?, ?)",
            (path, version, data)
        )
        self.conn.commit()
    
    def get(self, path: str, version: int) -> Optional[bytes]:
        """Retrieve a specific file version."""
        cursor = self.conn.execute(
            "SELECT data FROM files WHERE path = ? AND version = ?",
            (path, version)
        )
        row = cursor.fetchone()
        return row[0] if row else None
    
    def get_latest_version(self, path: str, max_version: Optional[int] = None) -> Optional[int]:
        """Get the latest version number for a file."""
        if max_version is not None:
            cursor = self.conn.execute(
                "SELECT MAX(version) FROM files WHERE path = ? AND version <= ?",
                (path, max_version)
            )
        else:
            cursor = self.conn.execute(
                "SELECT MAX(version) FROM files WHERE path = ?",
                (path,)
            )
        
        row = cursor.fetchone()
        return row[0] if row and row[0] is not None else None
    
    def list_files_at_version(self, version: int) -> Dict[str, int]:
        """
        Get all files at a specific snapshot version.
        
        Returns dict of path -> file_version
        where file_version is the latest version <= snapshot version.
        """
        cursor = self.conn.execute(
            """SELECT path, MAX(version) FROM files
               WHERE version <= ?
               GROUP BY path""",
            (version,)
        )
        
        return {path: ver for path, ver in cursor.fetchall()}
    
    def copy_to(self, path: str, version: int, dest_path: Path) -> bool:
        """Copy a stored file to a destination path."""
        data = self.get(path, version)
        if data is not None:
            dest_path.parent.mkdir(parents=True, exist_ok=True)
            dest_path.write_bytes(data)
            return True
        return False
    
    def count(self) -> int:
        """Return total number of file versions stored."""
        cursor = self.conn.execute("SELECT COUNT(*) FROM files")
        return cursor.fetchone()[0]
    
    def total_size(self) -> int:
        """Return total size of all file data in bytes."""
        cursor = self.conn.execute("SELECT COALESCE(SUM(LENGTH(data)), 0) FROM files")
        return cursor.fetchone()[0]


class BackupStoreV2:
    """
    Version-based backup store with hierarchical chunk indexing.
    
    Storage layout:
        backup_store/
          store.db          <- Chunks, files, regions tables
          snapshots/
            0.json          <- Snapshot 0 manifest
            1.json          <- Snapshot 1 manifest
            ...
    """
    
    DB_FILENAME = "store.db"
    
    def __init__(self, store_path: Path):
        self.store_path = Path(store_path)
        self.store_path.mkdir(parents=True, exist_ok=True)
        
        db_path = self.store_path / self.DB_FILENAME
        self.conn = sqlite3.connect(str(db_path), check_same_thread=False)
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA synchronous=NORMAL")
        
        self.regions = RegionStore(self.conn)
        self.chunks = ChunkStoreV2(self.conn, self.regions)
        self.files = FileStoreV2(self.conn)
        
        self.snapshots_path = self.store_path / "snapshots"
        self.snapshots_path.mkdir(parents=True, exist_ok=True)
    
    def get_snapshot_path(self, version: int) -> Path:
        """Get path for a snapshot manifest file by version number."""
        # Look for existing file with this version
        for p in self.snapshots_path.glob("*_*.json"):
            match = re.match(r'(.+)_(\d+)\.json$', p.name)
            if match and int(match.group(2)) == version:
                return p
        # Return path for new snapshot (will be created with timestamp)
        return self.snapshots_path / f"pending_{version}.json"
    
    def create_snapshot_path(self, version: int) -> Path:
        """Create a new snapshot manifest path with timestamp and version."""
        timestamp = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H-%M-%SZ")
        return self.snapshots_path / f"{timestamp}_{version}.json"
    
    def get_next_version(self) -> int:
        """Get the next available snapshot version number."""
        existing = self.list_snapshot_versions()
        return max(existing) + 1 if existing else 0
    
    def list_snapshot_versions(self) -> List[int]:
        """List all snapshot version numbers."""
        versions = []
        for p in self.snapshots_path.glob("*_*.json"):
            match = re.match(r'(.+)_(\d+)\.json$', p.name)
            if match:
                try:
                    versions.append(int(match.group(2)))
                except ValueError:
                    pass
        return sorted(versions)
    
    def list_snapshots(self) -> List[Tuple[str, int]]:
        """List all snapshots as (timestamp, version) pairs."""
        snapshots = []
        for p in self.snapshots_path.glob("*_*.json"):
            match = re.match(r'(.+)_(\d+)\.json$', p.name)
            if match:
                try:
                    snapshots.append((match.group(1), int(match.group(2))))
                except ValueError:
                    pass
        return sorted(snapshots, key=lambda x: x[1])
    
    def stats(self) -> dict:
        """Get storage statistics."""
        return {
            "regions": len(self.regions.list_all()),
            "chunk_versions": self.chunks.count(),
            "chunks_size": self.chunks.total_size(),
            "file_versions": self.files.count(),
            "files_size": self.files.total_size(),
            "snapshots": len(self.list_snapshot_versions()),
        }
    
    def vacuum(self):
        """Reclaim unused space in the database."""
        self.conn.execute("VACUUM")
    
    def close(self):
        """Close database connection."""
        self.conn.close()
