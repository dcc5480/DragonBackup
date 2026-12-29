package io.github.dcc5480.dragonbackup.core.store;

import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Rebuilds a damaged store database (store.db) from what can still be read of it, for the
 * recover command. SQLite's own recovery (the sqlite3 shell's .recover) needs an extension
 * the bundled library is built without, so rows are copied one table at a time into a new
 * database with the same schema: in rowid order, a batch at a time, and around damage one
 * row at a time; where the way to the next rows is itself damaged, the copy probes ahead
 * for the first rowid it can reach again. Rows on damaged pages are lost, everything else
 * is kept as it was (same rowids, so region ids still match their chunks). What the lost
 * rows meant for the snapshots is for a deep verify to say afterwards.
 */
public final class StoreRecovery {
    private static final int BATCH = 512;
    /** A batch also ends once its rows hold this much: a large file's parts are megabytes each. */
    private static final long BATCH_BYTES = 16L << 20;
    private static final int CAREFUL_ROWS = 64;
    private static final int COMMIT_EVERY = 4000;

    /** What was copied of one table. */
    public static final class Table {
        public final String name;
        public long copied;
        /** Rows whose rowid could be read but not the rest (a damaged overflow page, say). */
        public long unreadableRows;
        /** Rowid ranges (after, upTo] that could not be reached at all: rows unknown. */
        public final List<long[]> unreachable = new ArrayList<>();

        Table(String name) {
            this.name = name;
        }

        public boolean lostAny() {
            return unreadableRows > 0 || !unreachable.isEmpty();
        }
    }

    /** The outcome of a rebuild. */
    public static final class Report {
        public final Map<String, Table> tables = new LinkedHashMap<>();
        /** Where the damaged database (and its -wal and -shm files) was moved, if it was. */
        public Path keptAs;

        public boolean lostAny() {
            for (Table t : tables.values()) {
                if (t.lostAny()) {
                    return true;
                }
            }
            return false;
        }
    }

    private StoreRecovery() {
    }

    /**
     * SQLite's integrity check of a database: an empty list when it reads cleanly, else the
     * first problems found (or why the database cannot be read at all).
     */
    public static List<String> integrityProblems(Path db) {
        List<String> problems = new ArrayList<>();
        try (Connection conn = openReadOnly(db); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA integrity_check(20)")) {
            while (rs.next()) {
                // The first problem comes after a "*** in database main ***" line.
                String line = rs.getString(1).replaceFirst("^\\*\\*\\* in database \\w+ \\*\\*\\*\\s*", "");
                if (!"ok".equals(line)) {
                    problems.add(line);
                }
            }
        } catch (SQLException e) {
            problems.add(e.getMessage());
        }
        return problems;
    }

    /**
     * Rebuilds root/store.db in place: the copy is made beside it, the damaged database is
     * kept as store.db.damaged-TIME (with its -wal and -shm files) and the copy takes its
     * place. The caller holds the store's write lock.
     */
    public static Report recoverInPlace(Path root) throws IOException {
        Path db = root.resolve(BackupStore.DB_FILENAME);
        Path rebuilt = root.resolve(BackupStore.DB_FILENAME + ".recovering");
        for (String suffix : new String[] {"", "-wal", "-shm", "-journal"}) {
            Files.deleteIfExists(sibling(rebuilt, suffix));
        }
        Report report = rebuild(db, rebuilt);
        List<String> left = integrityProblems(rebuilt);
        if (!left.isEmpty()) {
            throw new IOException("The rebuilt database does not read cleanly either (" + left.get(0) + "); the store is unchanged");
        }
        // The read-only check leaves an empty -wal and a -shm (written without a journal, the
        // copy has nothing in them), which would stay beside the store under the old name.
        Path wal = sibling(rebuilt, "-wal");
        if (Files.exists(wal) && Files.size(wal) == 0) {
            Files.delete(wal);
        }
        Files.deleteIfExists(sibling(rebuilt, "-shm"));
        FileOps.force(rebuilt);  // written without waiting for the disk
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT));
        Path kept = root.resolve(BackupStore.DB_FILENAME + ".damaged-" + stamp);
        for (String suffix : new String[] {"", "-wal", "-shm"}) {
            Path from = sibling(db, suffix);
            if (Files.exists(from)) {
                Files.move(from, sibling(kept, suffix));
            }
        }
        Files.move(rebuilt, db, StandardCopyOption.ATOMIC_MOVE);
        FileOps.force(root);
        report.keptAs = kept;
        return report;
    }

    private static Path sibling(Path file, String suffix) {
        return file.resolveSibling(file.getFileName() + suffix);
    }

    /** Copies what can be read of damaged into a new database at target (which must not exist). */
    public static Report rebuild(Path damaged, Path target) throws IOException {
        Report report = new Report();
        try (Connection from = openReadOnly(damaged)) {
            List<String[]> tables = new ArrayList<>();   // name, sql
            List<String> later = new ArrayList<>();      // indexes, triggers, views: made after the rows
            int pageSize;
            int autoVacuum;
            try (Statement st = from.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT type, name, sql FROM sqlite_master WHERE sql IS NOT NULL ORDER BY rowid")) {
                    while (rs.next()) {
                        String type = rs.getString(1);
                        String name = rs.getString(2);
                        if (name.startsWith("sqlite_")) {
                            continue;
                        }
                        if ("table".equals(type)) {
                            tables.add(new String[] {name, rs.getString(3)});
                        } else {
                            later.add(rs.getString(3));
                        }
                    }
                }
                pageSize = intPragma(st, "page_size");
                autoVacuum = intPragma(st, "auto_vacuum");
            } catch (SQLException e) {
                throw new IOException("The database's list of tables cannot be read (" + e.getMessage()
                        + "): this store cannot be recovered by this command", e);
            }
            try (Connection to = DriverManager.getConnection("jdbc:sqlite:" + target)) {
                try (Statement st = to.createStatement()) {
                    st.execute("PRAGMA page_size = " + pageSize);
                    st.execute("PRAGMA auto_vacuum = " + autoVacuum);
                    st.execute("PRAGMA journal_mode = OFF");
                    st.execute("PRAGMA synchronous = OFF");
                    for (String[] table : tables) {
                        st.execute(table[1]);
                    }
                }
                to.setAutoCommit(false);
                for (String[] table : tables) {
                    Table t = new Table(table[0]);
                    report.tables.put(t.name, t);
                    copyTable(from, to, t, columns(from, t.name), table[1].toUpperCase(Locale.ROOT).contains("WITHOUT ROWID"));
                    to.commit();
                }
                copySequences(from, to, tables);
                // Rows are numbered anew: a mirror compares them all at its next sync.
                if (report.tables.containsKey("store_meta")) {
                    // The same mark as RECOVERED_KEY: until the next edit, rows the store lacks are
                    // ones it lost here, which its mirrors keep (MirrorSync).
                    String mark = java.util.UUID.randomUUID().toString();
                    try (java.sql.PreparedStatement ps = to.prepareStatement("INSERT OR REPLACE INTO store_meta (key, value) VALUES (?, ?)")) {
                        ps.setString(1, MirrorSync.CHANGE_KEY);
                        ps.setString(2, mark);
                        ps.executeUpdate();
                        ps.setString(1, MirrorSync.RECOVERED_KEY);
                        ps.setString(2, mark);
                        ps.executeUpdate();
                    }
                }
                to.commit();
                to.setAutoCommit(true);
                try (Statement st = to.createStatement()) {
                    for (String sql : later) {
                        st.execute(sql);
                    }
                    st.execute("PRAGMA journal_mode = WAL");
                }
            }
        } catch (SQLException e) {
            throw new IOException("Cannot rebuild the store database: " + e.getMessage(), e);
        }
        return report;
    }

    private static Connection openReadOnly(Path db) throws SQLException {
        Properties props = new Properties();
        props.setProperty("open_mode", "1");  // SQLITE_OPEN_READONLY
        return DriverManager.getConnection("jdbc:sqlite:" + BackupStore.fileUri(db), props);
    }

    private static int intPragma(Statement st, String name) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA " + name)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static String quote(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private static List<String> columns(Connection from, String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Statement st = from.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(" + quote(table) + ")")) {
            while (rs.next()) {
                names.add(rs.getString("name"));
            }
        }
        return names;
    }

    private static void copyTable(Connection from, Connection to, Table t, List<String> columns, boolean withoutRowid)
            throws SQLException {
        StringBuilder cols = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        for (String c : columns) {
            cols.append(cols.length() == 0 ? "" : ", ").append(quote(c));
            marks.append(marks.length() == 0 ? "?" : ", ?");
        }
        String table = quote(t.name);
        try (PreparedStatement insert = to.prepareStatement("INSERT INTO " + table + " (" + cols + ") VALUES (" + marks + ")")) {
            if (withoutRowid) {
                // No rowid to step by: as much as one scan reads (none of the store's own tables).
                try (Statement st = from.createStatement(); ResultSet rs = st.executeQuery("SELECT " + cols + " FROM " + table)) {
                    while (rs.next()) {
                        insert(insert, read(rs, 1, columns.size()));
                        t.copied++;
                    }
                } catch (SQLException e) {
                    t.unreachable.add(new long[] {Long.MIN_VALUE, Long.MAX_VALUE});
                }
                return;
            }
            new Copier(from, to, t, insert, table, cols.toString(), columns.size()).run();
        }
    }

    /**
     * The rowid-ordered copy of one table. Each read is a statement of its own: the driver
     * closes a statement that ran into damage.
     */
    private static final class Copier {
        final Connection from;
        final Connection to;
        final Table t;
        final PreparedStatement insert;
        final String batch;
        final String next;
        final String row;
        final int width;
        long after = Long.MIN_VALUE;   // every row up to here is copied or given up
        long sinceCommit;

        Copier(Connection from, Connection to, Table t, PreparedStatement insert, String table, String cols, int width)
                throws SQLException {
            this.from = from;
            this.to = to;
            this.t = t;
            this.insert = insert;
            this.width = width;
            batch = "SELECT rowid, " + cols + " FROM " + table + " WHERE rowid > ? ORDER BY rowid LIMIT " + BATCH;
            next = "SELECT rowid FROM " + table + " WHERE rowid > ? ORDER BY rowid LIMIT 1";
            row = "SELECT " + cols + " FROM " + table + " WHERE rowid = ?";
        }

        void run() throws SQLException {
            while (true) {
                Boolean more = tryBatch();
                if (more == null) {
                    // Somewhere in that batch the table is damaged: row by row for a while.
                    for (int i = 0; i < CAREFUL_ROWS; i++) {
                        if (!step()) {
                            return;
                        }
                    }
                } else if (!more) {
                    return;
                }
            }
        }

        /** A batch of rows: true if there may be more, false at the end, null on damage. */
        Boolean tryBatch() throws SQLException {
            int n = 0;
            List<Object[]> rows = new ArrayList<>();
            long[] ids = new long[BATCH];
            boolean damaged = false;
            long bytes = 0;
            try (PreparedStatement ps = from.prepareStatement(batch)) {
                ps.setLong(1, after);
                ResultSet rs = ps.executeQuery();
                while (bytes < BATCH_BYTES && rs.next()) {
                    ids[n++] = rs.getLong(1);
                    Object[] values = read(rs, 2, width);
                    rows.add(values);
                    for (Object v : values) {
                        bytes += v instanceof byte[] ? ((byte[]) v).length : 0;
                    }
                }
            } catch (SQLException e) {
                if (!isDamage(e)) {
                    throw e;
                }
                damaged = true;
            }
            for (int i = 0; i < rows.size(); i++) {
                add(rows.get(i));
                after = ids[i];
            }
            return damaged ? null : n == BATCH || bytes >= BATCH_BYTES;
        }

        /** One row: false at the end of the table. */
        boolean step() throws SQLException {
            Long id;
            try {
                id = nextRowid(after);
            } catch (SQLException e) {
                if (!isDamage(e)) {
                    throw e;
                }
                return skip();
            }
            if (id == null) {
                return false;
            }
            Object[] values = readRow(id);
            if (values != null) {
                add(values);
            } else {
                t.unreadableRows++;
            }
            after = id;
            return true;
        }

        /** The row with this rowid, or null if there is none or it cannot be read. */
        Object[] readRow(long id) throws SQLException {
            try (PreparedStatement ps = from.prepareStatement(row)) {
                ps.setLong(1, id);
                ResultSet rs = ps.executeQuery();
                return rs.next() ? read(rs, 1, width) : null;
            } catch (SQLException e) {
                if (!isDamage(e)) {
                    throw e;
                }
                return null;
            }
        }

        /**
         * The way to the rows after `after` is damaged: probe further and further ahead for a
         * rowid the table can be read from again, then narrow down to the first such one.
         * False if none is left (the rest of the table is unreachable).
         */
        boolean skip() throws SQLException {
            long failed = after;
            long delta = 1;
            while (true) {
                // From the last bound that failed, so the probes reach Long.MAX_VALUE in the end.
                long bound = failed + delta < failed ? Long.MAX_VALUE : failed + delta;
                if (reachable(bound)) {
                    long lo = failed;
                    long hi = bound;
                    // hi > lo; their distance can pass Long.MAX_VALUE, hence unsigned.
                    while (Long.compareUnsigned(hi - lo, 1) > 0) {
                        long mid = lo + ((hi - lo) >>> 1);
                        if (reachable(mid)) {
                            hi = mid;
                        } else {
                            lo = mid;
                        }
                    }
                    t.unreachable.add(new long[] {after, hi});
                    // The probes asked for rows after hi; a row with rowid hi itself may be readable.
                    Object[] values = readRow(hi);
                    if (values != null) {
                        add(values);
                    }
                    after = hi;
                    return true;
                }
                failed = bound;
                if (bound == Long.MAX_VALUE) {
                    t.unreachable.add(new long[] {after, Long.MAX_VALUE});
                    return false;
                }
                delta = delta > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : delta * 2;
            }
        }

        boolean reachable(long bound) throws SQLException {
            try {
                nextRowid(bound);
                return true;
            } catch (SQLException e) {
                if (!isDamage(e)) {
                    throw e;
                }
                return false;
            }
        }

        Long nextRowid(long bound) throws SQLException {
            try (PreparedStatement ps = from.prepareStatement(next)) {
                ps.setLong(1, bound);
                ResultSet rs = ps.executeQuery();
                return rs.next() ? rs.getLong(1) : null;
            }
        }

        void add(Object[] values) throws SQLException {
            insert(insert, values);
            t.copied++;
            if (++sinceCommit >= COMMIT_EVERY) {
                to.commit();
                sinceCommit = 0;
            }
        }
    }

    /** Errors that mean the damaged database cannot be read there (as opposed to a mistake here). */
    private static boolean isDamage(SQLException e) {
        String m = String.valueOf(e.getMessage()).toUpperCase(Locale.ROOT);
        return m.contains("CORRUPT") || m.contains("MALFORMED") || m.contains("NOTADB") || m.contains("IOERR")
                || m.contains("NOT A DATABASE") || m.contains("DISK I/O");
    }

    private static Object[] read(ResultSet rs, int first, int width) throws SQLException {
        Object[] values = new Object[width];
        for (int i = 0; i < width; i++) {
            values[i] = rs.getObject(first + i);
        }
        return values;
    }

    private static void insert(PreparedStatement insert, Object[] values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            insert.setObject(i + 1, values[i]);
        }
        insert.executeUpdate();
    }

    /**
     * AUTOINCREMENT counters, never lower than before nor than any id still in use: a region
     * whose row was lost must not have its id given to a new region while its chunks remain.
     */
    private static void copySequences(Connection from, Connection to, List<String[]> tables) throws SQLException {
        Map<String, Long> seq = new LinkedHashMap<>();
        try (Statement st = from.createStatement(); ResultSet rs = st.executeQuery("SELECT name, seq FROM sqlite_sequence")) {
            while (rs.next()) {
                seq.put(rs.getString(1), rs.getLong(2));
            }
        } catch (SQLException e) {
            // No such table, or damaged: the ids in use below still set the floor.
        }
        try (Statement st = to.createStatement()) {
            for (String[] table : tables) {
                if (!table[1].toUpperCase(Locale.ROOT).contains("AUTOINCREMENT")) {
                    continue;
                }
                String key = integerKey(to, table[0]);
                long floor = seq.containsKey(table[0]) ? seq.get(table[0]) : 0;
                for (String[] other : tables) {
                    if (key != null && columns(to, other[0]).contains(key)) {
                        floor = Math.max(floor, maxOf(st, other[0], key));
                    }
                }
                st.execute("DELETE FROM sqlite_sequence WHERE name = '" + table[0].replace("'", "''") + "'");
                st.execute("INSERT INTO sqlite_sequence (name, seq) VALUES ('" + table[0].replace("'", "''") + "', " + floor + ")");
            }
        }
    }

    private static String integerKey(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(" + quote(table) + ")")) {
            while (rs.next()) {
                if (rs.getInt("pk") == 1 && "INTEGER".equalsIgnoreCase(rs.getString("type"))) {
                    return rs.getString("name");
                }
            }
        }
        return null;
    }

    private static long maxOf(Statement st, String table, String column) throws SQLException {
        try (ResultSet rs = st.executeQuery("SELECT max(" + quote(column) + ") FROM " + quote(table))) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }
}
