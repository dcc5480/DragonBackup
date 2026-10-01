package com.example.mcbackup.core.store;

import com.example.mcbackup.core.diff.DiffDictionaries;
import com.example.mcbackup.core.io.Compression;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The backup store: {@code store.db} (SQLite) plus {@code snapshots/} manifests.
 * Same schema and layout as the Python engine (store format 2), so either can read the
 * other's stores.
 *
 * <p>Tables: regions(region_id, path); chunks(region_id, cx, cz, version, is_diff, data,
 * content_hash, blob_hash); files(path, version, is_diff, data, content_hash);
 * region_timestamps(region_id, version, data); store_meta(key, value);
 * diff_dictionaries(dict_id, data, created_version, data_version).
 *
 * <p>Not thread-safe: use one instance per thread, or {@link #openReader()} for extra
 * read connections.
 */
public final class BackupStore implements AutoCloseable {
    public static final String DB_FILENAME = "store.db";
    /**
     * Store format history: 1 original; 2 byte-exact restores, verified diffs, content
     * hashes; 3 full chunk versions are identified by blob_hash (the hash of their
     * compressed bytes) instead of content_hash, so backups need not decompress them, and
     * diffs may be compressed with a store dictionary ({@link DiffDictionaries}).
     */
    public static final int STORE_FORMAT_VERSION = 3;
    private static final int COMMIT_BATCH = 1000;
    private static final Pattern MANIFEST_NAME = Pattern.compile("(.+)_(\\d+)\\.json");

    public final Path root;
    public final Path snapshotsDir;
    public final Path payloadsDir;
    private final Connection conn;
    private final boolean readOnly;
    private final Map<String, Integer> regionIds = new HashMap<>();
    private final Map<Integer, String> regionPaths = new HashMap<>();
    private DiffDictionaries dictionaries = new DiffDictionaries();
    private int pendingWrites;

    private PreparedStatement insertChunk;
    private PreparedStatement insertFile;
    private PreparedStatement selectChunk;
    private PreparedStatement selectFile;
    private PreparedStatement selectFileChain;
    private PreparedStatement selectFileHash;
    private PreparedStatement selectRegionIndex;
    private PreparedStatement insertTimestamps;
    private PreparedStatement selectTimestamps;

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
        this.root = root.toAbsolutePath().normalize();
        this.readOnly = readOnly;
        this.snapshotsDir = this.root.resolve("snapshots");
        this.payloadsDir = snapshotsDir.resolve("payloads");
        Path db = this.root.resolve(DB_FILENAME);
        if (!readOnly) {
            Files.createDirectories(payloadsDir);
        }
        boolean isNew = !Files.exists(db);
        try {
            conn = DriverManager.getConnection("jdbc:sqlite:" + db.toString());
            try (Statement st = conn.createStatement()) {
                if (isNew && !readOnly) {
                    // Page size can only be chosen before the first table is created.
                    st.execute("PRAGMA page_size = " + newStorePageSize());
                    st.execute("PRAGMA auto_vacuum = INCREMENTAL");
                }
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                st.execute("PRAGMA busy_timeout=60000");
            }
            if (!readOnly) {
                createSchema();
            }
            loadRegions();
            loadDictionaries();
            // Writers batch commits; readers use autocommit so they never pin an old snapshot.
            conn.setAutoCommit(readOnly);
        } catch (SQLException e) {
            throw new IOException("Cannot open store database " + db + ": " + e.getMessage(), e);
        }
    }

    /**
     * SQLite page size for new stores (system property mcbackup.pageSize overrides it).
     * Most stored chunks are a few KiB; with small pages many straddle pages and leave
     * them part-empty. On a 5.5 GB world, 64 KiB pages made the store 15% smaller than
     * 4 KiB (SQLite's default) at the same speed; small stores pay about 0.75 MB once.
     * Existing stores keep the page size they were created with.
     */
    public static final int DEFAULT_PAGE_SIZE = 65536;

    static int newStorePageSize() {
        int size = Integer.getInteger("mcbackup.pageSize", DEFAULT_PAGE_SIZE);
        return Integer.bitCount(size) == 1 && size >= 512 && size <= 65536 ? size : DEFAULT_PAGE_SIZE;
    }

    /** Opens (creating if needed) a store for reading and writing. */
    public static BackupStore open(Path root) throws IOException {
        return new BackupStore(root, false);
    }

    /** An additional connection to the same store for reads from another thread. */
    public BackupStore openReader() throws IOException {
        BackupStore reader = new BackupStore(root, true);
        reader.dictionaries = dictionaries;  // sees dictionaries this connection adds
        return reader;
    }

    private void createSchema() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS regions (region_id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT UNIQUE NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS chunks (region_id INTEGER NOT NULL, cx INTEGER NOT NULL, cz INTEGER NOT NULL, "
                    + "version INTEGER NOT NULL, is_diff INTEGER NOT NULL DEFAULT 0, data BLOB NOT NULL, "
                    + "PRIMARY KEY (region_id, cx, cz, version))");
            ensureColumn(st, "chunks", "content_hash", "BLOB");
            ensureColumn(st, "chunks", "blob_hash", "BLOB");
            st.execute("CREATE TABLE IF NOT EXISTS files (path TEXT NOT NULL, version INTEGER NOT NULL, "
                    + "is_diff INTEGER NOT NULL DEFAULT 0, data BLOB NOT NULL, PRIMARY KEY (path, version))");
            ensureColumn(st, "files", "is_diff", "INTEGER NOT NULL DEFAULT 0");
            ensureColumn(st, "files", "content_hash", "BLOB");
            st.execute("CREATE TABLE IF NOT EXISTS region_timestamps (region_id INTEGER NOT NULL, version INTEGER NOT NULL, "
                    + "data BLOB NOT NULL, PRIMARY KEY (region_id, version))");
            st.execute("CREATE TABLE IF NOT EXISTS store_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS diff_dictionaries (dict_id INTEGER PRIMARY KEY, data BLOB NOT NULL, "
                    + "created_version INTEGER NOT NULL, data_version INTEGER)");
            String current = null;
            try (ResultSet rs = st.executeQuery("SELECT value FROM store_meta WHERE key = 'format_version'")) {
                if (rs.next()) {
                    current = rs.getString(1);
                }
            }
            if (current != null && parseFormat(current) > STORE_FORMAT_VERSION) {
                throw new SQLException("The store was written by a newer version of mcbackup (store format "
                        + current + "; this version supports up to " + STORE_FORMAT_VERSION + "). Update mcbackup to use it.");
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
                st.execute("INSERT OR IGNORE INTO store_meta (key, value) VALUES ('created_format_version', '"
                        + (hasData ? 1 : STORE_FORMAT_VERSION) + "')");
            }
            st.execute("INSERT OR REPLACE INTO store_meta (key, value) VALUES ('format_version', '" + STORE_FORMAT_VERSION + "')");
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

    private void loadDictionaries() throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT dict_id, data, data_version FROM diff_dictionaries ORDER BY dict_id")) {
            while (rs.next()) {
                long dv = rs.getLong(3);
                dictionaries.add(rs.getInt(1), rs.getBytes(2), rs.wasNull() ? null : dv);
            }
        } catch (SQLException e) {
            if (!readOnly) {
                throw e;
            }
        }
    }

    /** The store's diff dictionaries (shared with its reader connections). */
    public DiffDictionaries diffDictionaries() {
        return dictionaries;
    }

    /**
     * Builds a diff dictionary from the chunk diffs that snapshot {@code version} wrote, if
     * the store has none yet (or the world's data version changed since it was built), and
     * recompresses that snapshot's diffs with it; later snapshots use it from the start.
     *
     * @return bytes saved in {chunks, files}, or null if no dictionary was built
     */
    public long[] trainDiffDictionary(int version, Long dataVersion) {
        if (dictionaries.hasCurrent()) {
            Long current = dictionaries.currentDataVersion();
            if (dataVersion == null || current == null || current.equals(dataVersion)) {
                return null;
            }
        }
        try {
            flush();
            List<byte[]> samples = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement("SELECT c.data FROM chunks c JOIN regions r ON r.region_id = c.region_id "
                    + "WHERE c.version = ? AND c.is_diff = 1 ORDER BY r.path, c.cx, c.cz")) {
                ps.setInt(1, version);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        samples.add(dictionaries.decode(rs.getBytes(1)));
                    }
                }
            }
            byte[] dictionary = DiffDictionaries.build(samples);
            if (dictionary == null) {
                return null;
            }
            int id = dictionaries.nextId();
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO diff_dictionaries (dict_id, data, created_version, data_version) VALUES (?, ?, ?, ?)")) {
                ps.setInt(1, id);
                ps.setBytes(2, dictionary);
                ps.setInt(3, version);
                if (dataVersion != null) {
                    ps.setLong(4, dataVersion);
                } else {
                    ps.setNull(4, java.sql.Types.INTEGER);
                }
                ps.executeUpdate();
            }
            dictionaries.add(id, dictionary, dataVersion);
            long[] saved = {recompressDiffs("chunks", version), recompressDiffs("files", version)};
            conn.commit();
            return saved;
        } catch (SQLException | IOException e) {
            throw new StoreException("Cannot build diff dictionary", e);
        }
    }

    /** Recompresses a snapshot's diffs that use no dictionary with the current one, where smaller. */
    private long recompressDiffs(String table, int version) throws SQLException, IOException {
        List<Long> rowids = new ArrayList<>();
        List<byte[]> data = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT rowid, data FROM " + table + " WHERE version = ? AND is_diff = 1")) {
            ps.setInt(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    byte[] d = rs.getBytes(2);
                    if (!DiffDictionaries.usesDictionary(d)) {
                        rowids.add(rs.getLong(1));
                        data.add(d);
                    }
                }
            }
        }
        long saved = 0;
        try (PreparedStatement update = conn.prepareStatement("UPDATE " + table + " SET data = ? WHERE rowid = ?")) {
            for (int i = 0; i < data.size(); i++) {
                byte[] old = data.get(i);
                byte[] msg = dictionaries.decode(old);
                byte[] encoded = dictionaries.encode(msg);
                if (encoded.length < old.length && Arrays.equals(dictionaries.decode(encoded), msg)) {
                    update.setBytes(1, encoded);
                    update.setLong(2, rowids.get(i));
                    update.executeUpdate();
                    saved += old.length - encoded.length;
                }
            }
        }
        return saved;
    }

    /** Reloads the region table (after another connection added regions). */
    public void refreshRegions() {
        try {
            loadRegions();
        } catch (SQLException e) {
            throw new StoreException("Cannot read regions", e);
        }
    }

    public static String normalizeKey(String path) {
        return path.replace('\\', '/');
    }

    private int regionId(String key, boolean create) throws SQLException {
        key = normalizeKey(key);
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

    private void afterWrite() throws SQLException {
        if (++pendingWrites >= COMMIT_BATCH) {
            conn.commit();
            pendingWrites = 0;
        }
    }

    public void flush() {
        try {
            if (pendingWrites > 0) {
                conn.commit();
                pendingWrites = 0;
            }
        } catch (SQLException e) {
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
     * the uncompressed NBT (diff versions, and full versions from format 2 stores) and
     * {@code blobHash} the hash of the compressed region-file bytes (full versions from
     * format 3 stores); either may be null.
     */
    public static final class Row {
        public final byte[] data;
        public final boolean isDiff;
        public final byte[] contentHash;
        public final byte[] blobHash;

        Row(byte[] data, boolean isDiff, byte[] contentHash, byte[] blobHash) {
            this.data = data;
            this.isDiff = isDiff;
            this.contentHash = contentHash;
            this.blobHash = blobHash;
        }
    }

    /** Version metadata of a stored chunk or file version (hashes as in {@link Row}). */
    public static final class VersionInfo {
        public final int version;
        public final boolean isDiff;
        public final byte[] contentHash;
        public final byte[] blobHash;

        VersionInfo(int version, boolean isDiff, byte[] contentHash, byte[] blobHash) {
            this.version = version;
            this.isDiff = isDiff;
            this.contentHash = contentHash;
            this.blobHash = blobHash;
        }
    }

    public void putChunk(String region, int cx, int cz, int version, byte[] data, boolean isDiff, byte[] contentHash, byte[] blobHash) {
        try {
            int id = regionId(region, true);
            if (insertChunk == null) {
                insertChunk = conn.prepareStatement("INSERT OR REPLACE INTO chunks (region_id, cx, cz, version, is_diff, data, content_hash, blob_hash) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)");
            }
            insertChunk.setInt(1, id);
            insertChunk.setInt(2, cx);
            insertChunk.setInt(3, cz);
            insertChunk.setInt(4, version);
            insertChunk.setInt(5, isDiff ? 1 : 0);
            insertChunk.setBytes(6, data);
            insertChunk.setBytes(7, contentHash);
            insertChunk.setBytes(8, blobHash);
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
                selectChunk = conn.prepareStatement("SELECT data, is_diff, content_hash, blob_hash FROM chunks WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?");
            }
            selectChunk.setInt(1, id);
            selectChunk.setInt(2, cx);
            selectChunk.setInt(3, cz);
            selectChunk.setInt(4, version);
            try (ResultSet rs = selectChunk.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Row(rs.getBytes(1), rs.getInt(2) != 0, rs.getBytes(3), rs.getBytes(4));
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
                selectRegionIndex = conn.prepareStatement("SELECT cx, cz, version, is_diff, content_hash, blob_hash FROM chunks WHERE region_id = ? ORDER BY version");
            }
            selectRegionIndex.setInt(1, id);
            try (ResultSet rs = selectRegionIndex.executeQuery()) {
                while (rs.next()) {
                    int key = (rs.getInt(1) << 5) | rs.getInt(2);
                    out.computeIfAbsent(key, k -> new ArrayList<>()).add(new VersionInfo(rs.getInt(3), rs.getInt(4) != 0, rs.getBytes(5), rs.getBytes(6)));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new StoreException("Cannot read region index " + region, e);
        }
    }

    public static int chunkKey(int cx, int cz) {
        return (cx << 5) | cz;
    }

    // ------------------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------------------

    public void putFile(String path, int version, byte[] data, boolean isDiff, byte[] contentHash) {
        try {
            if (insertFile == null) {
                insertFile = conn.prepareStatement("INSERT OR REPLACE INTO files (path, version, is_diff, data, content_hash) VALUES (?, ?, ?, ?, ?)");
            }
            insertFile.setString(1, normalizeKey(path));
            insertFile.setInt(2, version);
            insertFile.setInt(3, isDiff ? 1 : 0);
            insertFile.setBytes(4, data);
            insertFile.setBytes(5, contentHash);
            insertFile.executeUpdate();
            afterWrite();
        } catch (SQLException e) {
            throw new StoreException("Cannot store file " + path, e);
        }
    }

    public Row getFile(String path, int version) {
        try {
            if (selectFile == null) {
                selectFile = conn.prepareStatement("SELECT data, is_diff, content_hash FROM files WHERE path = ? AND version = ?");
            }
            for (String variant : keyVariants(path)) {
                selectFile.setString(1, variant);
                selectFile.setInt(2, version);
                try (ResultSet rs = selectFile.executeQuery()) {
                    if (rs.next()) {
                        return new Row(rs.getBytes(1), rs.getInt(2) != 0, rs.getBytes(3), null);
                    }
                }
            }
            return null;
        } catch (SQLException e) {
            throw new StoreException("Cannot read file " + path, e);
        }
    }

    public byte[] getFileHash(String path, int version) {
        try {
            if (selectFileHash == null) {
                selectFileHash = conn.prepareStatement("SELECT content_hash FROM files WHERE path = ? AND version = ?");
            }
            for (String variant : keyVariants(path)) {
                selectFileHash.setString(1, variant);
                selectFileHash.setInt(2, version);
                try (ResultSet rs = selectFileHash.executeQuery()) {
                    if (rs.next()) {
                        return rs.getBytes(1);
                    }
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
            for (String variant : keyVariants(path)) {
                selectFileChain.setString(1, variant);
                selectFileChain.setInt(2, maxVersion);
                try (ResultSet rs = selectFileChain.executeQuery()) {
                    while (rs.next()) {
                        versions.put(rs.getInt(1), new VersionInfo(rs.getInt(1), rs.getInt(2) != 0, null, null));
                    }
                }
            }
            return new ArrayList<>(versions.values());
        } catch (SQLException e) {
            throw new StoreException("Cannot read file versions " + path, e);
        }
    }

    private static List<String> keyVariants(String path) {
        String normalized = normalizeKey(path);
        String legacy = normalized.replace('/', '\\');
        if (legacy.equals(normalized)) {
            return Collections.singletonList(normalized);
        }
        List<String> out = new ArrayList<>(2);
        out.add(normalized);
        out.add(legacy);
        return out;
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
                return Compression.zlibDecompress(z, 0, z.length);
            }
        } catch (SQLException | IOException e) {
            throw new StoreException("Cannot read timestamps for " + region, e);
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
        return manifestFiles().get(version);
    }

    public int nextVersion() {
        TreeMap<Integer, Path> files = manifestFiles();
        return files.isEmpty() ? 0 : files.lastKey() + 1;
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
