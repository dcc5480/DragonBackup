package io.github.dcc5480.dragonbackup.core.store;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The backup store: {@code store.db} (SQLite) plus {@code snapshots/} manifests
 * (java-engine.md, "The store").
 *
 * <p>Tables: regions(region_id, path); chunks(region_id, cx, cz, version, is_diff, data,
 * content_hash, blob_hash, compression); files(path, version, is_diff, data, content_hash,
 * parts, encoding, size); file_parts(key, data, encoding) (see LargeFiles); jar_groups(id,
 * meta, hash, data) (see JarGroups); region_timestamps(region_id, version, data);
 * chunk_volatile(region_id, version, data) (see VolatileFields); store_meta(key, value).
 *
 * <p>Not thread-safe: use one instance per thread, or {@link #openReader()} for extra
 * read connections.
 */
public final class BackupStore implements AutoCloseable {
    public static final String DB_FILENAME = "store.db";
    /**
     * Store format history: 1 original; 2 byte-exact restores, verified diffs, content
     * hashes; 3 full chunk versions are identified by blob_hash (the hash of their
     * compressed bytes) instead of content_hash, so backups need not decompress them; diffs
     * are compressed with a built-in dictionary and name their base by version only; 4
     * diffs in the compact layout with dictionary 2 (see DiffCodec), snapshot payloads may
     * be deltas against an earlier full payload; 5 chunk_volatile; 6 large files stored in
     * parts (files.parts, file_parts; see LargeFiles); 7 a backslash in a key is part of a
     * name, not a separator (manifests say so with "keys_exact"; see normalizeKey); 8 full
     * file versions and large files' parts compressed, or shared with another stored
     * version, and append diffs for files that only grew (files.encoding, files.size,
     * file_parts.encoding; see FileEncoding and LargeFiles); 9 manifests hold no absolute
     * paths, which go with other private data into private/ (see PrivateData); 10 a
     * snapshot's private files may be in the private store (PrivateData.store), which it
     * names by "private_snapshot"; 11 symbolic links are kept as links, in a snapshot's
     * private data ("symlinks", see Manifests.SYMLINKS_KEY), not followed; 12 files and region
     * files keep their modification times, and files the attributes FileAttrs allows
     * (Manifests.MTIME_KEY, REGION_MTIME_KEY, ATTRS_KEY); 13 jars are stored by entries: a
     * recipe in files (FileEncoding.JAR, JarLayout), each entry once in jar_groups (JarGroups).
     */
    public static final int STORE_FORMAT_VERSION = 13;
    private static final int COMMIT_BATCH = 1000;
    private static final Pattern MANIFEST_NAME = Pattern.compile("(.+)_(\\d+)\\.json");

    public final Path root;
    public final Path snapshotsDir;
    public final Path payloadsDir;
    private Connection conn;
    private final boolean readOnly;
    /** Opened with openReadOnly: a read-only connection, nothing written. */
    private final boolean strictlyReadOnly;
    private final Map<String, Integer> regionIds = new HashMap<>();
    private final Map<Integer, String> regionPaths = new HashMap<>();
    private int pendingWrites;

    private PreparedStatement insertChunk;
    private PreparedStatement insertFile;
    private PreparedStatement insertPart;
    private PreparedStatement selectPartExists;
    private PreparedStatement selectFileIsDiff;
    private PreparedStatement selectPart;
    private PreparedStatement selectChunk;
    private PreparedStatement selectChunkType;
    private PreparedStatement selectFile;
    private PreparedStatement selectFileChain;
    private PreparedStatement selectFileHash;
    private PreparedStatement selectFileSize;
    private PreparedStatement selectSameContent;
    private PreparedStatement selectSameAsTarget;
    private PreparedStatement selectRegionIndex;
    private PreparedStatement selectChunkVersions;
    private PreparedStatement selectChunkChain;
    private PreparedStatement insertTimestamps;
    private PreparedStatement selectTimestamps;
    private PreparedStatement insertVolatile;
    private PreparedStatement selectVolatile;

    static {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("sqlite-jdbc is missing from the classpath", e);
        }
    }

    public static class StoreException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public StoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private BackupStore(Path root, boolean readOnly) throws IOException {
        this(root, readOnly, false);
    }

    /**
     * Commits are safe but not flushed one by one (synchronous NORMAL: a power cut keeps the
     * database whole, possibly without its last commits); {@link #durable} flushes them before
     * the files that rely on them are written. Flushes go through the drive's cache on macOS
     * (fullfsync: F_FULLFSYNC, which a plain fsync there is not).
     */
    private void durableCommits(Statement st) throws SQLException {
        st.execute("PRAGMA synchronous=" + usualSync);
        st.execute("PRAGMA fullfsync=ON");
        st.execute("PRAGMA checkpoint_fullfsync=ON");
    }

    /**
     * The journal: SQLite's write-ahead log, or on a network filesystem (SMB, NFS, sshfs) the
     * rollback journal, as the log needs memory shared through the disk that those cannot give
     * (Linux's SMB client answers "database is locked"; macOS's falls back to it by itself).
     * A rollback journal needs each commit flushed to survive a power cut (synchronous FULL).
     */
    private void journal(Statement st) throws SQLException {
        boolean network = FileOps.onNetworkFilesystem(root);
        usualSync = network ? "FULL" : "NORMAL";
        st.execute(network ? "PRAGMA journal_mode=DELETE" : "PRAGMA journal_mode=WAL");
        st.execute(SECURE_FAST);
        durableCommits(st);
    }

    /**
     * What SQLite moves between the pages it writes anyway is zeroed where it was. Otherwise
     * bits of a chunk or file stay in the gaps of pages in use, where an edit that erases it
     * (secureDelete) does not reach them unless the store is compacted.
     */
    private static final String SECURE_FAST = "PRAGMA secure_delete = FAST";

    /** synchronous between durable() calls: NORMAL, or FULL with the rollback journal (journal). */
    private String usualSync = "NORMAL";

    /**
     * Everything committed so far is on the disk for good, and on macOS also every file flushed
     * before (F_FULLFSYNC empties the drive's whole cache; Java 8's FileChannel.force there is a
     * plain fsync), before a snapshot's files that rely on it are written: after a power cut no
     * listed snapshot misses its data, and none the engine said it made is lost. A commit with
     * synchronous FULL flushes the write-ahead log, earlier commits with it; it counts
     * user_version up, as a commit that changes nothing writes nothing and is not flushed.
     */
    public void durable() {
        flush();
        if (readOnly) {
            return;
        }
        try (Statement st = conn.createStatement()) {
            int mark;
            try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                mark = rs.getInt(1);
            }
            conn.setAutoCommit(true);  // SQLite changes the setting only outside a transaction
            try {
                st.execute("PRAGMA synchronous=FULL");
                st.execute("PRAGMA user_version=" + ((mark + 1) & Integer.MAX_VALUE));
                st.execute("PRAGMA synchronous=" + usualSync);
            } finally {
                conn.setAutoCommit(false);
            }
        } catch (SQLException e) {
            throw new StoreException("Commit failed", e);
        }
    }

    private BackupStore(Path root, boolean readOnly, boolean strictlyReadOnly) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        this.readOnly = readOnly;
        this.strictlyReadOnly = strictlyReadOnly;
        this.snapshotsDir = this.root.resolve("snapshots");
        this.payloadsDir = snapshotsDir.resolve("payloads");
        Path db = this.root.resolve(DB_FILENAME);
        if (!readOnly) {
            Files.createDirectories(payloadsDir);
        }
        boolean isNew = !Files.exists(db);
        try {
            if (strictlyReadOnly) {
                if (isNew) {
                    throw new IOException("No store database at " + db);
                }
                // On read-only media SQLite cannot create the write-ahead log's shared memory
                // file: the database is read as it is. Elsewhere the connection could write but
                // is held to reading (query_only): a connection opened read-only creates the
                // log's files but cannot remove them as it closes (that takes a write lock), so
                // a store read last that way (a verification of a private section, which no writer
                // keeps open) was left with an empty store.db-wal and a store.db-shm.
                conn = openToRead(this.root, db);
                try (Statement st = conn.createStatement()) {
                    st.execute("PRAGMA busy_timeout=60000");
                }
                checkReadableFormat();
                shadowMissingSchema();
                loadRegions();
                try (Statement st = conn.createStatement()) {
                    st.execute("PRAGMA query_only=1");
                }
                conn.setAutoCommit(true);
                return;
            }
            conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString());
            try (Statement st = conn.createStatement()) {
                if (isNew && !readOnly) {
                    // Page size can only be chosen before the first table is created.
                    st.execute("PRAGMA page_size = " + (PrivateData.isPrivateStore(this.root) ? PRIVATE_PAGE_SIZE : newStorePageSize()));
                    st.execute("PRAGMA auto_vacuum = INCREMENTAL");
                }
                journal(st);
                st.execute("PRAGMA busy_timeout=60000");
            }
            if (!readOnly) {
                createSchema();
                if (isNew) {
                    // The new store's folders must survive a power cut along with what goes in them.
                    FileOps.force(payloadsDir);
                    FileOps.force(snapshotsDir);
                    FileOps.force(this.root);
                    FileOps.force(this.root.getParent());
                }
            }
            loadRegions();
            // Writers batch commits; readers use autocommit so they never pin an old snapshot.
            conn.setAutoCommit(readOnly);
        } catch (SQLException e) {
            String why = e.getMessage();
            if ((e.getErrorCode() & 0xff) == 5 && FileOps.onNetworkFilesystem(this.root)) {
                // SQLITE_BUSY at open, nobody else holding it: the share refuses SQLite's locks
                // (Linux's SMB client passes them to the server, whose locks do not behave as
                // SQLite needs; mounting with nobrl keeps them on this computer).
                why = "the network drive refuses the database's locks (" + why + "): keep the store on a local"
                        + " drive, or on Linux mount the SMB share with the nobrl option (locks kept on this computer"
                        + " only, so never use the store from two computers at once)";
            }
            throw new IOException("Cannot open store database " + db + ": " + why, e);
        }
    }

    /**
     * SQLite page size for new stores (system property dragonbackup.pageSize overrides it).
     * Most stored chunks are a few KiB; with small pages many straddle pages and leave
     * them part-empty. On a 5.5 GB world, 64 KiB pages made the store 15% smaller than
     * 4 KiB (SQLite's default) at the same speed; small stores pay about 0.75 MB once.
     * Existing stores keep the page size they were created with.
     */
    public static final int DEFAULT_PAGE_SIZE = 65536;
    /**
     * The private section's page size (see PrivateData.store): it holds files (logs, player
     * files), seldom chunks, and with 64 KiB pages its empty tables alone took 1.2 MB.
     */
    static final int PRIVATE_PAGE_SIZE = 4096;

    static int newStorePageSize() {
        int size = Integer.getInteger("dragonbackup.pageSize", DEFAULT_PAGE_SIZE);
        return Integer.bitCount(size) == 1 && size >= 512 && size <= 65536 ? size : DEFAULT_PAGE_SIZE;
    }

    /** Opens (creating if needed) a store for reading and writing. */
    public static BackupStore open(Path root) throws IOException {
        return new BackupStore(root, false);
    }

    /** An additional connection to the same store for reads from another thread. */
    public BackupStore openReader() throws IOException {
        return new BackupStore(root, true, strictlyReadOnly);
    }

    /**
     * Opens a store only to read it: nothing in it changes, not even an upgrade to the
     * current format (an older store is read as it is), and a store on read-only media opens.
     */
    public static BackupStore openReadOnly(Path root) throws IOException {
        return new BackupStore(root, true, true);
    }

    private static Connection openToRead(Path root, Path db) throws SQLException {
        if (Files.isWritable(root)) {
            return DriverManager.getConnection("jdbc:sqlite:" + fileUri(db));
        }
        java.util.Properties props = new java.util.Properties();
        props.setProperty("open_mode", "1");  // SQLITE_OPEN_READONLY
        Path wal = db.resolveSibling(DB_FILENAME + "-wal");
        boolean log;
        try {
            log = Files.exists(wal) && Files.size(wal) > 0;
        } catch (IOException e) {
            log = false;
        }
        if (log) {
            // Commits not in the database yet (a server on another account has it open, or was
            // killed): immutable would leave them out. Read with the log if its shared memory
            // file is there to read; if not, without it, saying so.
            Connection c = null;
            try {
                c = DriverManager.getConnection("jdbc:sqlite:" + fileUri(db), props);
                try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM store_meta")) {
                    rs.next();
                }
                return c;
            } catch (SQLException e) {
                if (c != null) {
                    c.close();
                }
                Log.warning("The store's newest changes may be missing from what is read: they are in " + wal
                        + ", which this account cannot use (" + e.getMessage() + ")");
            }
        }
        return DriverManager.getConnection("jdbc:sqlite:" + fileUri(db) + "?immutable=1", props);
    }

    /** A database's file: URI as SQLite reads it, a Windows share's server kept (file:////server/share/...). */
    static String fileUri(Path db) {
        java.net.URI uri = db.toUri();
        return "file:" + (uri.getRawAuthority() == null ? "" : "////" + uri.getRawAuthority()) + uri.getRawPath();
    }

    private void createSchema() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS regions (region_id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT UNIQUE NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS chunks (region_id INTEGER NOT NULL, cx INTEGER NOT NULL, cz INTEGER NOT NULL, "
                    + "version INTEGER NOT NULL, is_diff INTEGER NOT NULL DEFAULT 0, data BLOB NOT NULL, "
                    + "PRIMARY KEY (region_id, cx, cz, version))");
            ensureColumn(st, "chunks", "content_hash", "BLOB");
            ensureColumn(st, "chunks", "blob_hash", "BLOB");
            ensureColumn(st, "chunks", "compression", "INTEGER");
            st.execute("CREATE TABLE IF NOT EXISTS files (path TEXT NOT NULL, version INTEGER NOT NULL, "
                    + "is_diff INTEGER NOT NULL DEFAULT 0, data BLOB NOT NULL, PRIMARY KEY (path, version))");
            ensureColumn(st, "files", "is_diff", "INTEGER NOT NULL DEFAULT 0");
            ensureColumn(st, "files", "content_hash", "BLOB");
            ensureColumn(st, "files", "parts", "INTEGER NOT NULL DEFAULT 0");
            st.execute("CREATE TABLE IF NOT EXISTS file_parts (key BLOB PRIMARY KEY, data BLOB NOT NULL)");
            ensureColumn(st, "files", "encoding", "INTEGER NOT NULL DEFAULT 0");
            ensureColumn(st, "files", "size", "INTEGER");
            ensureColumn(st, "file_parts", "encoding", "INTEGER NOT NULL DEFAULT 0");
            // meta and hash first: reading them does not page through the data.
            st.execute("CREATE TABLE IF NOT EXISTS jar_groups (id INTEGER PRIMARY KEY, meta BLOB NOT NULL, hash INTEGER NOT NULL, data BLOB NOT NULL)");
            st.execute("CREATE INDEX IF NOT EXISTS files_by_content ON files (content_hash) "
                    + "WHERE is_diff = 0 AND parts = 0 AND encoding < 2 AND size >= " + FileEncoding.MIN_DEDUP_SIZE);
            st.execute("CREATE TABLE IF NOT EXISTS region_timestamps (region_id INTEGER NOT NULL, version INTEGER NOT NULL, "
                    + "data BLOB NOT NULL, PRIMARY KEY (region_id, version))");
            st.execute("CREATE TABLE IF NOT EXISTS chunk_volatile (region_id INTEGER NOT NULL, version INTEGER NOT NULL, "
                    + "data BLOB NOT NULL, PRIMARY KEY (region_id, version))");
            st.execute("CREATE TABLE IF NOT EXISTS store_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
            String current = null;
            try (ResultSet rs = st.executeQuery("SELECT value FROM store_meta WHERE key = 'format_version'")) {
                if (rs.next()) {
                    current = rs.getString(1);
                }
            }
            if (current != null && parseFormat(current) > STORE_FORMAT_VERSION) {
                throw new SQLException("The store was written by a newer version of Dragon Backup (store format "
                        + current + "; this version supports up to " + STORE_FORMAT_VERSION + "). Update Dragon Backup to use it.");
            }
            if (current == null) {
                boolean hasData;
                try (ResultSet rs = st.executeQuery("SELECT 1 FROM chunks LIMIT 1")) {
                    hasData = rs.next();
                }
                if (!hasData) {
                    try (ResultSet rs = st.executeQuery("SELECT 1 FROM files LIMIT 1")) {
                        hasData = rs.next();
                    }
                }
                if (hasData) {
                    throw new SQLException(tooOld(1));
                }
                st.execute("INSERT OR IGNORE INTO store_meta (key, value) VALUES ('created_format_version', '" + STORE_FORMAT_VERSION + "')");
            } else {
                checkCreatedFormat(st);
            }
            if (current == null || parseFormat(current) != STORE_FORMAT_VERSION) {  // as it is: written again for nothing
                st.execute("INSERT OR REPLACE INTO store_meta (key, value) VALUES ('format_version', '" + STORE_FORMAT_VERSION + "')");
            }
            if (!PrivateData.isPrivateStore(root)) {
                // A private section takes its store's (PrivateData.open).
                // Looked for first: writing it waits for whoever is writing to the store.
                boolean known;
                try (ResultSet rs = st.executeQuery("SELECT 1 FROM store_meta WHERE key = 'store_id'")) {
                    known = rs.next();
                }
                if (!known) {
                    st.execute("INSERT OR IGNORE INTO store_meta (key, value) VALUES ('store_id', '" + java.util.UUID.randomUUID() + "')");
                }
            }
        }
    }

    /** Refuses (read-only) a store written by a newer version, or created before format 9, as createSchema does. */
    private void checkReadableFormat() throws SQLException {
        try (Statement st = conn.createStatement()) {
            String current = null;
            try (ResultSet rs = st.executeQuery("SELECT value FROM store_meta WHERE key = 'format_version'")) {
                if (rs.next()) {
                    current = rs.getString(1);
                }
            } catch (SQLException e) {
                // no store_meta
            }
            if (current == null) {
                // No format: a store from before formats were recorded if it holds anything, else
                // one a command cut short had only begun to make (its tables are made one by one,
                // the format last), which is read as the empty store it is.
                if (holdsRows(st, "chunks") || holdsRows(st, "files")) {
                    throw new SQLException(tooOld(1));
                }
                return;
            }
            if (parseFormat(current) > STORE_FORMAT_VERSION) {
                throw new SQLException("The store was written by a newer version of Dragon Backup (store format " + current
                        + "; this version supports up to " + STORE_FORMAT_VERSION + "). Update Dragon Backup to use it.");
            }
            checkCreatedFormat(st);
        }
    }

    private static boolean holdsRows(Statement st, String table) {
        try (ResultSet rs = st.executeQuery("SELECT 1 FROM " + table + " LIMIT 1")) {
            return rs.next();
        } catch (SQLException e) {
            return false;  // no such table yet
        }
    }

    /** The oldest store format this version reads: stores created before it are refused. */
    public static final int OLDEST_FORMAT = 9;

    /** Refuses a store created before OLDEST_FORMAT (its rows and diffs are in layouts this version does not read). */
    private static void checkCreatedFormat(Statement st) throws SQLException {
        int created = 1;
        try (ResultSet rs = st.executeQuery("SELECT value FROM store_meta WHERE key = 'created_format_version'")) {
            if (rs.next()) {
                created = parseFormat(rs.getString(1));
            }
        }
        if (created < OLDEST_FORMAT) {
            throw new SQLException(tooOld(created));
        }
    }

    private static String tooOld(int created) {
        return "The store was created by an early pre-release of Dragon Backup (store format " + created + "), which this"
                + " version no longer reads (it reads stores created at format " + OLDEST_FORMAT + " or later). Restore what you"
                + " need from it with the version that made it, or rebuild it with tools/rebuild_store.py --source-cli.";
    }

    /**
     * For a store from an older format opened read-only: temporary tables and views (which
     * SQLite looks up before the store's own) stand in for the tables and columns added
     * since, so every query reads it as createSchema would have upgraded it, without
     * changing it.
     */
    private void shadowMissingSchema() throws SQLException {
        String[][] tables = {
            {"regions", "region_id INTEGER", null, "path TEXT", null},
            {"chunks", "region_id INTEGER", null, "cx INTEGER", null, "cz INTEGER", null, "version INTEGER", null,
                "is_diff INTEGER", "0", "data BLOB", null, "content_hash BLOB", "NULL", "blob_hash BLOB", "NULL", "compression INTEGER", "NULL"},
            {"files", "path TEXT", null, "version INTEGER", null, "is_diff INTEGER", "0", "data BLOB", null, "content_hash BLOB", "NULL",
                "parts INTEGER", "0", "encoding INTEGER", "0", "size INTEGER", "NULL"},
            {"file_parts", "key BLOB", null, "data BLOB", null, "encoding INTEGER", "0"},
            {"jar_groups", "id INTEGER", null, "meta BLOB", null, "hash INTEGER", null, "data BLOB", null},
            {"region_timestamps", "region_id INTEGER", null, "version INTEGER", null, "data BLOB", null},
            {"chunk_volatile", "region_id INTEGER", null, "version INTEGER", null, "data BLOB", null},
            {"store_meta", "key TEXT", null, "value TEXT", null},
        };
        try (Statement st = conn.createStatement()) {
            for (String[] t : tables) {
                java.util.Set<String> present = new java.util.HashSet<>();
                try (ResultSet rs = st.executeQuery("PRAGMA main.table_info(" + t[0] + ")")) {
                    while (rs.next()) {
                        present.add(rs.getString(2));
                    }
                }
                StringBuilder columns = new StringBuilder();
                StringBuilder select = new StringBuilder();
                boolean missing = false;
                for (int i = 1; i < t.length; i += 2) {
                    String name = t[i].substring(0, t[i].indexOf(' '));
                    columns.append(columns.length() > 0 ? ", " : "").append(t[i]);
                    boolean has = present.contains(name);
                    missing |= !has;
                    select.append(select.length() > 0 ? ", " : "").append(has ? name : (t[i + 1] != null ? t[i + 1] : "NULL") + " AS " + name);
                }
                if (present.isEmpty()) {
                    st.execute("CREATE TEMP TABLE " + t[0] + " (" + columns + ")");
                } else if (missing) {
                    st.execute("CREATE TEMP VIEW " + t[0] + " AS SELECT " + select + " FROM main." + t[0]);
                }
            }
        }
    }

    private static int parseFormat(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void ensureColumn(Statement st, String table, String column, String type) throws SQLException {
        boolean present = false;
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equals(rs.getString(2))) {
                    present = true;
                }
            }
        }
        if (!present) {
            st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
        }
    }

    /** Reads the region table afresh: what was known of it may be undone, or changed by another process. */
    private void reloadRegions() throws SQLException {
        synchronized (regionIds) {
            regionIds.clear();
            regionPaths.clear();
        }
        loadRegions();
    }

    private void loadRegions() throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT region_id, path FROM regions")) {
            while (rs.next()) {
                regionIds.put(rs.getString(2), rs.getInt(1));
                regionPaths.put(rs.getInt(1), rs.getString(2));
            }
        } catch (SQLException e) {
            if (!readOnly) {
                throw e;
            }
        }
    }

    /**
     * A store key from a path relative to a world or game folder: '/'-separated. A backslash
     * is a separator only on Windows; elsewhere it is part of a name (some mods write
     * folders such as "world\\Mod statistics\\" on Linux servers).
     */
    public static String normalizeKey(String path) {
        return File.separatorChar == '\\' ? path.replace('\\', '/') : path;
    }

    private int regionId(String key, boolean create) throws SQLException {
        Integer id = regionIds.get(key);
        if (id != null) {
            return id;
        }
        if (!create) {
            return -1;
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO regions (path) VALUES (?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, key);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                rs.next();
                id = rs.getInt(1);
            }
        }
        regionIds.put(key, id);
        regionPaths.put(id, key);
        afterWrite();
        return id;
    }

    private io.github.dcc5480.dragonbackup.core.util.SpaceGuard spaceGuard;

    /** From now on, every write checks that the guard's space is still free (SpaceGuard.LowSpace if not). */
    public void guardSpace(io.github.dcc5480.dragonbackup.core.util.SpaceGuard guard) {
        spaceGuard = guard;
    }

    /** A store_meta value, or null. */
    public String meta(String key) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM store_meta WHERE key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            return null;  // no store_meta yet: a store a command cut short, opened read-only
        }
    }

    /** Sets a store_meta value (null removes it), committed with the next flush. */
    public void setMeta(String key, String value) {
        try (PreparedStatement ps = conn.prepareStatement(value == null ? "DELETE FROM store_meta WHERE key = ?"
                : "INSERT OR REPLACE INTO store_meta (key, value) VALUES (?, ?)")) {
            ps.setString(1, key);
            if (value != null) {
                ps.setString(2, value);
            }
            ps.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Could not record " + key, e);
        }
    }

    /** A copy of the whole database at target (VACUUM INTO), for MirrorSync: nothing may be uncommitted. */
    void vacuumInto(Path target) throws SQLException {
        flush();
        forgetStatements();  // VACUUM refuses to run while a prepared statement is active
        boolean auto = conn.getAutoCommit();
        if (!auto) {
            conn.commit();
            conn.setAutoCommit(true);
        }
        try (Statement st = conn.createStatement()) {
            // query_only (a store opened only to read it) refuses VACUUM INTO, though it
            // writes only the copy: lifted for this statement alone.
            if (strictlyReadOnly) {
                st.execute("PRAGMA query_only=0");
            }
            try {
                st.execute(SECURE_FAST);  // the copy is written as this connection writes
                st.execute("VACUUM INTO '" + target.toString().replace("'", "''") + "'");
            } finally {
                if (strictlyReadOnly) {
                    st.execute("PRAGMA query_only=1");
                }
            }
        } finally {
            if (!auto) {
                conn.setAutoCommit(false);
            }
        }
    }

    /** Package-private: the store's connection, for MirrorSync. */
    Connection connection() {
        return conn;
    }

    /** A row was written through connection(). */
    void wroteRow() throws SQLException {
        afterWrite();
    }

    private boolean changeMarked;

    /**
     * Records a new MirrorSync.CHANGE_KEY before the first row a transaction deletes or changes
     * in place, in that transaction: a mirror then compares every row at its next sync instead
     * of copying only the rows added since. One for each transaction, as a sync may read the
     * store between two of them.
     */
    private void markChanged() {
        if (changeMarked || readOnly) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT OR REPLACE INTO store_meta (key, value) VALUES (?, ?)")) {
            ps.setString(1, MirrorSync.CHANGE_KEY);
            ps.setString(2, java.util.UUID.randomUUID().toString());
            ps.executeUpdate();
            pendingWrites++;  // not afterWrite: committed with the change it goes before
        } catch (SQLException e) {
            throw new StoreException("Could not record a change", e);
        }
        if (meta(MirrorSync.OF_KEY) != null) {
            // A mirror edited itself: the next sync compares it whole (MirrorSync), making it
            // the store's again, as the rows it last synced up to no longer say what it holds.
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM store_meta WHERE key = ?")) {
                ps.setString(1, MirrorSync.STATE_KEY);
                ps.executeUpdate();
                pendingWrites++;
            } catch (SQLException e) {
                throw new StoreException("Could not record a change", e);
            }
        }
        changeMarked = true;
    }

    private void afterWrite() throws SQLException {
        if (spaceGuard != null) {
            spaceGuard.check();
        }
        if (++pendingWrites >= COMMIT_BATCH && !holdCommits) {
            conn.commit();
            pendingWrites = 0;
            changeMarked = false;
        }
    }

    public void flush() {
        try {
            if (pendingWrites > 0) {
                conn.commit();
                pendingWrites = 0;
                changeMarked = false;
            }
        } catch (SQLException e) {
            if (String.valueOf(e.getMessage()).contains("no transaction is active")) {
                // SQLite rolled the writes back itself when one failed (a full disk): nothing to commit.
                pendingWrites = 0;
                changeMarked = false;
                return;
            }
            throw new StoreException("Commit failed", e);
        }
    }

    @Override
    public void close() {
        try {
            if (!readOnly) {
                flush();
            }
            conn.close();
        } catch (SQLException e) {
            throw new StoreException("Close failed", e);
        }
    }

    // ------------------------------------------------------------------------------
    // Chunks
    // ------------------------------------------------------------------------------

    /**
     * One stored version of a chunk or file. For chunks, {@code contentHash} is the hash of
     * the uncompressed NBT (diff versions) and {@code blobHash} the hash of the compressed
     * region-file bytes (full versions); either may be null.
     */
    public static final class Row {
        public final byte[] data;
        public final boolean isDiff;
        public final byte[] contentHash;
        public final byte[] blobHash;
        /** A file stored in parts: data holds the parts' keys (see LargeFiles). */
        public final boolean parts;
        /** A chunk diff's compression type (see putChunk), or null. */
        public Integer compression;
        /** A large jar stored by entries: parts is set, and data is its recipe, not parts' keys. */
        public boolean jar;

        Row(byte[] data, boolean isDiff, byte[] contentHash, byte[] blobHash) {
            this(data, isDiff, contentHash, blobHash, false);
        }

        Row(byte[] data, boolean isDiff, byte[] contentHash, byte[] blobHash, boolean parts) {
            this.data = data;
            this.isDiff = isDiff;
            this.contentHash = contentHash;
            this.blobHash = blobHash;
            this.parts = parts;
        }
    }

    /** Version metadata of a stored chunk or file version (hashes as in {@link Row}). */
    public static final class VersionInfo {
        public final int version;
        public final boolean isDiff;
        public final byte[] contentHash;
        public final byte[] blobHash;
        /** A chunk diff's compression type (see putChunk), or null. */
        public Integer compression;

        VersionInfo(int version, boolean isDiff, byte[] contentHash, byte[] blobHash) {
            this.version = version;
            this.isDiff = isDiff;
            this.contentHash = contentHash;
            this.blobHash = blobHash;
        }
    }

    public void putChunk(String region, int cx, int cz, int version, byte[] data, boolean isDiff, byte[] contentHash, byte[] blobHash) {
        putChunk(region, cx, cz, version, data, isDiff, contentHash, blobHash, null);
    }

    /**
     * compression: for a diff, the compression type a restore writes the chunk with (store
     * format 9); null for a full version, whose blob holds it. A diff without one takes its
     * full version's type.
     */
    public void putChunk(String region, int cx, int cz, int version, byte[] data, boolean isDiff, byte[] contentHash, byte[] blobHash,
                         Integer compression) {
        try {
            int id = regionId(region, true);
            if (insertChunk == null) {
                insertChunk = conn.prepareStatement("INSERT OR REPLACE INTO chunks (region_id, cx, cz, version, is_diff, data, content_hash, "
                        + "blob_hash, compression) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)");
            }
            insertChunk.setInt(1, id);
            insertChunk.setInt(2, cx);
            insertChunk.setInt(3, cz);
            insertChunk.setInt(4, version);
            insertChunk.setInt(5, isDiff ? 1 : 0);
            insertChunk.setBytes(6, data);
            insertChunk.setBytes(7, contentHash);
            insertChunk.setBytes(8, blobHash);
            if (compression == null) {
                insertChunk.setNull(9, java.sql.Types.INTEGER);
            } else {
                insertChunk.setInt(9, compression);
            }
            insertChunk.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot store chunk " + region + ":" + cx + "," + cz, e);
        }
    }

    public Row getChunk(String region, int cx, int cz, int version) {
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return null;
            }
            if (selectChunk == null) {
                selectChunk = conn.prepareStatement("SELECT data, is_diff, content_hash, blob_hash, compression FROM chunks "
                        + "WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?");
            }
            selectChunk.setInt(1, id);
            selectChunk.setInt(2, cx);
            selectChunk.setInt(3, cz);
            selectChunk.setInt(4, version);
            try (ResultSet rs = selectChunk.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Row row = new Row(rs.getBytes(1), rs.getInt(2) != 0, rs.getBytes(3), rs.getBytes(4));
                int compression = rs.getInt(5);
                row.compression = rs.wasNull() ? null : compression;
                return row;
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot read chunk " + region + ":" + cx + "," + cz, e);
        }
    }

    /** The compression type (byte 4) of a stored full chunk version, or -1 if none is stored. */
    public int chunkType(String region, int cx, int cz, int version) {
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return -1;
            }
            if (selectChunkType == null) {
                selectChunkType = conn.prepareStatement("SELECT substr(data, 5, 1) FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? "
                        + "AND version = ? AND is_diff = 0");
            }
            selectChunkType.setInt(1, id);
            selectChunkType.setInt(2, cx);
            selectChunkType.setInt(3, cz);
            selectChunkType.setInt(4, version);
            try (ResultSet rs = selectChunkType.executeQuery()) {
                byte[] b = rs.next() ? rs.getBytes(1) : null;
                return b != null && b.length == 1 ? b[0] & 0x7F : -1;
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot read chunk " + region + ":" + cx + "," + cz, e);
        }
    }

    /**
     * All stored versions of every chunk in a region, ascending by version:
     * {(cx << 5 | cz): [versions...]}. One query per region.
     */
    public Map<Integer, List<VersionInfo>> regionIndex(String region) {
        Map<Integer, List<VersionInfo>> out = new HashMap<>();
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return out;
            }
            if (selectRegionIndex == null) {
                selectRegionIndex = conn.prepareStatement("SELECT cx, cz, version, is_diff, content_hash, blob_hash, compression FROM chunks "
                        + "WHERE region_id = ? ORDER BY version");
            }
            selectRegionIndex.setInt(1, id);
            try (ResultSet rs = selectRegionIndex.executeQuery()) {
                while (rs.next()) {
                    int key = (rs.getInt(1) << 5) | rs.getInt(2);
                    VersionInfo info = new VersionInfo(rs.getInt(3), rs.getInt(4) != 0, rs.getBytes(5), rs.getBytes(6));
                    int compression = rs.getInt(7);
                    info.compression = rs.wasNull() ? null : compression;
                    out.computeIfAbsent(key, k -> new ArrayList<>()).add(info);
                }
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot read region index " + region, e);
        }
    }

    /** One stored version of a chunk, or null. */
    public VersionInfo chunkInfo(String region, int cx, int cz, int version) {
        List<VersionInfo> found = chunkVersions(region, cx, cz, version, version);
        return found.isEmpty() ? null : found.get(0);
    }

    /** Every stored version of a chunk, ascending. */
    public List<VersionInfo> chunkVersions(String region, int cx, int cz) {
        return chunkVersions(region, cx, cz, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private List<VersionInfo> chunkVersions(String region, int cx, int cz, int from, int to) {
        List<VersionInfo> out = new ArrayList<>();
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return out;
            }
            if (selectChunkVersions == null) {
                selectChunkVersions = conn.prepareStatement("SELECT version, is_diff, content_hash, blob_hash, compression FROM chunks "
                        + "WHERE region_id = ? AND cx = ? AND cz = ? AND version BETWEEN ? AND ? ORDER BY version");
            }
            selectChunkVersions.setInt(1, id);
            selectChunkVersions.setInt(2, cx);
            selectChunkVersions.setInt(3, cz);
            selectChunkVersions.setInt(4, from);
            selectChunkVersions.setInt(5, to);
            try (ResultSet rs = selectChunkVersions.executeQuery()) {
                while (rs.next()) {
                    VersionInfo info = new VersionInfo(rs.getInt(1), rs.getInt(2) != 0, rs.getBytes(3), rs.getBytes(4));
                    int compression = rs.getInt(5);
                    info.compression = rs.wasNull() ? null : compression;
                    out.add(info);
                }
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot read chunk versions " + region, e);
        }
    }

    /**
     * A chunk's versions up to one (inclusive) from its last full version on, ascending, without
     * their hashes: what a new diff's base is chosen from (Chains.jumpBase). Read newest first
     * and no further back, so it takes no longer however many versions came before.
     */
    public List<VersionInfo> chunkVersionsSinceFull(String region, int cx, int cz, int upTo) {
        List<VersionInfo> out = new ArrayList<>();
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return out;
            }
            if (selectChunkChain == null) {
                selectChunkChain = conn.prepareStatement("SELECT version, is_diff FROM chunks "
                        + "WHERE region_id = ? AND cx = ? AND cz = ? AND version <= ? ORDER BY version DESC");
            }
            selectChunkChain.setInt(1, id);
            selectChunkChain.setInt(2, cx);
            selectChunkChain.setInt(3, cz);
            selectChunkChain.setInt(4, upTo);
            try (ResultSet rs = selectChunkChain.executeQuery()) {
                boolean full = false;
                while (!full && rs.next()) {
                    full = rs.getInt(2) == 0;
                    out.add(new VersionInfo(rs.getInt(1), !full, null, null));
                }
            }
            Collections.reverse(out);
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot read chunk versions " + region, e);
        }
    }

    /** The version of a chunk stored before this one, or null. */
    public Integer previousChunkVersion(String region, int cx, int cz, int version) {
        List<VersionInfo> before = chunkVersionsSinceFull(region, cx, cz, version - 1);
        return before.isEmpty() ? null : before.get(before.size() - 1).version;
    }

    /** Every region the store has chunks of. */
    public List<String> regionPathList() {
        synchronized (regionIds) {
            List<String> out = new ArrayList<>(regionIds.keySet());
            Collections.sort(out);
            return out;
        }
    }

    // ------------------------------------------------------------------------------
    // Store editing (edit.StoreEditor)
    // ------------------------------------------------------------------------------

    public static final String WRITE_LOCK = "write.lock";

    private boolean holdCommits;

    /**
     * While held, writes are not committed in batches: what follows until the hold ends
     * (which commits) is one transaction, all of it or none if interrupted.
     */
    public void holdCommits(boolean hold) {
        holdCommits = hold;
        if (!hold) {
            flush();
        }
    }

    /**
     * Ends a hold without committing: everything written since it began is undone (an edit
     * that failed part way through what must be done whole). Regions it named anew are
     * forgotten too.
     */
    public void abandonHeld() {
        if (!holdCommits) {
            return;
        }
        holdCommits = false;
        try {
            conn.rollback();
            pendingWrites = 0;
            changeMarked = false;
            reloadRegions();
        } catch (SQLException e) {
            throw new StoreException("Cannot undo what was written", e);
        }
    }

    /**
     * The store's identity, a random UUID set when it is made or first written to by a
     * version that records one; a private section has its store's (PrivateData.open). Null if
     * none (a store last written by an older version, or a private section not yet opened by it).
     */
    public String storeId() {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT value FROM store_meta WHERE key = 'store_id'")) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            return null;  // no store_meta yet: a store a command cut short, opened read-only
        }
    }

    /** Records the store's identity (a private section's: its store's). */
    public void setStoreId(String id) {
        try (PreparedStatement ps = conn.prepareStatement("INSERT OR REPLACE INTO store_meta (key, value) VALUES ('store_id', ?)")) {
            ps.setString(1, id);
            ps.executeUpdate();
            afterWrite();
            flush();
        } catch (SQLException e) {
            throw new StoreException("Cannot record the store's identity", e);
        }
    }

    /** Every stored file's key (as stored), sorted. */
    public List<String> filePathList() {
        List<String> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT DISTINCT path FROM files ORDER BY path")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot list stored files", e);
        }
    }

    /** A file's stored versions (key exactly as stored): {version, is a diff, encoding, in parts}, by version. */
    public List<int[]> fileRows(String storedKey) {
        List<int[]> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT version, is_diff, encoding, parts FROM files WHERE path = ? ORDER BY version")) {
            ps.setString(1, storedKey);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)});
                }
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot read file " + storedKey, e);
        }
    }

    /**
     * Keeps snapshot numbers from being used again: the next snapshot is numbered at least
     * version (after the latest snapshots were deleted).
     */
    public void reserveVersionsBelow(int version) {
        try (PreparedStatement ps = conn.prepareStatement("INSERT OR REPLACE INTO store_meta (key, value) VALUES ('next_version', ?)")) {
            ps.setString(1, String.valueOf(Math.max(version, storedNextVersion())));
            ps.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot record the next snapshot number", e);
        }
    }

    private int storedNextVersion() {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT value FROM store_meta WHERE key = 'next_version'")) {
            return rs.next() ? parseFormat(rs.getString(1)) : 0;
        } catch (SQLException e) {
            return 0;
        }
    }

    /**
     * The store's write lock (write.lock in its folder), held until closed: by a backup while
     * it writes, and by store editing while it changes or deletes what backups build on. With
     * wait it blocks until the lock is free; without, it returns null if the lock is held.
     */
    public java.io.Closeable writeLock(boolean wait) throws IOException {
        java.io.Closeable lock = writeLock(root, wait);
        if (lock != null && !readOnly) {
            try {
                openAfresh();
            } catch (IOException | RuntimeException e) {
                lock.close();
                throw e;
            }
        }
        return lock;
    }

    /**
     * Opens the database again, its write lock just taken: whoever held it since this store was
     * opened may have put a compacted database in its place (what this connection wrote would
     * go to the file deleted), and added or removed regions.
     */
    private void openAfresh() throws IOException {
        flush();
        forgetStatements();
        Path db = root.resolve(DB_FILENAME);
        try {
            conn.close();
            if (!Files.exists(db)) {
                throw new IOException("The store's database is gone: " + db);
            }
            reopen(db);
            if (erasing) {
                secureDelete();
            }
            reloadRegions();
        } catch (SQLException e) {
            throw new IOException("Cannot open store database " + db + ": " + e.getMessage(), e);
        }
    }

    /** secureDelete was called: again for a connection opened anew. */
    private boolean erasing;

    /** The write lock of the store in root, taken without opening its database (as recovery does). */
    public static java.io.Closeable writeLock(Path root, boolean wait) throws IOException {
        java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(root.resolve(WRITE_LOCK),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
        try {
            while (true) {
                java.nio.channels.FileLock lock;
                try {
                    lock = wait ? ch.lock() : ch.tryLock();
                } catch (IOException e) {
                    ch.close();
                    return sqliteLock(root, wait, e);
                } catch (java.nio.channels.OverlappingFileLockException e) {
                    lock = null;  // held in this JVM (the mod's backup and an edit)
                    if (wait) {
                        try {
                            Thread.sleep(200);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted waiting for the store's write lock", ie);
                        }
                        continue;
                    }
                }
                if (lock == null) {
                    ch.close();
                    return null;
                }
                java.nio.channels.FileLock held = lock;
                return () -> {
                    try {
                        held.release();
                    } finally {
                        ch.close();
                    }
                };
            }
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
    }

    /**
     * The write lock where the filesystem refuses Java's byte-range locks (macOS's SMB client
     * does: "Operation not supported"): SQLite's lock on the same empty file, which uses what
     * the filesystem has (flock on macOS's SMB). Refused too, the first error is thrown.
     */
    private static java.io.Closeable sqliteLock(Path root, boolean wait, IOException refused) throws IOException {
        Connection c = null;
        try {
            c = DriverManager.getConnection("jdbc:sqlite:" + root.resolve(WRITE_LOCK));
            try (Statement st = c.createStatement()) {
                st.execute("PRAGMA busy_timeout=0");
                while (true) {
                    try {
                        st.execute("BEGIN EXCLUSIVE");
                        break;
                    } catch (SQLException e) {
                        if ((e.getErrorCode() & 0xff) != 5) {  // not SQLITE_BUSY
                            throw e;
                        }
                        if (!wait) {
                            c.close();
                            return null;
                        }
                        Thread.sleep(200);
                    }
                }
            }
        } catch (SQLException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            try {
                if (c != null) {
                    c.close();
                }
            } catch (SQLException ignored) {
                // closing after a failure
            }
            IOException failed = new IOException("The store's folder does not support file locks (" + refused.getMessage()
                    + "): keep the store on a local drive", refused);
            failed.addSuppressed(e);
            throw failed;
        }
        Connection held = c;
        return () -> {
            try {
                held.close();  // rolls back the empty transaction, releasing the lock
            } catch (SQLException e) {
                throw new IOException("Cannot release the store's write lock", e);
            }
        };
    }

    /** Overwrites what is deleted from now on with zeros (SQLite secure_delete). */
    public void secureDelete() {
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA secure_delete = ON");
            erasing = true;
        } catch (SQLException e) {
            throw new StoreException("Cannot turn on secure_delete", e);
        }
    }

    public void deleteChunk(String region, int cx, int cz, int version) {
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return;
            }
            markChanged();
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?")) {
                ps.setInt(1, id);
                ps.setInt(2, cx);
                ps.setInt(3, cz);
                ps.setInt(4, version);
                ps.executeUpdate();
            }
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot delete chunk " + region + ":" + cx + "," + cz, e);
        }
    }

    /** The key a file version is stored under (the key itself), or null if there is no such version. */
    public String storedFileKey(String path, int version) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM files WHERE path = ? AND version = ?")) {
            ps.setString(1, path);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return path;
                }
            }
            return null;
        } catch (SQLException e) {
            throw new StoreException("Cannot read file " + path, e);
        }
    }

    /** The parts' keys of a large file's version stored in parts (key exactly as stored), else null. */
    public byte[] partKeysOf(String storedKey, int version) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT data FROM files WHERE path = ? AND version = ? AND parts = 1")) {
            ps.setString(1, storedKey);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getBytes(1) : null;
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot read file " + storedKey, e);
        }
    }

    /** A file row as stored (key exactly as stored): {data, encoding, is a diff, in parts}, or null. */
    public Object[] rawFileRow(String storedKey, int version) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT data, encoding, is_diff, parts FROM files WHERE path = ? AND version = ?")) {
            ps.setString(1, storedKey);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Object[]{rs.getBytes(1), rs.getInt(2), rs.getInt(3) != 0, rs.getInt(4) != 0} : null;
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot read file " + storedKey, e);
        }
    }

    /**
     * Writes a damaged full chunk version's bytes again, as they were stored (the caller has
     * compared their hash with the recorded one). Not a change of the store: its mirrors have
     * these bytes.
     */
    public void repairChunk(String region, int cx, int cz, int version, byte[] data) {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE chunks SET data = ? WHERE region_id = ? AND cx = ? AND cz = ? AND version = ? "
                + "AND is_diff = 0")) {
            ps.setBytes(1, data);
            ps.setInt(2, regionId(region, false));
            ps.setInt(3, cx);
            ps.setInt(4, cz);
            ps.setInt(5, version);
            ps.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot repair chunk " + region + ":" + cx + "," + cz, e);
        }
    }

    /** As repairChunk, for a full file version that is not a jar stored by entries, a large file or a reference to another: false if it is. */
    public boolean repairFile(String path, int version, FileEncoding.Encoded data) {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE files SET data = ?, encoding = ? WHERE path = ? AND version = ? "
                + "AND is_diff = 0 AND parts = 0 AND encoding < " + FileEncoding.SAME_AS)) {
            ps.setBytes(1, data.data);
            ps.setInt(2, data.encoding);
            ps.setString(3, path);
            ps.setInt(4, version);
            boolean repaired = ps.executeUpdate() > 0;
            afterWrite();
            return repaired;
        } catch (SQLException e) {
            throw new StoreException("Cannot repair file " + path, e);
        }
    }

    /**
     * Makes a damaged full file version as one stored after it, if that has the same content (its
     * recorded hash): a jar stored by entries, a large file's list of parts, a reference to another.
     */
    public boolean repairFileFrom(String path, int version, int sound) {
        String same = " WHERE path = ? AND version = ? AND is_diff = 0";
        try (PreparedStatement check = conn.prepareStatement("SELECT 1 FROM files" + same
                + " AND content_hash = (SELECT content_hash FROM files" + same + ")");
             PreparedStatement ps = conn.prepareStatement("UPDATE files SET (data, encoding, parts, size) = "
                     + "(SELECT data, encoding, parts, size FROM files WHERE path = ? AND version = ?)" + same)) {
            check.setString(1, path);
            check.setInt(2, version);
            check.setString(3, path);
            check.setInt(4, sound);
            try (ResultSet rs = check.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
            }
            markChanged();  // other bytes than before, perhaps: the mirrors compare every row
            ps.setString(1, path);
            ps.setInt(2, sound);
            ps.setString(3, path);
            ps.setInt(4, version);
            ps.executeUpdate();
            afterWrite();
            return true;
        } catch (SQLException e) {
            throw new StoreException("Cannot repair file " + path, e);
        }
    }

    /** With it, putPart checks a part it finds stored already, and writes it again if it is damaged. */
    public void repairParts(boolean on) {
        repairParts = on;
    }

    private boolean repairParts;

    /** Replaces a stored row's data as it is (a SAME_AS reference or a diff naming a renamed file). */
    public void setRawFileData(String storedKey, int version, byte[] data) {
        markChanged();
        try (PreparedStatement ps = conn.prepareStatement("UPDATE files SET data = ? WHERE path = ? AND version = ?")) {
            ps.setBytes(1, data);
            ps.setString(2, storedKey);
            ps.setInt(3, version);
            ps.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot update file " + storedKey, e);
        }
    }

    /** Renames every stored version of a file (key exactly as stored). */
    public void renameFile(String storedKey, String newKey) {
        markChanged();
        try (PreparedStatement ps = conn.prepareStatement("UPDATE files SET path = ? WHERE path = ?")) {
            ps.setString(1, newKey);
            ps.setString(2, storedKey);
            ps.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot rename file " + storedKey, e);
        }
    }

    /** Deletes a file version under its key exactly as stored (see storedFileKey). */
    public void deleteFile(String storedKey, int version) {
        markChanged();
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM files WHERE path = ? AND version = ?")) {
            ps.setString(1, storedKey);
            ps.setInt(2, version);
            ps.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot delete file " + storedKey, e);
        }
    }

    /** The versions stored for a region in table region_timestamps or chunk_volatile. */
    public List<Integer> regionRowVersions(String region, String table) {
        List<Integer> out = new ArrayList<>();
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return out;
            }
            try (PreparedStatement ps = conn.prepareStatement("SELECT version FROM " + regionTable(table) + " WHERE region_id = ? ORDER BY version")) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getInt(1));
                    }
                }
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot read " + table + " of " + region, e);
        }
    }

    public void deleteRegionRow(String region, String table, int version) {
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return;
            }
            markChanged();
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + regionTable(table) + " WHERE region_id = ? AND version = ?")) {
                ps.setInt(1, id);
                ps.setInt(2, version);
                ps.executeUpdate();
            }
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot delete " + table + " of " + region, e);
        }
    }

    private static String regionTable(String table) {
        if (!table.equals("region_timestamps") && !table.equals("chunk_volatile")) {
            throw new IllegalArgumentException(table);
        }
        return table;
    }

    /**
     * Copies every stored version of a file (with the large-file parts its versions name) or
     * of a region file (its chunks, timestamp tables and re-saved values) from another store,
     * as stored: same versions, same bytes (the other section of the same store, whose versions
     * are numbered by the same snapshots). A row this store has already must hold the same
     * data (one copied by an interrupted move), else nothing more is copied. One transaction.
     * Returns the rows copied.
     */
    public long copyRowsFrom(BackupStore source, String key, boolean region) throws IOException {
        long copied = 0;
        flush();
        holdCommits(true);
        try {
            if (region) {
                int from = source.regionId(key, false);
                if (from >= 0) {
                    int to = regionId(key, true);
                    copied += copyRows(source, "chunks", "region_id", from, to,
                            new String[]{"cx", "cz", "version"}, new String[]{"is_diff", "data", "content_hash", "blob_hash", "compression"});
                    for (String table : new String[]{"region_timestamps", "chunk_volatile"}) {
                        copied += copyRows(source, table, "region_id", from, to, new String[]{"version"}, new String[]{"data"});
                    }
                }
            } else {
                copied += copyRows(source, "files", "path", key, key, new String[]{"version"},
                        new String[]{"is_diff", "data", "content_hash", "parts", "encoding", "size"});
                try (PreparedStatement ps = source.conn.prepareStatement("SELECT data FROM files WHERE path = ? AND parts = 1")) {
                    ps.setString(1, key);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            byte[] keys = rs.getBytes(1);
                            for (int i = 0; i + 16 <= keys.length; i += 16) {
                                byte[] part = Arrays.copyOfRange(keys, i, i + 16);
                                copied += copyRows(source, "file_parts", "key", part, part, new String[0], new String[]{"data", "encoding"});
                            }
                        }
                    }
                }
            }
            holdCommits(false);
            return copied;
        } catch (SQLException e) {
            throw new IOException("Cannot copy " + key + " from " + source.root + ": " + e.getMessage(), e);
        } finally {
            if (holdCommits) {
                holdCommits = false;
                try {
                    conn.rollback();
                    pendingWrites = 0;
                    changeMarked = false;
                    reloadRegions();
                } catch (SQLException ignored) {
                    // the connection reports the original failure
                }
            }
        }
    }

    /** copyRowsFrom's rows of one table: those whose owner column is from there, as to here. */
    private long copyRows(BackupStore source, String table, String owner, Object from, Object to, String[] keyColumns, String[] dataColumns)
            throws SQLException, IOException {
        String keys = keyColumns.length == 0 ? "" : ", " + String.join(", ", keyColumns);
        String match = owner + " = ?";
        for (String k : keyColumns) {
            match += " AND " + k + " = ?";
        }
        long copied = 0;
        try (PreparedStatement read = source.conn.prepareStatement("SELECT " + String.join(", ", dataColumns) + keys + " FROM " + table
                + " WHERE " + owner + " = ?");
             PreparedStatement existing = conn.prepareStatement("SELECT data FROM " + table + " WHERE " + match);
             PreparedStatement insert = conn.prepareStatement("INSERT INTO " + table + " (" + owner + ", " + String.join(", ", dataColumns)
                     + keys + ") VALUES (?" + new String(new char[dataColumns.length + keyColumns.length]).replace("\0", ", ?") + ")")) {
            read.setObject(1, from);
            try (ResultSet rs = read.executeQuery()) {
                while (rs.next()) {
                    existing.setObject(1, to);
                    for (int i = 0; i < keyColumns.length; i++) {
                        existing.setObject(i + 2, rs.getObject(dataColumns.length + i + 1));
                    }
                    try (ResultSet here = existing.executeQuery()) {
                        if (here.next()) {
                            // A part is named by its raw bytes' hash: the same, however each store keeps it.
                            // A jar's row is stored whole where it was moved (SectionMover).
                            if (!table.equals("file_parts") && !(table.equals("files") && rs.getInt("encoding") == FileEncoding.JAR)
                                    && !Arrays.equals(here.getBytes(1), rs.getBytes("data"))) {
                                throw new IOException(table + " row of " + from + " (" + rs.getObject(dataColumns.length + 1)
                                        + ") is already here with other data");
                            }
                            continue;
                        }
                    }
                    insert.setObject(1, to);
                    for (int i = 0; i < dataColumns.length + keyColumns.length; i++) {
                        insert.setObject(i + 2, rs.getObject(i + 1));
                    }
                    insert.executeUpdate();
                    copied++;
                    afterWrite();
                }
            }
        }
        return copied;
    }

    /** What versionRows finds: one row of a version (data: the first bytes, enough for the base a diff names). */
    public interface VersionRowVisitor {
        void chunk(String region, int cx, int cz, boolean isDiff, byte[] head) throws IOException;

        void file(String path, boolean isDiff, byte[] head);

        /** A region's timestamp table (table "region_timestamps") or re-saved values row ("chunk_volatile"), whole. */
        void regionRow(String table, String region, byte[] data);
    }

    /**
     * Every row stored under a version (a backup cut off before its snapshot was written:
     * CutOffBackups). There is no index by version, so each table is read through once.
     */
    public void versionRows(int version, VersionRowVisitor visitor) throws IOException {
        try {
            try (PreparedStatement ps = conn.prepareStatement("SELECT r.path, c.cx, c.cz, c.is_diff, CASE WHEN c.is_diff = 1 "
                    + "THEN c.data ELSE substr(c.data, 1, 8) END FROM chunks c JOIN regions r USING (region_id) WHERE c.version = ?")) {
                ps.setInt(1, version);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        visitor.chunk(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4) != 0, rs.getBytes(5));
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("SELECT path, is_diff, CASE WHEN is_diff = 1 THEN data "
                    + "ELSE substr(data, 1, 8) END FROM files WHERE version = ?")) {
                ps.setInt(1, version);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        visitor.file(rs.getString(1), rs.getInt(2) != 0, rs.getBytes(3));
                    }
                }
            }
            for (String table : new String[]{"region_timestamps", "chunk_volatile"}) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT r.path, t.data FROM " + table
                        + " t JOIN regions r USING (region_id) WHERE t.version = ?")) {
                    ps.setInt(1, version);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            visitor.regionRow(table, rs.getString(1), rs.getBytes(2));
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot read the rows of version " + version, e);
        }
    }

    /** Deletes every row stored under a version (a backup cut off before its snapshot was written); how many. */
    public long deleteVersionRows(int version) {
        long n = 0;
        try {
            for (String table : new String[]{"chunks", "files", "region_timestamps", "chunk_volatile"}) {
                markChanged();
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + table + " WHERE version = ?")) {
                    ps.setInt(1, version);
                    n += ps.executeUpdate();
                }
            }
            afterWrite();
            return n;
        } catch (SQLException e) {
            throw new StoreException("Cannot delete the rows of version " + version, e);
        }
    }

    /** Deletes a region's entry (its path) once nothing is stored for it; true if it did. */
    public boolean deleteRegionIfUnused(String region) {
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return false;
            }
            int deleted;
            markChanged();
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM regions WHERE region_id = ?1 "
                    + "AND NOT EXISTS (SELECT 1 FROM chunks WHERE region_id = ?1) "
                    + "AND NOT EXISTS (SELECT 1 FROM region_timestamps WHERE region_id = ?1) "
                    + "AND NOT EXISTS (SELECT 1 FROM chunk_volatile WHERE region_id = ?1)")) {
                ps.setInt(1, id);
                deleted = ps.executeUpdate();
            }
            afterWrite();
            if (deleted > 0) {
                synchronized (regionIds) {
                    regionIds.remove(regionPaths.remove(id));
                }
            }
            return deleted > 0;
        } catch (SQLException e) {
            throw new StoreException("Cannot delete region " + region, e);
        }
    }

    /**
     * Full versions with the same content as another file's version, and append diffs of
     * another file's version: {path as stored, version, base path, base version} each.
     */
    public List<Object[]> crossFileReferences() {
        List<Object[]> out = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT path, version, is_diff, substr(data, 1, 16384) FROM files "
                     + "WHERE (is_diff = 0 AND encoding = " + FileEncoding.SAME_AS + ") "
                     + "OR (is_diff = 1 AND substr(data, 1, 1) = x'0" + FileEncoding.APPEND_OTHER_TAG + "')")) {
            while (rs.next()) {
                String path = rs.getString(1);
                byte[] head = rs.getBytes(4);
                try {
                    if (rs.getInt(3) == 0) {
                        FileEncoding.SameAs same = FileEncoding.decodeSameAs(head);
                        out.add(new Object[]{path, rs.getInt(2), same.path, same.version});
                    } else {
                        out.add(new Object[]{path, rs.getInt(2), FileEncoding.appendBasePath(head, path), FileEncoding.appendBase(head)});
                    }
                } catch (IOException e) {
                    // damaged: verify reports it; nothing can be built on what it names
                }
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot list stored file references", e);
        }
    }

    /** A stored file version's key (as stored), version and content hash. */
    public interface FileHashConsumer {
        void accept(String path, int version, byte[] contentHash);
    }

    /** Every stored file version's content hash (those that have one), in one pass. */
    public void forEachFileHash(FileHashConsumer consumer) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT path, version, content_hash FROM files WHERE content_hash IS NOT NULL")) {
            while (rs.next()) {
                consumer.accept(rs.getString(1), rs.getInt(2), rs.getBytes(3));
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot list stored file hashes", e);
        }
    }

    /** The keys of every part a stored large-file version names (LargeFiles.KEY_SIZE bytes each). */
    public java.util.Set<java.nio.ByteBuffer> partKeysInUse() {
        java.util.Set<java.nio.ByteBuffer> out = new java.util.HashSet<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT data FROM files WHERE parts = 1")) {
            while (rs.next()) {
                byte[] keys = rs.getBytes(1);
                for (int i = 0; i + 16 <= keys.length; i += 16) {
                    out.add(java.nio.ByteBuffer.wrap(Arrays.copyOfRange(keys, i, i + 16)));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot list stored file parts", e);
        }
    }

    /**
     * Deletes the file parts no stored version names (an edit cut short after replacing the
     * versions that named them); returns how many.
     */
    public long deletePartsNotInUse() {
        java.util.Set<java.nio.ByteBuffer> used = partKeysInUse();
        List<byte[]> unused = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT key FROM file_parts")) {
            while (rs.next()) {
                byte[] key = rs.getBytes(1);
                if (!used.contains(java.nio.ByteBuffer.wrap(key))) {
                    unused.add(key);
                }
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot list stored file parts", e);
        }
        for (byte[] key : unused) {
            deletePart(key);
        }
        flush();
        return unused.size();
    }

    public void deletePart(byte[] key) {
        markChanged();
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM file_parts WHERE key = ?")) {
            ps.setBytes(1, key);
            ps.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot delete a file part", e);
        }
    }

    /**
     * After deleting: commits, gives free pages back (stores made with incremental
     * auto_vacuum; with compact, rebuilds the whole database instead) and empties the
     * write-ahead log, so deleted data is left in neither file.
     */
    public void finishErasure() {
        try {
            flush();
            conn.setAutoCommit(true);
            try (Statement st = conn.createStatement()) {
                // Each step of incremental_vacuum frees one page, and the driver steps a
                // statement without result columns once: so it runs until none are free.
                if (longPragma(st, "auto_vacuum") == 2) {
                    try (PreparedStatement vacuum = conn.prepareStatement("PRAGMA incremental_vacuum")) {
                        for (long free = longPragma(st, "freelist_count"); free > 0; free--) {
                            vacuum.execute();
                        }
                    }
                }
                st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            } finally {
                conn.setAutoCommit(false);
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot give back the store's free space", e);
        }
    }

    /** The bytes the database holds, without its free pages. */
    long liveBytes() throws IOException {
        try (Statement st = conn.createStatement()) {
            return (longPragma(st, "page_count") - longPragma(st, "freelist_count")) * longPragma(st, "page_size");
        } catch (SQLException e) {
            throw new IOException("Cannot read the store's size: " + e.getMessage(), e);
        }
    }

    /** What compact needs: the bytes the database holds without its free pages, and the bytes free on its disk. */
    public long[] compactSpace() throws IOException {
        long live = liveBytes();
        // dragonbackup.freeSpace stands in for the disk's free space (tests).
        long free = Long.getLong("dragonbackup.freeSpace", Files.getFileStore(root).getUsableSpace());
        return new long[]{live, free};
    }

    private static long longPragma(Statement st, String name) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA " + name)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    public boolean compact() throws IOException {
        return compact(null);
    }

    /**
     * Rebuilds the database without its free pages, giving their space back to the disk:
     * VACUUM INTO a new file beside it, which then takes its place (the old file is intact
     * until then). Returns false, changing nothing, when the disk has less free space than the
     * database holds (plus a margin), or when the new file cannot take the old one's place
     * ({@link #compactRefused} says why). While it runs, written (if given) is told the new
     * file's size now and then: it grows to about compactSpace()[0].
     */
    public boolean compact(java.util.function.LongConsumer written) throws IOException {
        compactRefused = null;
        flush();
        long[] space = compactSpace();
        if (space[1] < space[0] + space[0] / 10 + (64L << 20)) {
            return false;
        }
        Path db = root.resolve(DB_FILENAME);
        Path tmp = root.resolve(DB_FILENAME + ".compacting");
        try {
            Files.deleteIfExists(tmp);
            boolean mirror = meta(MirrorSync.OF_KEY) != null;
            forgetStatements();  // VACUUM refuses to run while a prepared statement is active
            conn.setAutoCommit(true);
            Thread watcher = written == null ? null : new Thread(() -> {
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        if (Files.exists(tmp)) {
                            written.accept(Files.size(tmp));
                        }
                        Thread.sleep(250);
                    }
                } catch (InterruptedException | IOException ignored) {
                    // done, or the file went away
                }
            }, "DragonBackup-CompactWatcher");
            if (watcher != null) {
                watcher.setDaemon(true);
                watcher.start();
            }
            try (Statement st = conn.createStatement()) {
                st.execute("VACUUM INTO '" + tmp.toString().replace("'", "''") + "'");
                st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            } finally {
                if (watcher != null) {
                    watcher.interrupt();
                    try {
                        watcher.join(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            // VACUUM may number the rows anew: a mirror compares them all next time. Marked in the
            // new file, so a sync that reads the store before the swap cannot take the mark for
            // one it has seen (and a mirror compacted itself is compared whole, as in markChanged).
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + tmp); Statement st = c.createStatement()) {
                st.execute("INSERT OR REPLACE INTO store_meta (key, value) VALUES ('" + MirrorSync.CHANGE_KEY + "', '"
                        + java.util.UUID.randomUUID() + "')");
                if (mirror) {
                    st.execute("DELETE FROM store_meta WHERE key = '" + MirrorSync.STATE_KEY + "'");
                }
            }
            conn.close();
            try {
                if (Boolean.getBoolean("dragonbackup.testCompactSwapFails")) {
                    throw new IOException("the swap was refused (test)");
                }
                // The old file's write-ahead log goes first, and only empty: a log left beside the
                // new file (a kill right after the swap) would be replayed onto it, pages of the
                // old layout over the new one. Not empty, another connection still has it.
                Path wal = root.resolve(DB_FILENAME + "-wal");
                if (Files.exists(wal) && Files.size(wal) > 0) {
                    throw new IOException("its write-ahead log is still in use");
                }
                Files.deleteIfExists(wal);
                Files.deleteIfExists(root.resolve(DB_FILENAME + "-shm"));
                FileOps.replaceDurably(tmp, db);
            } catch (IOException e) {
                // Another process has the database open (Windows will not replace an open
                // file; a mirror sync reads the store from its own): the old one stays.
                compactRefused = "the store is open in another process (" + e.getMessage() + ")";
                try {
                    FileOps.deleteWithRetries(tmp);
                } catch (IOException left) {
                    Log.warning("Could not delete " + tmp + ": " + left.getMessage());
                }
                reopen(db);
                return false;
            }
            reopen(db);
            return true;
        } catch (SQLException e) {
            Files.deleteIfExists(tmp);
            throw new IOException("Cannot compact the store: " + e.getMessage(), e);
        }
    }

    /** Why the last compact() changed nothing although the disk had room, or null. */
    private String compactRefused;

    public String compactRefused() {
        return compactRefused;
    }

    private void reopen(Path db) throws SQLException {
        conn = DriverManager.getConnection("jdbc:sqlite:" + db);
        try (Statement st = conn.createStatement()) {
            journal(st);
            st.execute("PRAGMA busy_timeout=60000");
        }
        conn.setAutoCommit(false);
    }

    /** Drops the prepared statements (they belong to a connection being replaced). */
    private void forgetStatements() {
        for (java.lang.reflect.Field f : BackupStore.class.getDeclaredFields()) {
            if (f.getType() == PreparedStatement.class) {
                try {
                    PreparedStatement ps = (PreparedStatement) f.get(this);
                    if (ps != null) {
                        ps.close();
                    }
                    f.set(this, null);
                } catch (IllegalAccessException | SQLException ignored) {
                    // prepared again when needed
                }
            }
        }
    }

    public static int chunkKey(int cx, int cz) {
        return (cx << 5) | cz;
    }

    // ------------------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------------------

    public void putFile(String path, int version, byte[] data, boolean isDiff, byte[] contentHash) {
        putFile(path, version, data, isDiff, contentHash, false);
    }

    /** With parts, data is the keys of parts already stored with {@link #putPart}. */
    public void putFile(String path, int version, byte[] data, boolean isDiff, byte[] contentHash, boolean parts) {
        putFile(path, version, data, isDiff, contentHash, parts, FileEncoding.RAW, null);
    }

    /** encoding and size (the file's length) as in {@link FileEncoding}. */
    public void putFile(String path, int version, byte[] data, boolean isDiff, byte[] contentHash, boolean parts,
                        int encoding, Long size) {
        try {
            if (insertFile == null) {
                insertFile = conn.prepareStatement("INSERT OR REPLACE INTO files (path, version, is_diff, data, content_hash, parts, encoding, size) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)");
            }
            insertFile.setString(1, path);
            insertFile.setInt(2, version);
            insertFile.setInt(3, isDiff ? 1 : 0);
            insertFile.setBytes(4, data);
            insertFile.setBytes(5, contentHash);
            insertFile.setInt(6, parts ? 1 : 0);
            insertFile.setInt(7, encoding);
            if (size == null) {
                insertFile.setNull(8, java.sql.Types.INTEGER);
            } else {
                insertFile.setLong(8, size);
            }
            insertFile.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot store file " + path, e);
        }
    }

    /**
     * A stored file version. A full version's data is the file's bytes (decompressed, or
     * those of the version it has the same content as); null if it, or the version it
     * refers to, is not stored. A diff's data is the diff; a large file's, its parts' keys.
     */
    public Row getFile(String path, int version) {
        try {
            if (selectFile == null) {
                selectFile = conn.prepareStatement("SELECT data, is_diff, content_hash, parts, encoding, size FROM files WHERE path = ? AND version = ?");
            }
            selectFile.setString(1, path);
            selectFile.setInt(2, version);
            byte[] data;
            boolean isDiff;
            byte[] hash;
            boolean parts;
            int encoding;
            long size;
            try (ResultSet rs = selectFile.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                data = rs.getBytes(1);
                isDiff = rs.getInt(2) != 0;
                hash = rs.getBytes(3);
                parts = rs.getInt(4) != 0;
                encoding = rs.getInt(5);
                size = rs.getLong(6);
                if (rs.wasNull() || size < 0) {
                    size = -1;  // none recorded
                }
            }
            if (encoding == FileEncoding.SAME_AS) {
                FileEncoding.SameAs same = FileEncoding.decodeSameAs(data);
                if (selectSameAsTarget == null) {
                    selectSameAsTarget = conn.prepareStatement("SELECT data, encoding FROM files WHERE path = ? AND version = ? AND is_diff = 0 AND parts = 0");
                }
                selectSameAsTarget.setString(1, same.path);
                selectSameAsTarget.setInt(2, same.version);
                try (ResultSet rs = selectSameAsTarget.executeQuery()) {
                    if (!rs.next() || rs.getInt(2) == FileEncoding.SAME_AS) {
                        return null;
                    }
                    data = rs.getBytes(1);
                    encoding = rs.getInt(2);
                }
            }
            if (encoding == FileEncoding.DEFLATE) {
                // No longer than the file was (its recorded size), so a damaged or crafted row fails at once.
                data = FileEncoding.inflate(data, 0, size >= 0 && size < Compression.MAX_INFLATED ? (int) size : Compression.MAX_INFLATED);
            } else if (encoding == FileEncoding.JAR) {
                if (size >= PART_THRESHOLD) {
                    // A large file's: read as a stream (LargeFiles.openVersion), data its recipe.
                    Row row = new Row(data, false, hash, null, true);
                    row.jar = true;
                    return row;
                }
                data = jarReader().rebuild(data, size, hash);
            }
            return new Row(data, isDiff, hash, null, parts);
        } catch (SQLException e) {
            throw new StoreException("Cannot read file " + path, e);
        } catch (IOException e) {
            throw new StoreException("Cannot read file " + path + " v" + version + " (damaged): " + e.getMessage(), e);
        }
    }

    /**
     * A stored file version without its bytes (Row.data is null): for what only needs to know
     * it is there, its kind and its hash, as rebuilding a jar to find that out would be slow.
     */
    public Row getFileInfo(String path, int version) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT is_diff, content_hash, parts FROM files WHERE path = ? AND version = ?")) {
            ps.setString(1, path);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new Row(null, rs.getInt(1) != 0, rs.getBytes(2), null, rs.getInt(3) != 0);
                }
            }
            return null;
        } catch (SQLException e) {
            throw new StoreException("Cannot read file " + path, e);
        }
    }

    // ------------------------------------------------------------------------------
    // Jars stored by entries (JarGroups)
    // ------------------------------------------------------------------------------

    private JarGroups.Reader jarReader;
    private PreparedStatement selectJarGroup;
    private PreparedStatement selectJarGroupMeta;
    private PreparedStatement selectJarGroupHash;
    private PreparedStatement insertJarGroup;

    /** This connection's reader of jar entries. */
    public JarGroups.Reader jarReader() {
        if (jarReader == null) {
            jarReader = new JarGroups.Reader(this);
        }
        return jarReader;
    }

    public boolean hasJarGroups() {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT 1 FROM jar_groups LIMIT 1")) {
            return rs.next();
        } catch (SQLException e) {
            throw new StoreException("Cannot read the store's jar groups", e);
        }
    }

    /** The next unused group number (never one a group deleted since had, while the highest stays). */
    public int nextJarGroup() {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(id), 0) + 1 FROM jar_groups")) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new StoreException("Cannot read the store's jar groups", e);
        }
    }

    public List<Integer> jarGroupIds() {
        List<Integer> out = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT id FROM jar_groups ORDER BY id")) {
            while (rs.next()) {
                out.add(rs.getInt(1));
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot read the store's jar groups", e);
        }
    }

    /** A group's list of entries, read without its data. */
    public JarGroups.Meta jarGroupMeta(int id) throws IOException {
        JarGroups.GroupRow row = jarGroupRow(id, false);
        if (row == null) {
            throw new IOException("A jar group (" + id + ") is missing from the store");
        }
        return JarGroups.Meta.decode(row.meta);
    }

    /** A row of jar_groups, its data only if asked for; null if there is none. */
    JarGroups.GroupRow jarGroupRow(int id, boolean withData) {
        try {
            PreparedStatement ps;
            if (withData) {
                if (selectJarGroup == null) {
                    selectJarGroup = conn.prepareStatement("SELECT meta, hash, data FROM jar_groups WHERE id = ?");
                }
                ps = selectJarGroup;
            } else {
                if (selectJarGroupMeta == null) {
                    selectJarGroupMeta = conn.prepareStatement("SELECT meta, hash FROM jar_groups WHERE id = ?");
                }
                ps = selectJarGroupMeta;
            }
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new JarGroups.GroupRow(rs.getBytes(1), withData ? rs.getBytes(3) : null, rs.getLong(2)) : null;
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot read a jar group", e);
        }
    }

    /** A group's recorded hash, or null if there is no such group. */
    Long jarGroupHash(int id) {
        try {
            if (selectJarGroupHash == null) {
                selectJarGroupHash = conn.prepareStatement("SELECT hash FROM jar_groups WHERE id = ?");
            }
            selectJarGroupHash.setInt(1, id);
            try (ResultSet rs = selectJarGroupHash.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot read a jar group", e);
        }
    }

    /** Stores a new group. */
    public void putJarGroup(int id, byte[] meta, byte[] data) {
        try {
            if (insertJarGroup == null) {
                insertJarGroup = conn.prepareStatement("INSERT OR REPLACE INTO jar_groups (id, meta, hash, data) VALUES (?, ?, ?, ?)");
            }
            insertJarGroup.setInt(1, id);
            insertJarGroup.setBytes(2, meta);
            insertJarGroup.setLong(3, JarGroups.rowHash(meta, data));
            insertJarGroup.setBytes(4, data);
            insertJarGroup.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot store a jar group", e);
        }
    }

    /**
     * Ends the read transaction this connection may still be in (nothing written since the
     * last commit), so what is read next is what other processes have committed since.
     */
    public void readAfresh() {
        if (pendingWrites > 0) {
            throw new IllegalStateException("writes not committed");
        }
        try {
            conn.commit();
        } catch (SQLException e) {
            if (!String.valueOf(e.getMessage()).contains("no transaction is active")) {
                throw new StoreException("Commit failed", e);
            }
        }
    }

    /** Replaces a group in place (entries erased): a mirror then compares the rows. */
    void replaceJarGroup(int id, byte[] meta, byte[] data) {
        markChanged();
        putJarGroup(id, meta, data);
    }

    void deleteJarGroup(int id) {
        markChanged();
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM jar_groups WHERE id = ?")) {
            ps.setInt(1, id);
            ps.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot delete a jar group", e);
        }
    }

    /** The length of a jar version rebuilt whole in memory; 0 for anything else (a large jar is streamed). */
    long jarRebuildSize(String path, int version) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT size FROM files WHERE path = ? AND version = ? AND encoding = "
                + FileEncoding.JAR)) {
            ps.setString(1, path);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long size = rs.getLong(1);
                    return size >= PART_THRESHOLD ? 0 : size;
                }
            }
            return 0;
        } catch (SQLException e) {
            throw new StoreException("Cannot read file " + path, e);
        }
    }

    /** Every stored jar's recipe. */
    List<byte[]> jarRecipes() {
        List<byte[]> out = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT data FROM files WHERE encoding = " + FileEncoding.JAR)) {
            while (rs.next()) {
                out.add(rs.getBytes(1));
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot list stored jars", e);
        }
    }

    /** Whether a file version is stored as a diff (null if it is not stored). */
    public Boolean isFileDiff(String path, int version) {
        try {
            if (selectFileIsDiff == null) {
                selectFileIsDiff = conn.prepareStatement("SELECT is_diff FROM files WHERE path = ? AND version = ?");
            }
            selectFileIsDiff.setString(1, path);
            selectFileIsDiff.setInt(2, version);
            try (ResultSet rs = selectFileIsDiff.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1) != 0;
                }
            }
            return null;
        } catch (SQLException e) {
            throw new StoreException("Cannot read file " + path, e);
        }
    }

    /** The length of a file version (null where none was recorded). */
    public Long getFileSize(String path, int version) {
        try {
            if (selectFileSize == null) {
                selectFileSize = conn.prepareStatement("SELECT size FROM files WHERE path = ? AND version = ?");
            }
            selectFileSize.setString(1, path);
            selectFileSize.setInt(2, version);
            try (ResultSet rs = selectFileSize.executeQuery()) {
                if (rs.next()) {
                    long size = rs.getLong(1);
                    return rs.wasNull() ? null : size;
                }
            }
            return null;
        } catch (SQLException e) {
            throw new StoreException("Cannot read file size " + path, e);
        }
    }

    /**
     * A stored full version with the same content as data (files of
     * {@link FileEncoding#MIN_DEDUP_SIZE} or more), as {path, version}, or null. A version of
     * the same path counts when its hash matches (as an unchanged file does); one of
     * another path only if its bytes match too.
     */
    public FileEncoding.SameAs findSameContent(String path, byte[] contentHash, byte[] data) {
        if (data.length < FileEncoding.MIN_DEDUP_SIZE || contentHash == null) {
            return null;
        }
        try {
            if (selectSameContent == null) {
                selectSameContent = conn.prepareStatement("SELECT path, version FROM files WHERE content_hash = ? AND is_diff = 0 "
                        + "AND parts = 0 AND encoding < 2 AND size >= " + FileEncoding.MIN_DEDUP_SIZE + " AND size = ? ORDER BY version, path");
            }
            selectSameContent.setBytes(1, contentHash);
            selectSameContent.setLong(2, data.length);
            List<String> paths = new ArrayList<>();
            List<Integer> versions = new ArrayList<>();
            try (ResultSet rs = selectSameContent.executeQuery()) {
                while (rs.next()) {
                    paths.add(rs.getString(1));
                    versions.add(rs.getInt(2));
                }
            }
            for (int i = 0; i < paths.size(); i++) {
                if (paths.get(i).equals(path)) {
                    return new FileEncoding.SameAs(paths.get(i), versions.get(i));
                }
            }
            for (int i = 0; i < paths.size(); i++) {
                Row row = getFile(paths.get(i), versions.get(i));
                if (row != null && Arrays.equals(row.data, data)) {
                    return new FileEncoding.SameAs(paths.get(i), versions.get(i));
                }
            }
            return null;
        } catch (SQLException e) {
            throw new StoreException("Cannot look up file content " + path, e);
        }
    }

    /**
     * Stores a part of a large file under its key, unless a part with that key is stored
     * (then returns null). With compress, it is kept compressed if that saves 10%; returns
     * whether it was.
     */
    public Boolean putPart(byte[] key, byte[] data, int length, boolean compress) {
        try {
            if (selectPartExists == null) {
                selectPartExists = conn.prepareStatement("SELECT 1 FROM file_parts WHERE key = ?");
                insertPart = conn.prepareStatement("INSERT INTO file_parts (key, data, encoding) VALUES (?, ?, ?)");
            }
            selectPartExists.setBytes(1, key);
            boolean there;
            try (ResultSet rs = selectPartExists.executeQuery()) {
                there = rs.next();
            }
            if (there && !(repairParts && !soundPart(key, data, length))) {
                return null;
            }
            byte[] part = length == data.length ? data : Arrays.copyOf(data, length);
            FileEncoding.Encoded stored = compress ? FileEncoding.compressPart(part) : null;
            if (there) {
                try (PreparedStatement ps = conn.prepareStatement("UPDATE file_parts SET data = ?, encoding = ? WHERE key = ?")) {
                    ps.setBytes(1, stored != null ? stored.data : part);
                    ps.setInt(2, stored != null ? stored.encoding : FileEncoding.RAW);
                    ps.setBytes(3, key);
                    ps.executeUpdate();
                }
                afterWrite();
                return null;
            }
            insertPart.setBytes(1, key);
            insertPart.setBytes(2, stored != null ? stored.data : part);
            insertPart.setInt(3, stored != null ? stored.encoding : FileEncoding.RAW);
            insertPart.executeUpdate();
            afterWrite();
            return stored != null && stored.encoding == FileEncoding.DEFLATE;
        } catch (SQLException e) {
            throw new StoreException("Cannot store a file part", e);
        }
    }

    /** Whether the part stored under key is the length bytes of data. */
    private boolean soundPart(byte[] key, byte[] data, int length) {
        try {
            byte[] stored = getPart(key);
            return stored != null && stored.length == length && Arrays.equals(stored, length == data.length ? data : Arrays.copyOf(data, length));
        } catch (StoreException e) {
            return false;  // it does not read
        }
    }

    private static final long PART_THRESHOLD = io.github.dcc5480.dragonbackup.core.snapshot.LargeFiles.THRESHOLD;

    /** A large file's part's length (the last one's at most): LargeFiles.PART_SIZE. */
    private static final int PART_SIZE = io.github.dcc5480.dragonbackup.core.snapshot.LargeFiles.PART_SIZE;

    /** A part of a large file, or null if none is stored under the key. */
    public byte[] getPart(byte[] key) {
        try {
            if (selectPart == null) {
                selectPart = conn.prepareStatement("SELECT data, encoding FROM file_parts WHERE key = ?");
            }
            selectPart.setBytes(1, key);
            try (ResultSet rs = selectPart.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                byte[] data = rs.getBytes(1);
                return rs.getInt(2) == FileEncoding.DEFLATE ? FileEncoding.inflate(data, 0, PART_SIZE) : data;
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot read a file part", e);
        } catch (IOException e) {
            throw new StoreException("Cannot read a file part (damaged): " + e.getMessage(), e);
        }
    }

    public byte[] getFileHash(String path, int version) {
        try {
            if (selectFileHash == null) {
                selectFileHash = conn.prepareStatement("SELECT content_hash FROM files WHERE path = ? AND version = ?");
            }
            selectFileHash.setString(1, path);
            selectFileHash.setInt(2, version);
            try (ResultSet rs = selectFileHash.executeQuery()) {
                if (rs.next()) {
                    return rs.getBytes(1);
                }
            }
            return null;
        } catch (SQLException e) {
            throw new StoreException("Cannot read file hash " + path, e);
        }
    }

    /** Stored versions of a file up to maxVersion (inclusive), ascending. */
    public List<VersionInfo> fileVersions(String path, int maxVersion) {
        try {
            if (selectFileChain == null) {
                selectFileChain = conn.prepareStatement("SELECT version, is_diff FROM files WHERE path = ? AND version <= ? ORDER BY version");
            }
            TreeMap<Integer, VersionInfo> versions = new TreeMap<>();
            selectFileChain.setString(1, path);
            selectFileChain.setInt(2, maxVersion);
            try (ResultSet rs = selectFileChain.executeQuery()) {
                while (rs.next()) {
                    versions.put(rs.getInt(1), new VersionInfo(rs.getInt(1), rs.getInt(2) != 0, null, null));
                }
            }
            return new ArrayList<>(versions.values());
        } catch (SQLException e) {
            throw new StoreException("Cannot read file versions " + path, e);
        }
    }

    // ------------------------------------------------------------------------------
    // Region timestamp tables
    // ------------------------------------------------------------------------------

    public void putTimestamps(String region, int version, byte[] table) {
        try {
            int id = regionId(region, true);
            if (insertTimestamps == null) {
                insertTimestamps = conn.prepareStatement("INSERT OR REPLACE INTO region_timestamps (region_id, version, data) VALUES (?, ?, ?)");
            }
            insertTimestamps.setInt(1, id);
            insertTimestamps.setInt(2, version);
            insertTimestamps.setBytes(3, Compression.zlibCompress(table, 6));
            insertTimestamps.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot store timestamps for " + region, e);
        }
    }

    public byte[] getTimestamps(String region, int version) {
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return null;
            }
            if (selectTimestamps == null) {
                selectTimestamps = conn.prepareStatement("SELECT data FROM region_timestamps WHERE region_id = ? AND version = ?");
            }
            selectTimestamps.setInt(1, id);
            selectTimestamps.setInt(2, version);
            try (ResultSet rs = selectTimestamps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                byte[] z = rs.getBytes(1);
                return Compression.zlibDecompress(z, 0, z.length, 4096);  // a region file's timestamp table
            }
        } catch (SQLException | IOException e) {
            throw new StoreException("Cannot read timestamps for " + region, e);
        }
    }

    // ------------------------------------------------------------------------------
    // Re-saved chunks' LastUpdate/InhabitedTime rows (store format 5; see VolatileFields)
    // ------------------------------------------------------------------------------

    public void putVolatile(String region, int version, byte[] row) {
        try {
            int id = regionId(region, true);
            if (insertVolatile == null) {
                insertVolatile = conn.prepareStatement("INSERT OR REPLACE INTO chunk_volatile (region_id, version, data) VALUES (?, ?, ?)");
            }
            insertVolatile.setInt(1, id);
            insertVolatile.setInt(2, version);
            insertVolatile.setBytes(3, row);
            insertVolatile.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot store saved LastUpdate/InhabitedTime values for " + region, e);
        }
    }

    public byte[] getVolatile(String region, int version) {
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return null;
            }
            if (selectVolatile == null) {
                selectVolatile = conn.prepareStatement("SELECT data FROM chunk_volatile WHERE region_id = ? AND version = ?");
            }
            selectVolatile.setInt(1, id);
            selectVolatile.setInt(2, version);
            try (ResultSet rs = selectVolatile.executeQuery()) {
                return rs.next() ? rs.getBytes(1) : null;
            }
        } catch (SQLException e) {
            throw new StoreException("Cannot read saved LastUpdate/InhabitedTime values for " + region, e);
        }
    }

    // ------------------------------------------------------------------------------
    // Statistics
    // ------------------------------------------------------------------------------

    public long[] countAndSize(String table) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*), COALESCE(SUM(LENGTH(data)), 0) FROM " + table)) {
            rs.next();
            return new long[]{rs.getLong(1), rs.getLong(2)};
        } catch (SQLException e) {
            throw new StoreException("Cannot read statistics", e);
        }
    }

    /** The database's bytes in pages that hold something (its free pages, reused by later writes, left out). */
    public long usedDatabaseBytes() {
        try (Statement st = conn.createStatement()) {
            long[] v = new long[3];
            String[] pragmas = {"page_count", "freelist_count", "page_size"};
            for (int i = 0; i < 3; i++) {
                try (ResultSet rs = st.executeQuery("PRAGMA main." + pragmas[i])) {
                    v[i] = rs.next() ? rs.getLong(1) : 0;
                }
            }
            return (v[0] - v[1]) * v[2];
        } catch (SQLException e) {
            throw new StoreException("Cannot read the database's size", e);
        }
    }

    /**
     * About the bytes the database holds for a region's rows (its chunk versions, timestamp
     * tables and re-saved chunks' rows) or for a file's versions (key as stored): their rows,
     * a large file's parts and a jar's share of the jar groups its entries are in, each part
     * and entry counted once. A mirror's rolling check paces itself by these (cli.MirrorCheck).
     */
    public long storedBytes(String key, boolean region) {
        try {
            long total = 0;
            if (region) {
                int id = regionId(key, false);
                if (id < 0) {
                    return 0;
                }
                for (String table : new String[]{"chunks", "region_timestamps", "chunk_volatile"}) {
                    try (PreparedStatement ps = conn.prepareStatement("SELECT COALESCE(SUM(LENGTH(data)), 0) FROM " + table + " WHERE region_id = ?")) {
                        ps.setInt(1, id);
                        try (ResultSet rs = ps.executeQuery()) {
                            total += rs.next() ? rs.getLong(1) : 0;
                        }
                    }
                }
                return total;
            }
            java.util.Set<java.nio.ByteBuffer> parts = new java.util.HashSet<>();
            Map<Integer, java.util.Set<Integer>> entries = new TreeMap<>();
            try (PreparedStatement ps = conn.prepareStatement("SELECT LENGTH(data), CASE WHEN parts = 1 OR encoding = " + FileEncoding.JAR
                    + " THEN data END, parts FROM files WHERE path = ?")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        total += rs.getLong(1);
                        byte[] data = rs.getBytes(2);
                        if (data == null) {
                            continue;
                        }
                        if (rs.getInt(3) != 0) {
                            for (int at = 0; at + 16 <= data.length; at += 16) {
                                parts.add(java.nio.ByteBuffer.wrap(Arrays.copyOfRange(data, at, at + 16)));
                            }
                            continue;
                        }
                        try {
                            JarLayout.Recipe recipe = JarLayout.readRecipe(data);
                            for (long ref : recipe.refs) {
                                entries.computeIfAbsent(JarGroups.group(ref), g -> new java.util.HashSet<>()).add(JarGroups.index(ref));
                            }
                            entries.computeIfAbsent(JarGroups.group(recipe.skeleton), g -> new java.util.HashSet<>()).add(JarGroups.index(recipe.skeleton));
                        } catch (IOException e) {
                            // a damaged recipe: the check that reads it says so
                        }
                    }
                }
            }
            if (!parts.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT LENGTH(data) FROM file_parts WHERE key = ?")) {
                    for (java.nio.ByteBuffer part : parts) {
                        ps.setBytes(1, part.array());
                        try (ResultSet rs = ps.executeQuery()) {
                            total += rs.next() ? rs.getLong(1) : 0;
                        }
                    }
                }
            }
            if (!entries.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT meta, LENGTH(data) FROM jar_groups WHERE id = ?")) {
                    for (Map.Entry<Integer, java.util.Set<Integer>> e : entries.entrySet()) {
                        ps.setInt(1, e.getKey());
                        try (ResultSet rs = ps.executeQuery()) {
                            if (!rs.next()) {
                                continue;
                            }
                            JarGroups.Meta meta;
                            try {
                                meta = JarGroups.Meta.decode(rs.getBytes(1));
                            } catch (IOException | RuntimeException damaged) {
                                continue;
                            }
                            long held = 0;
                            for (int index : e.getValue()) {
                                held += index < meta.count ? meta.heldSize[index] : 0;
                            }
                            total += meta.heldTotal <= 0 ? 0 : (long) ((double) rs.getLong(2) * Math.min(held, meta.heldTotal) / meta.heldTotal);
                        }
                    }
                }
            }
            return total;
        } catch (SQLException e) {
            throw new StoreException("Cannot read the size of " + key, e);
        }
    }

    /** A region's chunk versions as {x, z, version}, by version, from the primary key's index alone (no row is read). */
    public List<int[]> chunkVersions(String region) {
        List<int[]> out = new ArrayList<>();
        try {
            int id = regionId(region, false);
            if (id < 0) {
                return out;
            }
            try (PreparedStatement ps = conn.prepareStatement("SELECT cx, cz, version FROM chunks WHERE region_id = ? ORDER BY version, cx, cz")) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)});
                    }
                }
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot read the index of " + region, e);
        }
    }

    /**
     * Each stored version of a region's rows or of a file (key as stored), from the primary
     * key's index alone (no row is read, so it is quick however large the rows): a version's
     * reference, {"chunk", region, x, z, version}, {"file", key, version} or {table, region,
     * version}, joined by '\0'. A mirror's rolling check compares a mirror's with its store's
     * (cli.MirrorCheck). upTo: per table, the highest rowid to include (rows written after,
     * above it, are left out; a table not named, none of its rows), or null for all.
     */
    public java.util.Set<String> versionKeys(String key, boolean region, Map<String, Long> upTo) {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            if (region) {
                int id = regionId(key, false);
                if (id < 0) {
                    return out;
                }
                try (PreparedStatement ps = conn.prepareStatement("SELECT cx, cz, version FROM chunks WHERE region_id = ? AND rowid <= ?")) {
                    ps.setInt(1, id);
                    ps.setLong(2, highest(upTo, "chunks"));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add("chunk\0" + key + "\0" + rs.getInt(1) + "\0" + rs.getInt(2) + "\0" + rs.getInt(3));
                        }
                    }
                }
                for (String table : new String[]{"region_timestamps", "chunk_volatile"}) {
                    try (PreparedStatement ps = conn.prepareStatement("SELECT version FROM " + table + " WHERE region_id = ? AND rowid <= ?")) {
                        ps.setInt(1, id);
                        ps.setLong(2, highest(upTo, table));
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                out.add(table + "\0" + key + "\0" + rs.getInt(1));
                            }
                        }
                    }
                }
                return out;
            }
            try (PreparedStatement ps = conn.prepareStatement("SELECT version FROM files WHERE path = ? AND rowid <= ?")) {
                ps.setString(1, key);
                ps.setLong(2, highest(upTo, "files"));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add("file\0" + key + "\0" + rs.getInt(1));
                    }
                }
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot read the index of " + key, e);
        }
    }

    private static long highest(Map<String, Long> upTo, String table) {
        return upTo == null ? Long.MAX_VALUE : upTo.getOrDefault(table, -1L);
    }

    public int regionCount() {
        return regionIds.size();
    }

    // ------------------------------------------------------------------------------
    // Snapshot manifests
    // ------------------------------------------------------------------------------

    /** Snapshot versions present, ascending. */
    public List<Integer> snapshotVersions() {
        return new ArrayList<>(manifestFiles().keySet());
    }

    /** {version: manifest path}. */
    public TreeMap<Integer, Path> manifestFiles() {
        TreeMap<Integer, Path> out = new TreeMap<>();
        if (!Files.isDirectory(snapshotsDir)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(snapshotsDir, "*_*.json")) {
            for (Path p : ds) {
                Matcher m = MANIFEST_NAME.matcher(p.getFileName().toString());
                if (m.matches()) {
                    try {
                        out.put(Integer.parseInt(m.group(2)), p);
                    } catch (NumberFormatException ignored) {
                        // not a snapshot manifest
                    }
                }
            }
        } catch (IOException e) {
            throw new StoreException("Cannot list snapshots", e);
        }
        return out;
    }

    public Path manifestPath(int version) {
        // The folder as last listed, and listed again only if the file is not (or no longer)
        // there: a command that reads every manifest would otherwise list it once for each.
        Path known = listed.get(version);
        if (known != null && Files.exists(known)) {
            return known;
        }
        listed = manifestFiles();
        return listed.get(version);
    }

    /** What manifestPath last found. */
    private volatile TreeMap<Integer, Path> listed = new TreeMap<>();

    /**
     * The next snapshot's number: after every snapshot there is, and every one the store holds
     * (SNAPSHOTS_KEY: one whose manifest went missing keeps its number, so a backup never
     * writes its rows under it), and every number deleted snapshots had.
     */
    public int nextVersion() {
        TreeMap<Integer, Path> files = manifestFiles();
        TreeSet<Integer> held = heldSnapshots();
        int next = Math.max(files.isEmpty() ? 0 : files.lastKey() + 1, storedNextVersion());
        return held.isEmpty() ? next : Math.max(next, held.last() + 1);
    }

    /**
     * store_meta: the snapshots the store holds, as numbers and ranges ("0-5,7,9-12"). A
     * backup adds its snapshot once its manifest is written, and a delete takes its snapshots
     * out before it deletes their manifests; so a snapshot it names whose manifest is not
     * there (missingSnapshots) was not deleted by Dragon Backup: its manifest was lost, deleted
     * by hand, or left behind when the store was copied, and its rows are still in the store.
     */
    public static final String SNAPSHOTS_KEY = "snapshots";

    /**
     * The snapshots the store holds (SNAPSHOTS_KEY). A store that records none yet (made by an
     * earlier version) holds those it has manifests for.
     */
    public TreeSet<Integer> heldSnapshots() {
        String held = meta(SNAPSHOTS_KEY);
        return held == null ? new TreeSet<>(manifestFiles().keySet()) : parseRanges(held);
    }

    /**
     * The snapshots the store holds whose manifest is missing (SNAPSHOTS_KEY): their rows are
     * still in the store, and only they may name some of them, so editing the store refuses
     * to go on while there are any (EditGuard), and mirrors keep their copies of the files.
     */
    public TreeSet<Integer> missingSnapshots() {
        String held = meta(SNAPSHOTS_KEY);
        TreeSet<Integer> missing = held == null ? new TreeSet<>() : parseRanges(held);
        missing.removeAll(manifestFiles().keySet());
        return missing;
    }

    /**
     * Records that the store holds these snapshots too (their manifests written), and every
     * one it has a manifest for (one a run cut short wrote but did not record), committed with
     * the next flush.
     */
    public void holdSnapshots(java.util.Collection<Integer> versions) {
        TreeSet<Integer> held = heldSnapshots();
        boolean more = held.addAll(versions);
        more |= held.addAll(manifestFiles().keySet());
        if (more || meta(SNAPSHOTS_KEY) == null) {
            setMeta(SNAPSHOTS_KEY, formatRanges(held));
        }
    }

    /** Records that the store no longer holds these snapshots (before their manifests are deleted). */
    public void releaseSnapshots(java.util.Collection<Integer> versions) {
        TreeSet<Integer> held = heldSnapshots();
        if (held.removeAll(versions) || meta(SNAPSHOTS_KEY) == null) {
            setMeta(SNAPSHOTS_KEY, formatRanges(held));
        }
    }

    /** "0-5,7,9-12" for {0..5, 7, 9..12}; "" for none. */
    public static String formatRanges(java.util.SortedSet<Integer> versions) {
        StringBuilder sb = new StringBuilder();
        Integer from = null;
        Integer to = null;
        for (int v : versions) {
            if (to != null && v == to + 1) {
                to = v;
                continue;
            }
            if (from != null) {
                appendRange(sb, from, to);
            }
            from = v;
            to = v;
        }
        if (from != null) {
            appendRange(sb, from, to);
        }
        return sb.toString();
    }

    private static void appendRange(StringBuilder sb, int from, int to) {
        if (sb.length() > 0) {
            sb.append(',');
        }
        sb.append(from);
        if (to > from) {
            sb.append('-').append(to);
        }
    }

    /** The numbers formatRanges wrote (what does not read as one is left out). */
    public static TreeSet<Integer> parseRanges(String text) {
        TreeSet<Integer> out = new TreeSet<>();
        for (String part : text.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            try {
                int dash = p.indexOf('-', 1);
                int from = Integer.parseInt(dash < 0 ? p : p.substring(0, dash));
                int to = dash < 0 ? from : Integer.parseInt(p.substring(dash + 1));
                for (int v = from; v <= to && v >= 0; v++) {
                    out.add(v);
                }
            } catch (NumberFormatException ignored) {
                // not a number: left out
            }
        }
        return out;
    }

    public Path newManifestPath(int version) {
        String stamp = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss'Z'"));
        return snapshotsDir.resolve(stamp + "_" + version + ".json");
    }

    public Path payloadPath(Path manifestPath) {
        String name = manifestPath.getFileName().toString();
        String stem = name.substring(0, name.length() - ".json".length());
        return payloadsDir.resolve(stem + ".payload.json.gz");
    }
}
