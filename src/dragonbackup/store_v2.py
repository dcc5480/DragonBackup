"""
Version-based hierarchical SQLite storage for chunks and files.

Schema:
- regions(region_id, path): Maps region file paths to integer IDs
- chunks(region_id, cx, cz, version, is_diff, data): Chunk data indexed by location + version
- files(path, version, data): Non-chunk files indexed by path + version

Version numbers correspond to snapshot numbers (0-indexed).
"""

import os
import sqlite3

import xxhash
import gzip
import re
import zlib
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional, Tuple, Dict, List

from .file_encoding import (DEFLATE, MIN_DEDUP_SIZE, RAW, SAME_AS, compress_part, decode_same_as, encode_full,
                            encode_same_as, inflate)


def normalize_store_key(path: str) -> str:
    """A store key from a path relative to a world or environment: '/'-separated.

    A backslash is a separator only on Windows; elsewhere it is part of a name (some mods
    write folders such as "world\\Mod statistics\\" on Linux servers).
    """
    return path.replace('\\', '/') if os.sep == '\\' else path


def legacy_store_key(path: str) -> str:
    """A key from a manifest written before store format 7 (no "keys_exact").

    Those engines turned every backslash into '/', and the oldest wrote Windows separators
    as they were.
    """
    return path.replace('\\', '/')


def store_key_to_path(path: str) -> Path:
    """Convert a normalized or legacy store key into a local filesystem path.

    Refuses a key that would lead outside the folder it is joined to (a ".." part or a
    drive): a store from someone else must not write anywhere but a restore's target."""
    key = normalize_store_key(path)
    normalized = key.strip('/')
    if not normalized:
        return Path()
    parts = normalized.split('/')
    if key.startswith('/') or '..' in parts or re.fullmatch(r'[A-Za-z]:', parts[0]):
        raise ValueError(f"The snapshot names a path outside the world folder, refusing it: {path}")
    return Path(*parts)


_WINDOWS_RESERVED = re.compile(r'(con|prn|aux|nul|com[1-9]|lpt[1-9])(\..*)?')


def windows_name_problem(key: str) -> Optional[str]:
    """Why Windows cannot hold the store key's path, or None if it can.

    A store made on Linux or macOS may contain such names (a ':' in a name, a name ending
    in a dot, "aux.txt"); restoring one on Windows would fail or, with a ':', write an NTFS
    alternate data stream of another file instead. Restores on Windows refuse them by name.
    """
    for part in re.split(r'[/\\]', key):
        if not part:
            continue
        for c in part:
            if ord(c) < 32 or c in '<>:"|?*':
                what = 'a control character' if ord(c) < 32 else f"'{c}'"
                return f'the name "{part}" contains {what}, which Windows does not allow'
        if part[-1] in '. ':
            return f'the name "{part}" ends with {"a dot" if part[-1] == "." else "a space"}, which Windows does not allow'
        if _WINDOWS_RESERVED.fullmatch(part.lower()):
            return f'"{part}" is a reserved device name on Windows'
    return None


def windows_refusal(key: str) -> Optional[str]:
    """On Windows, the message for a key that cannot be restored there; otherwise None."""
    if os.sep != '\\':
        return None
    problem = windows_name_problem(key)
    if problem is None:
        return None
    return (f'{key}: not restored, {problem} (the store was made on another system; '
            'restore it on Linux or macOS to get this file)')


def store_key_variants(path: str) -> List[str]:
    """The key as it is, then its backslash-separated form (rows the oldest Windows engines wrote).

    Keys are never converted again: on Windows a key from a Linux store may hold a backslash.
    """
    normalized = path
    variants = [normalized]
    legacy = normalized.replace('/', '\\')
    if legacy != normalized:
        variants.append(legacy)
    return variants


# Store format history:
#   1: original V2 store
#   2: byte-exact restores (typed NBT, exact containers), verified diffs, content hashes
#   3: full chunk versions are identified by blob_hash (hash of their compressed bytes)
#      instead of content_hash, so backups need not decompress them; diffs are compressed
#      with a built-in dictionary and name their base by version only
#   4: diffs in the compact layout with dictionary 2 (dragonbackup.chunk_diff); snapshot
#      payloads may be deltas against an earlier full payload
#   5: chunk_volatile
#   6: large files stored in parts (files.parts, file_parts; see large_files)
#   7: a backslash in a key is part of a name, not a separator (manifests say so with
#      "keys_exact"; see normalize_store_key)
#   8: full file versions and large files' parts compressed, or shared with another stored
#      version, and append diffs for files that only grew (files.encoding, files.size,
#      file_parts.encoding; see file_encoding and large_files)
STORE_FORMAT_VERSION = 8


class StoreFormatError(Exception):
    """The store was written in a newer format than this version supports."""

# SQLite page size for new stores (existing stores keep theirs); same as the Java engine.
NEW_STORE_PAGE_SIZE = 65536


def content_hash_bytes(data: bytes) -> bytes:
    """64-bit content hash recorded for stored chunk/file versions.

    It detects corruption and restore bugs (not deliberate tampering), for which a
    2^-64 chance of an accidental match is ample; 8 bytes keeps it small next to
    typical diffs (often under 200 bytes)."""
    return xxhash.xxh3_64(data).digest()


def _ensure_content_hash_column(conn: sqlite3.Connection, table: str) -> None:
    columns = {row[1] for row in conn.execute(f"PRAGMA table_info({table})")}
    if 'content_hash' not in columns:
        conn.execute(f"ALTER TABLE {table} ADD COLUMN content_hash BLOB")
    if table == 'chunks' and 'blob_hash' not in columns:
        conn.execute("ALTER TABLE chunks ADD COLUMN blob_hash BLOB")


class CommitBatcher:
    """Batch SQLite commits to avoid one commit per stored chunk or file."""

    def __init__(self, batch_size: int = 1000):
        self.batch_size = batch_size
        self.pending_writes = 0

    def after_write(self, conn: sqlite3.Connection) -> None:
        """Record a write and commit only when the batch threshold is reached."""
        self.pending_writes += 1
        if self.pending_writes >= self.batch_size:
            conn.commit()
            self.pending_writes = 0

    def flush(self, conn: sqlite3.Connection) -> None:
        """Commit any buffered writes immediately."""
        if self.pending_writes > 0:
            conn.commit()
            self.pending_writes = 0


def decompress_chunk_for_storage(blob: bytes) -> bytes:
    """
    Decompress a chunk blob for uncompressed storage.
    
    Input: Region file format (4-byte length + 1-byte compression + compressed data)
    Output: 1-byte compression type + raw NBT data (uncompressed)
    """
    if len(blob) < 5:
        return blob
    
    compression_type = blob[4]
    compressed_data = blob[5:]
    
    try:
        if compression_type == 1:  # GZip
            raw_nbt = gzip.decompress(compressed_data)
        elif compression_type == 2:  # Zlib
            raw_nbt = zlib.decompress(compressed_data)
        elif compression_type == 3:  # Uncompressed
            raw_nbt = compressed_data
        elif compression_type == 4:  # LZ4 (if supported)
            try:
                import lz4.block
                raw_nbt = lz4.block.decompress(compressed_data)
            except ImportError:
                return blob  # Can't decompress, store as-is
        else:
            return blob  # Unknown, store as-is
        
        # Store: 1-byte compression type + raw NBT
        return bytes([compression_type]) + raw_nbt
    except Exception:
        return blob  # Decompression failed, store original


def recompress_chunk_from_storage(stored: bytes) -> bytes:
    """
    Recompress a chunk blob from uncompressed storage.
    
    Input: 1-byte compression type + raw NBT data (from decompress_chunk_for_storage)
    Output: Region file format (4-byte length + 1-byte compression + compressed data)
    """
    if len(stored) < 2:
        return stored
    
    # Check if this is already in region format (starts with length bytes)
    # Region format has 4-byte big-endian length, uncompressed has 1-byte compression type
    # If first 4 bytes look like a reasonable length (< 16MB), it's probably region format
    if len(stored) >= 5:
        potential_len = int.from_bytes(stored[:4], 'big')
        if 1 <= potential_len <= len(stored) - 4:
            # Probably already in region format
            return stored
    
    compression_type = stored[0]
    raw_nbt = stored[1:]
    
    try:
        if compression_type == 1:  # GZip
            compressed = gzip.compress(raw_nbt)
        elif compression_type == 2:  # Zlib
            compressed = zlib.compress(raw_nbt)
        elif compression_type == 3:  # Uncompressed
            compressed = raw_nbt
        elif compression_type == 4:  # LZ4
            try:
                import lz4.block
                compressed = lz4.block.compress(raw_nbt)
            except ImportError:
                compressed = zlib.compress(raw_nbt)
                compression_type = 2
        else:
            compressed = zlib.compress(raw_nbt)
            compression_type = 2
        
        total_len = len(compressed) + 1
        return total_len.to_bytes(4, 'big') + bytes([compression_type]) + compressed
    except Exception:
        return stored  # Failed, return as-is


class RegionStore:
    """Manages region path to ID mapping."""
    
    def __init__(self, conn: sqlite3.Connection, commit_batcher: CommitBatcher):
        self.conn = conn
        self.commit_batcher = commit_batcher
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
        for variant in store_key_variants(path):
            if variant in self._cache:
                return self._cache[variant]

        cursor = self.conn.execute(
            "INSERT INTO regions (path) VALUES (?)",
            (path,)
        )
        region_id = cursor.lastrowid
        self.commit_batcher.after_write(self.conn)
        
        self._cache[path] = region_id
        self._reverse_cache[region_id] = path
        return region_id
    
    def get_id(self, path: str) -> Optional[int]:
        """Get region_id for a path, or None if not exists."""
        for variant in store_key_variants(path):
            region_id = self._cache.get(variant)
            if region_id is not None:
                return region_id
        return None
    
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
    
    If store_uncompressed=True, chunks are stored with their internal
    compression removed, allowing the database to be compressed as a whole.
    """
    
    def __init__(self, conn: sqlite3.Connection, regions: RegionStore,
                 commit_batcher: CommitBatcher,
                 store_uncompressed: bool = False):
        self.conn = conn
        self.regions = regions
        self.commit_batcher = commit_batcher
        self.store_uncompressed = store_uncompressed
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
        _ensure_content_hash_column(self.conn, 'chunks')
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
            data: bytes, is_diff: bool = False, content_hash: Optional[bytes] = None,
            blob_hash: Optional[bytes] = None) -> None:
        """Store a chunk version.

        Recorded so any stored version can later be verified without the source world:
        content_hash is content_hash_bytes() of the chunk's uncompressed NBT (diff
        versions), blob_hash that of the compressed region-file bytes (full versions).
        """
        region_id = self.regions.get_or_create(region_path)
        
        # Optionally decompress for storage (diffs are not decompressed)
        store_data = data
        if self.store_uncompressed and not is_diff:
            store_data = decompress_chunk_for_storage(data)
            if content_hash is None:
                # Stored bytes differ from the region file's; verify the content instead.
                from .hashing import decompress_chunk_blob
                raw = decompress_chunk_blob(data)
                content_hash = content_hash_bytes(raw) if raw is not None else None
        
        self.conn.execute(
            """INSERT OR REPLACE INTO chunks 
               (region_id, cx, cz, version, is_diff, data, content_hash, blob_hash) 
               VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
            (region_id, cx, cz, version, 1 if is_diff else 0, store_data, content_hash, blob_hash)
        )
        self.commit_batcher.after_write(self.conn)

    def get_region_hashes(self, region_path: str) -> Dict[Tuple[int, int, int], Tuple[Optional[bytes], Optional[bytes]]]:
        """{(cx, cz, version): (content_hash, blob_hash)} for every hashed version in a region (one query)."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return {}
        rows = self.conn.execute(
            "SELECT cx, cz, version, content_hash, blob_hash FROM chunks "
            "WHERE region_id = ? AND (content_hash IS NOT NULL OR blob_hash IS NOT NULL)",
            (region_id,)
        )
        return {(cx, cz, version): (content_hash, blob_hash) for cx, cz, version, content_hash, blob_hash in rows}

    def get_content_hash(self, region_path: str, cx: int, cz: int, version: int) -> Optional[bytes]:
        """Recorded hash of a chunk version's uncompressed NBT (None for older stores)."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return None
        row = self.conn.execute(
            "SELECT content_hash FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?",
            (region_id, cx, cz, version)
        ).fetchone()
        return row[0] if row else None

    def get_hashes(self, region_path: str, cx: int, cz: int,
                   version: int) -> Tuple[Optional[bytes], Optional[bytes]]:
        """(content_hash, blob_hash) recorded for a chunk version (None where absent)."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return None, None
        row = self.conn.execute(
            "SELECT content_hash, blob_hash FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?",
            (region_id, cx, cz, version)
        ).fetchone()
        return (row[0], row[1]) if row else (None, None)

    def get_stored_bytes(self, region_path: str, cx: int, cz: int, version: int) -> Optional[bytes]:
        """A chunk version's data exactly as stored (no recompression)."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return None
        row = self.conn.execute(
            "SELECT data FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?",
            (region_id, cx, cz, version)
        ).fetchone()
        return bytes(row[0]) if row else None
    
    def get(self, region_path: str, cx: int, cz: int, version: int) -> Optional[bytes]:
        """Retrieve a specific chunk version."""
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return None
        
        cursor = self.conn.execute(
            "SELECT data, is_diff FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?",
            (region_id, cx, cz, version)
        )
        row = cursor.fetchone()
        if row is None:
            return None
        
        data, is_diff = row
        
        # Recompress if stored uncompressed (diffs are stored as-is)
        if self.store_uncompressed and not is_diff:
            return recompress_chunk_from_storage(data)
        return data
    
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

    def get_version_chain(self, region_path: str, cx: int, cz: int,
                          max_version: Optional[int] = None) -> List[Tuple[int, bool]]:
        """
        Return all stored versions for a chunk as (version, is_diff), ascending.

        Args:
            region_path: Region file path
            cx: Chunk x coordinate within region
            cz: Chunk z coordinate within region
            max_version: Optional upper bound (inclusive)
        """
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return []

        if max_version is None:
            cursor = self.conn.execute(
                """SELECT version, is_diff FROM chunks
                   WHERE region_id = ? AND cx = ? AND cz = ?
                   ORDER BY version ASC""",
                (region_id, cx, cz)
            )
        else:
            cursor = self.conn.execute(
                """SELECT version, is_diff FROM chunks
                   WHERE region_id = ? AND cx = ? AND cz = ? AND version <= ?
                   ORDER BY version ASC""",
                (region_id, cx, cz, max_version)
            )

        return [(ver, bool(is_diff)) for ver, is_diff in cursor.fetchall()]
    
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
    
    def __init__(self, conn: sqlite3.Connection, commit_batcher: CommitBatcher):
        self.conn = conn
        self.commit_batcher = commit_batcher
        self._ensure_table()
    
    def _ensure_table(self):
        self.conn.execute("""
            CREATE TABLE IF NOT EXISTS files (
                path TEXT NOT NULL,
                version INTEGER NOT NULL,
                is_diff INTEGER NOT NULL DEFAULT 0,
                data BLOB NOT NULL,
                PRIMARY KEY (path, version)
            )
        """)
        # Add is_diff column if upgrading from old schema
        try:
            self.conn.execute("ALTER TABLE files ADD COLUMN is_diff INTEGER NOT NULL DEFAULT 0")
        except sqlite3.OperationalError:
            pass  # Column already exists
        _ensure_content_hash_column(self.conn, 'files')
        # Store format 6: large files stored in parts (see large_files.py).
        try:
            self.conn.execute("ALTER TABLE files ADD COLUMN parts INTEGER NOT NULL DEFAULT 0")
        except sqlite3.OperationalError:
            pass  # Column already exists
        self.conn.execute("CREATE TABLE IF NOT EXISTS file_parts (key BLOB PRIMARY KEY, data BLOB NOT NULL)")
        # Store format 8: how a full version is kept, and the file's length (file_encoding.py).
        columns = {row[1] for row in self.conn.execute("PRAGMA table_info(files)")}
        if 'encoding' not in columns:
            self.conn.execute("ALTER TABLE files ADD COLUMN encoding INTEGER NOT NULL DEFAULT 0")
        if 'size' not in columns:
            self.conn.execute("ALTER TABLE files ADD COLUMN size INTEGER")
        if 'encoding' not in {row[1] for row in self.conn.execute("PRAGMA table_info(file_parts)")}:
            self.conn.execute("ALTER TABLE file_parts ADD COLUMN encoding INTEGER NOT NULL DEFAULT 0")
        self.conn.execute(
            "CREATE INDEX IF NOT EXISTS files_by_content ON files (content_hash) "
            f"WHERE is_diff = 0 AND parts = 0 AND encoding < 2 AND size >= {MIN_DEDUP_SIZE}")
        self.conn.commit()
    
    def has(self, path: str, version: int) -> bool:
        """Whether a file version is stored (and, for one stored as the same content as
        another version, that version too)."""
        for variant in store_key_variants(path):
            row = self.conn.execute(
                "SELECT encoding, data FROM files WHERE path = ? AND version = ?",
                (variant, version)
            ).fetchone()
            if row is not None:
                if row[0] != SAME_AS:
                    return True
                same_path, same_version = decode_same_as(row[1])
                return self.conn.execute(
                    "SELECT 1 FROM files WHERE path = ? AND version = ? AND is_diff = 0 AND parts = 0 AND encoding < 2",
                    (same_path, same_version)).fetchone() is not None
        return False
    
    def put(self, path: str, version: int, data: bytes, is_diff: bool = False,
            content_hash: Optional[bytes] = None, parts: bool = False,
            encoding: int = RAW, size: Optional[int] = None) -> None:
        """Store a file version. content_hash is content_hash_bytes() of the full file; with
        parts, data is the keys of parts stored with put_part (see large_files.py); encoding
        and size as in file_encoding.py."""
        target_path = None
        for variant in store_key_variants(path):
            cursor = self.conn.execute(
                "SELECT 1 FROM files WHERE path = ? LIMIT 1",
                (variant,)
            )
            if cursor.fetchone() is not None:
                target_path = variant
                break
        if target_path is None:
            target_path = path

        self.conn.execute(
            "INSERT OR REPLACE INTO files (path, version, is_diff, data, content_hash, parts, encoding, size) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (target_path, version, 1 if is_diff else 0, data, content_hash, 1 if parts else 0, encoding, size)
        )
        self.commit_batcher.after_write(self.conn)

    def put_full(self, path: str, version: int, data: bytes, content_hash: bytes) -> int:
        """Store a full version of a file: as a reference to a stored version with the same
        content (find_same_content), compressed, or as it is. Returns the bytes stored."""
        same = self.find_same_content(path, content_hash, data)
        if same is not None:
            stored, encoding = encode_same_as(*same), SAME_AS
        else:
            encoding, stored = encode_full(data)
        self.put(path, version, stored, content_hash=content_hash, encoding=encoding, size=len(data))
        return len(stored)

    def find_same_content(self, path: str, content_hash: bytes, data: bytes) -> Optional[Tuple[str, int]]:
        """A stored full version (path, version) with the same content as data, for files
        of MIN_DEDUP_SIZE or more. A version of the same path counts when its hash matches
        (as an unchanged file does); one of another path only if its bytes match too."""
        if len(data) < MIN_DEDUP_SIZE or content_hash is None:
            return None
        rows = self.conn.execute(
            "SELECT path, version FROM files WHERE content_hash = ? AND is_diff = 0 AND parts = 0 "
            f"AND encoding < 2 AND size >= {MIN_DEDUP_SIZE} AND size = ? ORDER BY version, path",
            (content_hash, len(data))).fetchall()
        for row_path, row_version in rows:
            if row_path == path:
                return row_path, row_version
        for row_path, row_version in rows:
            if self.get(row_path, row_version) == data:
                return row_path, row_version
        return None

    def get_size(self, path: str, version: int) -> Optional[int]:
        """The length of a file version (None for versions stored before format 8)."""
        for variant in store_key_variants(path):
            row = self.conn.execute(
                "SELECT size FROM files WHERE path = ? AND version = ?", (variant, version)).fetchone()
            if row:
                return row[0]
        return None

    def put_part(self, key: bytes, data: bytes, compress: bool = False) -> Optional[bool]:
        """Store a part of a large file under its key, unless a part with that key is stored
        (then None). With compress, it is kept compressed if that saves 10%; returns whether
        it was."""
        if self.conn.execute("SELECT 1 FROM file_parts WHERE key = ?", (key,)).fetchone() is not None:
            return None
        encoding, stored = compress_part(data) if compress else (RAW, data)
        self.conn.execute("INSERT INTO file_parts (key, data, encoding) VALUES (?, ?, ?)", (key, stored, encoding))
        self.commit_batcher.after_write(self.conn)
        return encoding == DEFLATE

    def has_part(self, key: bytes) -> bool:
        return self.conn.execute("SELECT 1 FROM file_parts WHERE key = ?", (key,)).fetchone() is not None

    def get_part(self, key: bytes) -> Optional[bytes]:
        """A part's bytes (a damaged compressed part raises ValueError)."""
        row = self.conn.execute("SELECT data, encoding FROM file_parts WHERE key = ?", (key,)).fetchone()
        if row is None:
            return None
        return inflate(row[0]) if row[1] == DEFLATE else row[0]

    def is_large_version(self, path: str, version: int) -> bool:
        """Whether a file version is a large file's (large_files.THRESHOLD bytes or more):
        stored in parts, or an append diff of such a version. Read those with
        snapshot_v2.iter_file_version."""
        from .large_files import THRESHOLD
        for variant in store_key_variants(path):
            row = self.conn.execute(
                "SELECT parts, size FROM files WHERE path = ? AND version = ?", (variant, version)).fetchone()
            if row:
                return bool(row[0]) or (row[1] is not None and row[1] >= THRESHOLD)
        return False

    def is_parts(self, path: str, version: int) -> bool:
        """Whether a file version is stored in parts (its data is the parts' keys)."""
        for variant in store_key_variants(path):
            row = self.conn.execute(
                "SELECT parts FROM files WHERE path = ? AND version = ?", (variant, version)).fetchone()
            if row:
                return bool(row[0])
        return False

    def get_content_hash(self, path: str, version: int) -> Optional[bytes]:
        """Recorded hash of a file version's full bytes (None for older stores)."""
        for variant in store_key_variants(path):
            row = self.conn.execute(
                "SELECT content_hash FROM files WHERE path = ? AND version = ?",
                (variant, version)
            ).fetchone()
            if row:
                return row[0]
        return None
    
    def get(self, path: str, version: int) -> Optional[bytes]:
        """A file version's stored data: a full version's bytes (decompressed, or those of
        the version it has the same content as), a diff, or a large file's part keys. None
        if it, or the version it refers to, is not stored."""
        for variant in store_key_variants(path):
            cursor = self.conn.execute(
                "SELECT data, encoding FROM files WHERE path = ? AND version = ?",
                (variant, version)
            )
            row = cursor.fetchone()
            if row:
                data, encoding = row
                if encoding == DEFLATE:
                    return inflate(data)
                if encoding == SAME_AS:
                    same_path, same_version = decode_same_as(data)
                    target = self.conn.execute(
                        "SELECT data, encoding FROM files WHERE path = ? AND version = ? AND is_diff = 0 AND parts = 0",
                        (same_path, same_version)).fetchone()
                    if target is None or target[1] == SAME_AS:
                        return None
                    return inflate(target[0]) if target[1] == DEFLATE else target[0]
                return data
        return None
    
    def is_diff(self, path: str, version: int) -> bool:
        """Check if a file version is stored as a diff."""
        for variant in store_key_variants(path):
            cursor = self.conn.execute(
                "SELECT is_diff FROM files WHERE path = ? AND version = ?",
                (variant, version)
            )
            row = cursor.fetchone()
            if row:
                return bool(row[0])
        return False
    
    def get_version_chain(self, path: str, max_version: Optional[int] = None) -> List[Tuple[int, bool]]:
        """Get all stored versions for a file in ascending order."""
        versions: Dict[int, bool] = {}
        for variant in store_key_variants(path):
            if max_version is None:
                cursor = self.conn.execute(
                    """SELECT version, is_diff FROM files
                       WHERE path = ?
                       ORDER BY version ASC""",
                    (variant,)
                )
            else:
                cursor = self.conn.execute(
                    """SELECT version, is_diff FROM files
                       WHERE path = ? AND version <= ?
                       ORDER BY version ASC""",
                    (variant, max_version)
                )
            for ver, is_diff in cursor.fetchall():
                versions[ver] = bool(is_diff)

        return sorted(versions.items())
    
    def copy_to(self, path: str, version: int, dest_path: Path) -> bool:
        """Copy a stored file to a destination path (a large one part by part)."""
        data = self.get(path, version)
        if data is not None and self.is_parts(path, version):
            from .large_files import iter_stored
            dest_path.parent.mkdir(parents=True, exist_ok=True)
            with open(dest_path, 'wb') as handle:
                for part in iter_stored(self, path, data):
                    handle.write(part)
            return True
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


class RegionTimestampStore:
    """Region-file timestamp tables (the 4 KiB table after the location table).

    A table is stored only when it changes; manifests reference the version holding it,
    so restores can reproduce each chunk's last-save timestamp.
    """

    def __init__(self, conn: sqlite3.Connection, regions: RegionStore, commit_batcher: CommitBatcher):
        self.conn = conn
        self.regions = regions
        self.commit_batcher = commit_batcher
        self.conn.execute("""
            CREATE TABLE IF NOT EXISTS region_timestamps (
                region_id INTEGER NOT NULL,
                version INTEGER NOT NULL,
                data BLOB NOT NULL,
                PRIMARY KEY (region_id, version)
            )
        """)
        self.conn.commit()

    def put(self, region_path: str, version: int, table: bytes) -> None:
        region_id = self.regions.get_or_create(region_path)
        self.conn.execute(
            "INSERT OR REPLACE INTO region_timestamps (region_id, version, data) VALUES (?, ?, ?)",
            (region_id, version, zlib.compress(table)),
        )
        self.commit_batcher.after_write(self.conn)

    def get(self, region_path: str, version: int) -> Optional[bytes]:
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return None
        row = self.conn.execute(
            "SELECT data FROM region_timestamps WHERE region_id = ? AND version = ?",
            (region_id, version),
        ).fetchone()
        return zlib.decompress(row[0]) if row else None


class ChunkVolatileStore:
    """Per-region rows of re-saved chunks' LastUpdate/InhabitedTime (store format 5; see
    volatile_fields). Rows are small and already compact, so they are stored as encoded."""

    def __init__(self, conn: sqlite3.Connection, regions: RegionStore, commit_batcher: CommitBatcher):
        self.conn = conn
        self.regions = regions
        self.commit_batcher = commit_batcher
        self.conn.execute("""
            CREATE TABLE IF NOT EXISTS chunk_volatile (
                region_id INTEGER NOT NULL,
                version INTEGER NOT NULL,
                data BLOB NOT NULL,
                PRIMARY KEY (region_id, version)
            )
        """)
        self.conn.commit()

    def put(self, region_path: str, version: int, row: bytes) -> None:
        region_id = self.regions.get_or_create(region_path)
        self.conn.execute(
            "INSERT OR REPLACE INTO chunk_volatile (region_id, version, data) VALUES (?, ?, ?)",
            (region_id, version, row),
        )
        self.commit_batcher.after_write(self.conn)

    def get(self, region_path: str, version: int) -> Optional[bytes]:
        region_id = self.regions.get_id(region_path)
        if region_id is None:
            return None
        row = self.conn.execute(
            "SELECT data FROM chunk_volatile WHERE region_id = ? AND version = ?",
            (region_id, version),
        ).fetchone()
        return row[0] if row else None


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
    
    def __init__(self, store_path: Path, store_uncompressed: bool = False):
        """
        Initialize a V2 backup store.
        
        Args:
            store_path: Directory for the backup store
            store_uncompressed: If True, store chunk data without internal compression.
                               This allows better compression when the database is
                               compressed as a whole (e.g., with zstd).
        """
        self.store_path = Path(store_path)
        self.store_path.mkdir(parents=True, exist_ok=True)
        self.store_uncompressed = store_uncompressed
        self.commit_batcher = CommitBatcher()
        
        db_path = self.store_path / self.DB_FILENAME
        is_new_db = not db_path.exists()
        self.conn = sqlite3.connect(str(db_path), check_same_thread=False)
        
        # Set auto_vacuum=INCREMENTAL for new databases (must be set before any tables created)
        # This enables efficient incremental_vacuum without full VACUUM overhead
        if is_new_db:
            # Most stored chunks are a few KiB; with small pages many straddle pages and
            # leave them part-empty. 64 KiB pages made a 5.5 GB world's store 15% smaller
            # than SQLite's default 4 KiB at the same speed (small stores pay ~0.75 MB once).
            self.conn.execute(f"PRAGMA page_size = {NEW_STORE_PAGE_SIZE}")
            self.conn.execute("PRAGMA auto_vacuum = INCREMENTAL")
        
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA synchronous=NORMAL")
        
        self.regions = RegionStore(self.conn, self.commit_batcher)
        self.chunks = ChunkStoreV2(
            self.conn,
            self.regions,
            self.commit_batcher,
            store_uncompressed=store_uncompressed,
        )
        self.files = FileStoreV2(self.conn, self.commit_batcher)
        self.region_timestamps = RegionTimestampStore(self.conn, self.regions, self.commit_batcher)
        self.chunk_volatile = ChunkVolatileStore(self.conn, self.regions, self.commit_batcher)
        self.format_version = self._ensure_format_version()
        
        self.snapshots_path = self.store_path / "snapshots"
        self.snapshots_path.mkdir(parents=True, exist_ok=True)
        self.snapshot_regions_path = self.snapshots_path / "regions"
        self.snapshot_payloads_path = self.snapshots_path / "payloads"
        self.snapshot_payloads_path.mkdir(parents=True, exist_ok=True)
        if self.snapshot_regions_path.exists():
            try:
                self.snapshot_regions_path.rmdir()
            except OSError:
                pass
    
    def _ensure_format_version(self) -> int:
        """Record the store format. Stores created before formats were tracked are 1."""
        self.conn.execute("CREATE TABLE IF NOT EXISTS store_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        row = self.conn.execute("SELECT value FROM store_meta WHERE key = 'format_version'").fetchone()
        if row is None:
            has_data = self.conn.execute("SELECT 1 FROM chunks LIMIT 1").fetchone() or \
                self.conn.execute("SELECT 1 FROM files LIMIT 1").fetchone()
            created = 1 if has_data else STORE_FORMAT_VERSION
            self.conn.execute("INSERT INTO store_meta (key, value) VALUES ('created_format_version', ?)", (str(created),))
            current = created
        else:
            current = int(row[0])
        if current > STORE_FORMAT_VERSION:
            raise StoreFormatError(
                f"The store was written by a newer version of dragonbackup (store format {current}; "
                f"this version supports up to {STORE_FORMAT_VERSION}). Update dragonbackup to use it.")
        if current < STORE_FORMAT_VERSION:
            # Older data stays readable; new versions are written in the current format.
            current = STORE_FORMAT_VERSION
        self.conn.execute("INSERT OR REPLACE INTO store_meta (key, value) VALUES ('format_version', ?)", (str(current),))
        self.conn.commit()
        return current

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

    def get_snapshot_payload_path(self, manifest_path: Path) -> Path:
        """Get the compressed payload sidecar path for a snapshot manifest."""
        return self.snapshot_payloads_path / f"{manifest_path.stem}.payload.json.gz"
    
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
    
    def flush_pending_writes(self):
        """Flush any batched SQLite writes to disk immediately."""
        self.commit_batcher.flush(self.conn)
    
    def close(self):
        """Close database connection."""
        self.flush_pending_writes()
        self.conn.close()
