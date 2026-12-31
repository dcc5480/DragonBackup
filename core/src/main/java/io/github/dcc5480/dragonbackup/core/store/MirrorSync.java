package io.github.dcc5480.dragonbackup.core.store;

import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;
import io.github.dcc5480.dragonbackup.core.util.Log;
import io.github.dcc5480.dragonbackup.core.util.SpaceGuard;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A mirror: a second, complete copy of a store in another folder (another drive, a network
 * share, a synced folder), brought up to date after each backup, which restores as the store
 * itself does. Only the sync writes it. Its store_meta is the store's (same identity), with
 * {@link #OF_KEY} naming the store it mirrors (a sync refuses a folder that mirrors another,
 * holds another store, or holds other files) and {@link #STATE_KEY} what the last whole sync
 * reached.
 *
 * <p>A store records a new {@link #CHANGE_KEY} (BackupStore.markChanged) before it first deletes
 * or changes a row in place, or compacts (which may renumber rows), in the same transaction.
 * While it is the one the mirror last synced at, the store has only gained rows since, each
 * with a rowid above the highest then (SQLite numbers new rows, and rows written again with
 * INSERT OR REPLACE, after the highest): those are copied, and nothing else is read. Otherwise
 * every table is compared row by row in key order, data included, and the mirror made the same.
 *
 * <p>Order, so that an interrupted sync leaves a mirror that restores every snapshot it lists:
 * rows copied, then new and changed snapshot files, then snapshots the store no longer has
 * removed, then rows it no longer has, then {@link #STATE_KEY}; a sync cut short leaves the
 * state of the last one that finished, so the next sync does again what it did not (whole if
 * the interrupted one was). The private section (private/store) is synced
 * the same way as a store of its own, and private/snapshots with it. While the store holds
 * snapshots whose manifests are missing (BackupStore.missingSnapshots: lost, never deleted),
 * no snapshot file is removed from the mirror, which keeps theirs. The snapshots the store
 * holds (BackupStore.SNAPSHOTS_KEY) reach the mirror in two steps: with the rows, only those
 * both hold (none for a new mirror); after the snapshot files, all of them. So a mirror never
 * holds a snapshot whose manifest it lacks, which it would take as lost. An edit of the store
 * cut short (private/unfinished-edit.json) is copied before anything else and removed after
 * everything else, so a mirror whose rows are part-way through an edit says so, and the edit
 * is finished in it if it is ever used as the store. Last, the store's logs (private/logs,
 * for troubleshooting if the store is lost: the status files of runs that failed with them,
 * not those of runs that succeeded) and its copy index: a log only added to since the last
 * sync gets the bytes added, any other file changed is copied whole; neither is needed to
 * restore, and a failure to copy them is reported without failing the sync. A mirror's check
 * (compareFiles) compares them too.
 */
public final class MirrorSync {
    /** In a store: set anew before rows are deleted or changed in place. */
    public static final String CHANGE_KEY = "change_mark";
    /** In a mirror: the identity (store_id) of the store it mirrors. */
    public static final String OF_KEY = "mirror_of";
    /** In a mirror: {"change": ..., "format": ..., "rowids": {table: highest}} after a whole sync. */
    public static final String STATE_KEY = "mirror_state";
    /** In a mirror: {"at": ..., "ok": ..., "problems": n} when its rolling check last went through all of it (cli.MirrorCheck). */
    public static final String VERIFIED_KEY = "mirror_verified";
    /** In a mirror: where its rolling check (mod-mirror --check-every) is. */
    public static final String CHECK_KEY = "mirror_check";
    private static final List<String> OWN_KEYS = Arrays.asList(OF_KEY, STATE_KEY, VERIFIED_KEY, CHECK_KEY);
    private static final int BATCH_ROWS = 2000;
    private static final long BATCH_BYTES = 64L << 20;

    private MirrorSync() {
    }

    /** In a store: the change mark its last recover set (StoreRecovery), while it is the current one. */
    public static final String RECOVERED_KEY = "recovered_mark";

    /**
     * Checks a store's row before a whole comparison copies it over a different row the
     * mirror holds under the same key (an edit's, or damage on either side): what is wrong
     * with it by its recorded hash, or null if it is sound or records none. row maps column
     * names to values. (The cli layer gives the snapshot package's checks: Verifier.)
     */
    public interface RowCheck {
        String problem(BackupStore store, String table, Map<String, Object> row);
    }

    /** What a sync did. */
    public static final class Result {
        public long rowsCopied;
        public long rowsDeleted;
        public int filesCopied;
        public int filesDeleted;
        /** Whether every row was compared (the store changed in place since the last sync). */
        public boolean whole;
        public boolean created;
        /** A new mirror's database, copied whole. */
        public long seededBytes;
        /** Store rows that failed their check (RowCheck): the mirror kept its own, each described. */
        public final List<String> storeDamaged = new ArrayList<>();
        /** Rows the store no longer has kept in the mirror: the store was recovered since the last sync. */
        public long rowsKept;
        /** Logs and the copy index copied or added to (not shown: every command adds to the log). */
        public int localFilesCopied;
        /** Why the logs or the copy index were not copied, or null. */
        public String localProblem;
        /**
         * Snapshots the store holds whose manifests it is missing ("snapshot(s) [7]",
         * BackupStore.missingSnapshots): the mirror keeps its copies of their files (no file is
         * removed from it meanwhile), from which they can be put back.
         */
        public final List<String> missingKept = new ArrayList<>();

        void add(Result r) {
            storeDamaged.addAll(r.storeDamaged);
            missingKept.addAll(r.missingKept);
            rowsKept += r.rowsKept;
            seededBytes += r.seededBytes;
            rowsCopied += r.rowsCopied;
            rowsDeleted += r.rowsDeleted;
            filesCopied += r.filesCopied;
            filesDeleted += r.filesDeleted;
            whole |= r.whole;
        }

        @Override
        public String toString() {
            String made = created ? "made (" + FileOps.formatBytes(seededBytes) + " of database copied whole)" : null;
            if (rowsCopied == 0 && rowsDeleted == 0 && filesCopied == 0 && filesDeleted == 0) {
                return (made != null ? made : "already up to date") + (localProblem == null ? "" : "; logs not copied: " + localProblem);
            }
            return (made != null ? made + ", " : "") + rowsCopied + " row(s) and " + filesCopied + " file(s) copied"
                    + (rowsDeleted + filesDeleted > 0 ? ", " + rowsDeleted + " row(s) and " + filesDeleted + " file(s) removed" : "")
                    + (whole ? " (compared whole: the store was edited)" : "")
                    + (rowsKept > 0 ? "; " + rowsKept + " row(s) the recovered store no longer has kept" : "")
                    + (storeDamaged.isEmpty() ? "" : "; " + storeDamaged.size() + " damaged row(s) of the store not copied (the mirror keeps its own)")
                    + (missingKept.isEmpty() ? "" : "; the store is missing " + String.join(" and ", missingKept) + ": the mirror keeps its files")
                    + (localProblem == null ? "" : "; logs not copied: " + localProblem);
        }
    }

    /**
     * Brings the mirror at mirror up to date with the store at storeRoot, making it if the
     * folder is missing or empty. The store is only read, without its write lock, so backups
     * and edits go on meanwhile: its snapshot files are listed first, then its rows read in
     * one read transaction (SQLite's snapshot), and a snapshot's rows are committed before its
     * files are written, so every snapshot listed has its rows in what is read.
     */
    public static Result sync(Path storeRoot, Path mirror) throws IOException {
        return sync(storeRoot, mirror, null, null);
    }

    /**
     * As above; a whole comparison checks each store row it would copy over a different one
     * (check, if not null). guard, if not null: SpaceGuard.LowSpace is thrown before a new
     * mirror is started without room for it, and by a sync before it leaves less free than the
     * guard keeps (as a sync cut short: the next one goes on). What the store no longer holds
     * is removed after what is new is copied, so a sync that follows an edit has none, and a
     * whole comparison none while the store is no larger than the mirror: a nearly full drive
     * would keep what the edit erased.
     */
    public static Result sync(Path storeRoot, Path mirror, RowCheck check, SpaceGuard guard) throws IOException {
        Path root = storeRoot.toAbsolutePath().normalize();
        Path target = mirror.toAbsolutePath().normalize();
        Path realRoot = root.toRealPath();
        Path realTarget = Files.exists(target) ? target.toRealPath() : target;
        if (realTarget.startsWith(realRoot) || realRoot.startsWith(realTarget)) {
            throw new IOException("A mirror must be outside the store, and the store outside it: " + target);
        }
        // Refused folders are refused before anything is written there.
        try (BackupStore store = BackupStore.openReadOnly(root)) {
            refuseOther(store.storeId(), target);
            if (guard != null && !Files.exists(target.resolve(BackupStore.DB_FILENAME))) {
                // Less what a first sync cut short left, which this one replaces.
                guard.checkRoomFor(Math.max(0, sizeOf(store) - leftover(target) - leftover(PrivateData.store(target))));
            }
        }
        // An edit cut short, first: the rows copied next may be part-way through it.
        syncRecord(root, target, true);
        // The private section first: a snapshot the main section's manifest lists names its private
        // snapshot, which must be in the mirror by then.
        Result result = new Result();
        Path privateStore = PrivateData.store(root);
        if (Files.exists(privateStore.resolve(BackupStore.DB_FILENAME))) {
            try (BackupStore part = BackupStore.openReadOnly(privateStore)) {
                result.add(syncOne(part, PrivateData.store(target), check, guard));
            }
        }
        try (BackupStore store = BackupStore.openReadOnly(root)) {
            Result main = syncOne(store, target, check, guard);
            result.add(main);
            result.created = main.created;
        }
        try {
            syncLocal(root, target, result);
        } catch (IOException | RuntimeException e) {
            result.localProblem = e.getMessage() != null ? e.getMessage() : e.toString();
        }
        // Last: the mirror's record of an edit cut short goes once the store has none.
        syncRecord(root, target, false);
        return result;
    }

    /** The size of a new mirror's database a sync cut short left unfinished (seed), or 0. */
    private static long leftover(Path mirror) throws IOException {
        Path unfinished = mirror.resolve(BackupStore.DB_FILENAME + ".mirroring");
        return Files.exists(unfinished) ? Files.size(unfinished) : 0;
    }

    /** About what a new mirror of the store takes: its databases without their free pages, and its snapshots. */
    private static long sizeOf(BackupStore store) throws IOException {
        long bytes = store.liveBytes();
        for (Path dir : new Path[] {store.snapshotsDir, store.payloadsDir}) {
            for (Listed file : files(dir).values()) {
                bytes += file.size;
            }
        }
        Path privateStore = PrivateData.store(store.root);
        if (!PrivateData.isPrivateStore(store.root) && Files.exists(privateStore.resolve(BackupStore.DB_FILENAME))) {
            try (BackupStore part = BackupStore.openReadOnly(privateStore)) {
                bytes += sizeOf(part);
            }
        }
        return bytes;
    }

    /**
     * The store's record of an edit cut short (private/unfinished-edit.json, edit.UnfinishedEdit),
     * in the mirror: copied if the store has one (first), removed if it has none (last).
     */
    private static void syncRecord(Path root, Path mirror, boolean first) throws IOException {
        Path record = PrivateData.dir(root).resolve(UNFINISHED_EDIT);
        Path theirs = PrivateData.dir(mirror).resolve(UNFINISHED_EDIT);
        if (Files.isRegularFile(record)) {
            if (first) {
                Files.createDirectories(theirs.getParent());
                Path tmp = theirs.resolveSibling(".mirror-" + UNFINISHED_EDIT + ".tmp");
                try {
                    Files.copy(record, tmp, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.NoSuchFileException e) {
                    return;  // the edit finished meanwhile
                }
                move(tmp, theirs);
            }
        } else if (!first) {
            Files.deleteIfExists(theirs);
        }
    }

    /** edit.UnfinishedEdit.FILE, in private/. */
    static final String UNFINISHED_EDIT = "unfinished-edit.json";

    /**
     * The store's logs (the files of private/logs, and of the status files under it those of
     * runs that failed, which the mod keeps for good) and its copy index, into the mirror's:
     * added to, copied or removed as the store's are. Under the mirror's write lock; skipped if
     * another holds it.
     */
    private static void syncLocal(Path root, Path mirror, Result result) throws IOException {
        try (Closeable lock = BackupStore.writeLock(mirror, false)) {
            if (lock == null) {
                return;  // another sync or check: the next sync copies them
            }
            Path logs = PrivateData.logsDir(root);
            Path mirrorLogs = PrivateData.logsDir(mirror);
            Map<String, Listed> source = files(logs);
            source.keySet().removeIf(name -> name.contains(".tmp"));  // a log being compressed
            Map<String, Listed> there = files(mirrorLogs);
            for (Map.Entry<String, Listed> e : source.entrySet()) {
                if (copyLocal(e.getValue(), mirrorLogs.resolve(e.getKey()), there.get(e.getKey()))) {
                    result.localFilesCopied++;
                }
            }
            for (Map.Entry<String, Listed> e : there.entrySet()) {
                if (!source.containsKey(e.getKey())) {
                    Files.deleteIfExists(e.getValue().path);  // compressed into a month's .gz, or a copy cut short
                }
            }
            // The status files of runs that failed, which the mod keeps for good (any status but
            // success, or unreadable); a success's is pruned, and a progress file lasts only a run.
            Path notify = logs.resolve(NOTIFY_DIR);
            Path mirrorNotify = mirrorLogs.resolve(NOTIFY_DIR);
            Map<String, Listed> failures = files(notify);
            Map<String, Listed> kept = files(mirrorNotify);
            failures.keySet().removeIf(name -> !name.startsWith(NOTIFY_PREFIX) || !name.endsWith(".json"));
            for (java.util.Iterator<Map.Entry<String, Listed>> it = failures.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Listed> e = it.next();
                Listed have = kept.get(e.getKey());
                boolean same = have != null && have.size == e.getValue().size && have.seconds == e.getValue().seconds;
                if (!same && succeeded(e.getValue().path)) {
                    it.remove();
                } else if (copyLocal(e.getValue(), mirrorNotify.resolve(e.getKey()), have)) {
                    result.localFilesCopied++;
                }
            }
            for (Map.Entry<String, Listed> e : kept.entrySet()) {
                if (!failures.containsKey(e.getKey())) {
                    Files.deleteIfExists(e.getValue().path);
                }
            }
            Path index = PrivateData.dir(root).resolve(PrivateData.COPY_INDEX);
            Path mirrorIndex = PrivateData.dir(mirror).resolve(PrivateData.COPY_INDEX);
            Listed have = listed(index);
            if (have == null) {
                Files.deleteIfExists(mirrorIndex);
            } else if (copyLocal(have, mirrorIndex, listed(mirrorIndex))) {
                result.localFilesCopied++;
            }
        }
    }

    /**
     * Brings dest up to the source file as listed (from): nothing if the same size and time;
     * the bytes added if dest is shorter and ends as the source does at that length (a log
     * appended to); otherwise copied whole. Returns whether anything was written.
     */
    private static boolean copyLocal(Listed from, Path dest, Listed have) throws IOException {
        if (have != null && have.size == from.size && have.seconds == from.seconds) {
            return false;
        }
        try {
            if (have != null && have.size > 0 && have.size < from.size && sameEnd(from.path, have.path, have.size)) {
                try (java.nio.channels.FileChannel in = java.nio.channels.FileChannel.open(from.path);
                     java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(dest, java.nio.file.StandardOpenOption.WRITE)) {
                    long at = have.size;
                    out.position(at);
                    while (at < from.size) {
                        long n = in.transferTo(at, from.size - at, out);
                        if (n <= 0) {
                            break;  // cut short since listed: the next sync copies it whole
                        }
                        at += n;
                    }
                }
                Files.setLastModifiedTime(dest, java.nio.file.attribute.FileTime.fromMillis(from.seconds * 1000));
                return true;
            }
            Files.createDirectories(dest.getParent());
            Path tmp = dest.resolveSibling(".mirror-" + dest.getFileName() + ".tmp");
            Files.copy(from.path, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.setLastModifiedTime(tmp, Files.getLastModifiedTime(from.path));
            move(tmp, dest);
            return true;
        } catch (java.nio.file.NoSuchFileException e) {
            return false;  // removed from the store since listed (a log compressed): the next sync follows
        }
    }

    /** Whether a and b hold the same bytes in the 4 KiB (or fewer) before length. */
    private static boolean sameEnd(Path a, Path b, long length) throws IOException {
        int n = (int) Math.min(4096, length);
        java.nio.ByteBuffer x = java.nio.ByteBuffer.allocate(n);
        java.nio.ByteBuffer y = java.nio.ByteBuffer.allocate(n);
        try (java.nio.channels.FileChannel ca = java.nio.channels.FileChannel.open(a);
             java.nio.channels.FileChannel cb = java.nio.channels.FileChannel.open(b)) {
            while (x.hasRemaining() && ca.read(x, length - n + x.position()) > 0) {
                // fill
            }
            while (y.hasRemaining() && cb.read(y, length - n + y.position()) > 0) {
                // fill
            }
        }
        return !x.hasRemaining() && !y.hasRemaining() && java.util.Arrays.equals(x.array(), y.array());
    }

    /** The folder in private/logs where the mods find a run's status and progress files. */
    static final String NOTIFY_DIR = "notify";
    /** A run's status file (dragonbackup_notify_&lt;time&gt;.json); progress files are named otherwise. */
    static final String NOTIFY_PREFIX = "dragonbackup_notify_";

    /** Whether a status file says its run succeeded, as the mod decides which to keep for good. */
    private static boolean succeeded(Path file) {
        try {
            return "success".equals(Json.parseObject(Files.readAllBytes(file)).get("status"));
        } catch (IOException | RuntimeException e) {
            return false;  // unreadable: kept, as the mod keeps it
        }
    }

    /** A regular file as files() lists it, or null if there is none. */
    private static Listed listed(Path file) throws IOException {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() ? new Listed(file, attrs) : null;
        } catch (java.nio.file.NoSuchFileException e) {
            return null;
        }
    }

    /**
     * Refuses a folder that is not this store's mirror and not missing or empty: another
     * store, another store's mirror, or other files.
     */
    private static void refuseOther(String id, Path mirror) throws IOException {
        if (id == null) {
            throw new IOException("The store has no identity yet (back it up once with this version first)");
        }
        Path db = mirror.resolve(BackupStore.DB_FILENAME);
        if (Files.exists(db)) {
            String of;
            try (BackupStore m = BackupStore.openReadOnly(mirror)) {
                of = m.meta(OF_KEY);
            }
            if (!id.equals(of)) {
                throw new IOException(of == null ? mirror + " holds a store that is not a mirror: not syncing into it"
                        : mirror + " mirrors another store (" + of + "), not this one (" + id + ")");
            }
        } else if (Files.isDirectory(mirror) && !PrivateData.isPrivateStore(mirror)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(mirror)) {
                for (Path p : ds) {
                    String name = p.getFileName().toString();
                    if (!name.equals(".DS_Store") && !name.equals("write.lock") && !name.equals("snapshots")
                            && !name.equals(PrivateData.DIR) && !name.startsWith(BackupStore.DB_FILENAME + ".mirroring")) {
                        throw new IOException(mirror + " holds other files (" + name + "): a mirror is made only in a missing or empty folder");
                    }
                }
            }
        }
    }

    private static Result syncOne(BackupStore store, Path mirror, RowCheck check, SpaceGuard guard) throws IOException {
        Result result = new Result();
        String id = store.storeId();
        refuseOther(id, mirror);
        boolean exists = Files.exists(mirror.resolve(BackupStore.DB_FILENAME));
        Files.createDirectories(mirror);
        Connection src = store.connection();
        try (Closeable lock = BackupStore.writeLock(mirror, false)) {
            if (lock == null) {
                throw new IOException("Another sync or check is using the mirror " + mirror + " (the next sync brings it up to date)");
            }
            // The snapshot files first: every one listed now has its rows in what is read after.
            List<String[]> fileCopies = new ArrayList<>();
            List<Path> fileDeletes = new ArrayList<>();
            planFiles(store.root, mirror, fileCopies, fileDeletes);
            java.util.TreeSet<Integer> missing = store.missingSnapshots();
            if (!missing.isEmpty()) {
                // The store lost manifests it never deleted: the mirror's copies are how they come back.
                fileDeletes.clear();
                result.missingKept.add((PrivateData.isPrivateStore(store.root) ? "private snapshot(s) " : "snapshot(s) ") + missing);
            }
            if (!exists) {
                result.seededBytes = seed(store, mirror, id);
                result.created = true;
            }
            src.setAutoCommit(false);  // one read transaction from here: the store as it is now
            try (BackupStore m = BackupStore.open(mirror)) {
                String of = m.meta(OF_KEY);
                if (!id.equals(of)) {
                    throw new IOException(of == null ? mirror + " holds a store that is not a mirror: not syncing into it"
                            : mirror + " mirrors another store (" + of + "), not this one (" + id + ")");
                }
                Connection dst = m.connection();
                java.util.TreeSet<Integer> mirrorHeld = m.heldSnapshots();
                Map<String, Object> state = state(m.meta(STATE_KEY));
                Object stateRowids = state.get("rowids");
                boolean whole = stateRowids == null || !String.valueOf(store.meta(CHANGE_KEY)).equals(String.valueOf(state.get("change")))
                        || !String.valueOf(store.meta("format_version")).equals(String.valueOf(state.get("format")));
                List<Table> tables = tables(src, dst);
                if (!whole && fileCopies.isEmpty() && fileDeletes.isEmpty() && meta(src, false).equals(meta(dst, false))
                        && !newerRows(src, tables, (Map<?, ?>) stateRowids)) {
                    return result;  // nothing to do: nothing written
                }
                result.whole = whole;
                m.secureDelete();  // what an edit erased must not stay in the mirror's file
                SpaceGuard room = whole && store.liveBytes() <= m.liveBytes() ? null : guard;
                copyMeta(src, dst, id);
                // Until the snapshot files are copied and removed: only those both hold.
                java.util.TreeSet<Integer> both = store.heldSnapshots();
                both.retainAll(mirrorHeld);
                setMeta(dst, BackupStore.SNAPSHOTS_KEY, BackupStore.formatRanges(both));
                Map<String, Long> highest = new LinkedHashMap<>();
                List<Runnable> deletes = new ArrayList<>();
                for (Table t : tables) {
                    highest.put(t.name, maxRowid(src, t.name));
                    if (whole) {
                        // After a recover, rows the store lacks are ones it lost: the mirror keeps them.
                        boolean keepGone = store.meta(RECOVERED_KEY) != null && store.meta(RECOVERED_KEY).equals(store.meta(CHANGE_KEY));
                        compareWhole(src, dst, t, result, deletes, store, check, keepGone, room);
                    } else {
                        Object since = ((Map<?, ?>) stateRowids).get(t.name);
                        copyNewer(src, dst, t, since instanceof Number ? ((Number) since).longValue() : -1, result, room);
                    }
                }
                dst.commit();
                if (room != null && !fileCopies.isEmpty()) {
                    room.checkNow();
                }
                applyFiles(fileCopies, fileDeletes, result);
                for (Runnable d : deletes) {
                    d.run();
                }
                setMeta(dst, BackupStore.SNAPSHOTS_KEY, store.meta(BackupStore.SNAPSHOTS_KEY));
                setMeta(dst, STATE_KEY, stateJson(store, highest));
                dst.commit();
                if (whole && result.rowsCopied + result.rowsDeleted > 0) {
                    m.finishErasure();  // and its space goes back to the drive
                }
            } catch (SQLException e) {
                throw new IOException("Mirror " + mirror + ": " + e.getMessage(), e);
            } catch (Sql e) {
                throw new IOException("Mirror " + mirror + ": " + e.getCause().getMessage(), e.getCause());
            }
        } catch (SQLException e) {
            throw new IOException("Mirror " + mirror + ": " + e.getMessage(), e);
        } finally {
            try {
                if (!src.getAutoCommit()) {
                    src.commit();  // ends the read
                    src.setAutoCommit(true);
                }
            } catch (SQLException ignored) {
                // nothing was open
            }
        }
        return result;
    }

    /**
     * What the mirror's last whole sync read of the store, per table the highest rowid (rows
     * above it came after), while the store has not changed in place since; else null (the
     * mirror is no longer comparable with the store row for row until the next sync).
     */
    public static Map<String, Long> syncedRowids(BackupStore mirror, BackupStore store) {
        Map<String, Object> state = state(mirror.meta(STATE_KEY));
        if (!(state.get("rowids") instanceof Map) || !String.valueOf(store.meta(CHANGE_KEY)).equals(String.valueOf(state.get("change")))) {
            return null;
        }
        Map<String, Long> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) state.get("rowids")).entrySet()) {
            if (e.getValue() instanceof Number) {
                out.put(String.valueOf(e.getKey()), ((Number) e.getValue()).longValue());
            }
        }
        return out;
    }

    private static String stateJson(BackupStore store, Map<String, Long> highest) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("change", store.meta(CHANGE_KEY));
        state.put("format", store.meta("format_version"));
        state.put("rowids", highest);
        state.put("synced_at", Instant.now().toString());
        return Json.write(state, false);
    }

    /**
     * A new mirror's database: the store's copied whole by SQLite (VACUUM INTO, one pass
     * written in order, beside its place), whose mirror it is recorded in it, then moved into
     * its place. Returns its size.
     */
    private static long seed(BackupStore store, Path mirror, String id) throws IOException {
        Path db = mirror.resolve(BackupStore.DB_FILENAME);
        Path tmp = mirror.resolve(BackupStore.DB_FILENAME + ".mirroring");
        Files.deleteIfExists(tmp);
        try {
            Map<String, Long> highest = new LinkedHashMap<>();
            for (Table t : tables(store.connection(), null)) {
                highest.put(t.name, maxRowid(store.connection(), t.name));
            }
            String state = stateJson(store, highest);
            store.vacuumInto(tmp);
            try (Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + tmp)) {
                setMeta(c, OF_KEY, id);
                setMeta(c, STATE_KEY, state);
                // None held until the sync has copied the snapshot files (and then the store's).
                setMeta(c, BackupStore.SNAPSHOTS_KEY, "");
            }
            long size = Files.size(tmp);
            move(tmp, db);
            return size;
        } catch (SQLException e) {
            Files.deleteIfExists(tmp);
            throw new IOException("Mirror " + mirror + ": " + e.getMessage(), e);
        }
    }

    /** store_meta (with a mirror's own keys, or without). */
    private static Map<String, String> meta(Connection c, boolean own) throws SQLException {
        Map<String, String> meta = new TreeMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT key, value FROM store_meta")) {
            while (rs.next()) {
                if (own || !OWN_KEYS.contains(rs.getString(1))) {
                    meta.put(rs.getString(1), rs.getString(2));
                }
            }
        }
        return meta;
    }

    /** Whether any table has rows numbered above what the last sync reached. */
    private static boolean newerRows(Connection src, List<Table> tables, Map<?, ?> since) throws SQLException {
        for (Table t : tables) {
            Object n = since.get(t.name);
            try (PreparedStatement ps = src.prepareStatement("SELECT 1 FROM " + quote(t.name) + " WHERE rowid > ? LIMIT 1")) {
                ps.setLong(1, n instanceof Number ? ((Number) n).longValue() : -1);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Makes a mirror a store of its own (a backup into it): it no longer names the store it
     * mirrored, whose syncs then refuse it as a store that is not a mirror.
     */
    public static void release(BackupStore mirror) {
        mirror.setMeta(OF_KEY, null);
        mirror.setMeta(STATE_KEY, null);
        mirror.setMeta(VERIFIED_KEY, null);
        mirror.setMeta(CHECK_KEY, null);
        mirror.flush();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> state(String json) {
        if (json == null) {
            return new LinkedHashMap<>();
        }
        try {
            Object v = Json.parse(json);
            return v instanceof Map ? (Map<String, Object>) v : new LinkedHashMap<>();
        } catch (IOException | RuntimeException e) {
            return new LinkedHashMap<>();
        }
    }

    private static void setMeta(Connection c, String key, String value) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(value == null ? "DELETE FROM store_meta WHERE key = ?"
                : "INSERT OR REPLACE INTO store_meta (key, value) VALUES (?, ?)")) {
            ps.setString(1, key);
            if (value != null) {
                ps.setString(2, value);
            }
            ps.executeUpdate();
        }
    }

    /** The store's store_meta, as the mirror's (its own keys kept), and whose mirror it is. */
    private static void copyMeta(Connection src, Connection dst, String id) throws SQLException {
        Map<String, String> meta = meta(src, true);
        List<String> stale = new ArrayList<>();
        try (Statement st = dst.createStatement(); ResultSet rs = st.executeQuery("SELECT key FROM store_meta")) {
            while (rs.next()) {
                if (!meta.containsKey(rs.getString(1)) && !OWN_KEYS.contains(rs.getString(1))) {
                    stale.add(rs.getString(1));
                }
            }
        }
        for (String k : stale) {
            setMeta(dst, k, null);
        }
        for (Map.Entry<String, String> e : meta.entrySet()) {
            if (!OWN_KEYS.contains(e.getKey())) {
                setMeta(dst, e.getKey(), e.getValue());
            }
        }
        setMeta(dst, OF_KEY, id);
    }

    private static final class Table {
        final String name;
        final List<String> columns = new ArrayList<>();
        /** Indexes into columns of the primary key's columns, in key order. */
        final List<Integer> key = new ArrayList<>();

        Table(String name) {
            this.name = name;
        }

        String columnList() {
            return String.join(", ", columns);
        }

        String keyList() {
            List<String> k = new ArrayList<>();
            for (int i : key) {
                k.add(columns.get(i));
            }
            return k.isEmpty() ? "rowid" : String.join(", ", k);
        }
    }

    /** The store's tables but store_meta (made in the mirror if missing, as in the store). */
    private static List<Table> tables(Connection src, Connection dst) throws SQLException {
        List<Table> out = new ArrayList<>();
        Map<String, String> sql = new LinkedHashMap<>();
        try (Statement st = src.createStatement();
             ResultSet rs = st.executeQuery("SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' "
                     + "AND name != 'store_meta' ORDER BY name")) {
            while (rs.next()) {
                sql.put(rs.getString(1), rs.getString(2));
            }
        }
        for (Map.Entry<String, String> e : sql.entrySet()) {
            if (dst == null) {
                out.add(new Table(e.getKey()));
                continue;
            }
            boolean missing;
            try (PreparedStatement ps = dst.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
                ps.setString(1, e.getKey());
                try (ResultSet rs = ps.executeQuery()) {
                    missing = !rs.next();
                }
            }
            if (missing) {
                try (Statement st = dst.createStatement()) {
                    st.execute(e.getValue());
                }
            }
            Table t = new Table(e.getKey());
            TreeMap<Integer, Integer> keyOrder = new TreeMap<>();
            try (Statement st = src.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(" + quote(t.name) + ")")) {
                while (rs.next()) {
                    t.columns.add(quote(rs.getString("name")));
                    int pk = rs.getInt("pk");
                    if (pk > 0) {
                        keyOrder.put(pk, t.columns.size() - 1);
                    }
                }
            }
            t.key.addAll(keyOrder.values());
            out.add(t);
        }
        return out;
    }

    private static String quote(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private static long maxRowid(Connection c, String table) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT max(rowid) FROM " + quote(table))) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /** A batch of writes to the mirror, committed every so many rows or bytes. */
    private static final class Writer {
        final Connection dst;
        int rows;
        long bytes;

        /** Looked at before each batch (what a sync adds), or null. */
        final SpaceGuard guard;

        Writer(Connection dst, SpaceGuard guard) {
            this.dst = dst;
            this.guard = guard;
        }

        void wrote(Object[] row) throws SQLException {
            if (rows == 0 && guard != null) {
                guard.checkNow();
            }
            rows++;
            for (Object v : row) {
                if (v instanceof byte[]) {
                    bytes += ((byte[]) v).length;
                }
            }
            if (rows >= BATCH_ROWS || bytes >= BATCH_BYTES) {
                dst.commit();
                rows = 0;
                bytes = 0;
            }
        }
    }

    private static Object[] row(ResultSet rs, int columns, int offset) throws SQLException {
        Object[] row = new Object[columns];
        for (int i = 0; i < columns; i++) {
            Object v = rs.getObject(i + 1 + offset);
            row[i] = v instanceof Integer ? Long.valueOf((Integer) v) : v;
        }
        return row;
    }

    private static void put(PreparedStatement insert, Object[] row) throws SQLException {
        for (int i = 0; i < row.length; i++) {
            if (row[i] instanceof byte[]) {
                insert.setBytes(i + 1, (byte[]) row[i]);
            } else {
                insert.setObject(i + 1, row[i]);
            }
        }
        insert.executeUpdate();
    }

    private static PreparedStatement insertStatement(Connection dst, Table t) throws SQLException {
        String marks = String.join(", ", java.util.Collections.nCopies(t.columns.size(), "?"));
        return dst.prepareStatement("INSERT OR REPLACE INTO " + quote(t.name) + " (" + t.columnList() + ") VALUES (" + marks + ")");
    }

    /** Rows the store wrote since the last sync: those numbered above the highest it had then. */
    private static void copyNewer(Connection src, Connection dst, Table t, long since, Result result, SpaceGuard guard) throws SQLException {
        Writer w = new Writer(dst, guard);
        try (PreparedStatement select = src.prepareStatement("SELECT " + t.columnList() + " FROM " + quote(t.name)
                + " WHERE rowid > ? ORDER BY rowid");
             PreparedStatement insert = insertStatement(dst, t)) {
            select.setLong(1, since);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    Object[] row = row(rs, t.columns.size(), 0);
                    put(insert, row);
                    result.rowsCopied++;
                    w.wrote(row);
                }
            }
        }
    }

    /**
     * Every row of both, in key order: what the mirror lacks or holds otherwise is copied now;
     * what the store no longer has is deleted later (deletes), after the snapshot files.
     */
    private static void compareWhole(Connection src, Connection dst, Table t, Result result, List<Runnable> deletes,
                                     BackupStore store, RowCheck check, boolean keepGone, SpaceGuard guard) throws SQLException {
        String select = "SELECT " + t.columnList() + " FROM " + quote(t.name) + " ORDER BY " + t.keyList();
        List<Object[]> copy = new ArrayList<>();
        List<Object[]> changed = new ArrayList<>();
        List<Object[]> gone = new ArrayList<>();
        // First only compared (keys noted), then written: a table is not written while read.
        try (Statement s1 = src.createStatement(); Statement s2 = dst.createStatement();
             ResultSet a = s1.executeQuery(select); ResultSet b = s2.executeQuery(select)) {
            Object[] x = a.next() ? row(a, t.columns.size(), 0) : null;
            Object[] y = b.next() ? row(b, t.columns.size(), 0) : null;
            while (x != null || y != null) {
                int c = x == null ? 1 : y == null ? -1 : compareKeys(t, x, y);
                if (c < 0) {
                    copy.add(keyOf(t, x));
                } else if (c == 0 && !sameRow(x, y)) {
                    changed.add(keyOf(t, x));
                } else if (c > 0) {
                    if (keepGone) {
                        result.rowsKept++;
                    } else {
                        gone.add(keyOf(t, y));
                    }
                }
                if (c <= 0) {
                    x = a.next() ? row(a, t.columns.size(), 0) : null;
                }
                if (c >= 0) {
                    y = b.next() ? row(b, t.columns.size(), 0) : null;
                }
            }
        }
        // A row changed in place: an edit's, or damage in the store or in the mirror. Copied
        // unless the store's fails its check, so damage in the store never replaces a sound copy.
        for (Object[] key : changed) {
            String problem = null;
            Object[] x = check == null ? null : readRow(src, t, key);
            if (x != null) {
                Map<String, Object> named = new LinkedHashMap<>();
                for (int i = 0; i < t.columns.size(); i++) {
                    String c = t.columns.get(i);  // quoted for SQL
                    named.put(c.length() > 1 && c.startsWith("\"") && c.endsWith("\"") ? c.substring(1, c.length() - 1).replace("\"\"", "\"") : c, x[i]);
                }
                if (named.containsKey("region_id")) {  // and the path its rows are stored under
                    try (PreparedStatement ps = src.prepareStatement("SELECT path FROM regions WHERE region_id = ?")) {
                        ps.setObject(1, named.get("region_id"));
                        try (ResultSet rs = ps.executeQuery()) {
                            named.put("region_path", rs.next() ? rs.getString(1) : null);
                        }
                    }
                }
                problem = check.problem(store, t.name, named);
            }
            if (problem == null) {
                copy.add(key);
            } else {
                result.storeDamaged.add(problem);
            }
        }
        String where = where(t);
        if (!copy.isEmpty()) {
            Writer w = new Writer(dst, guard);
            try (PreparedStatement one = src.prepareStatement("SELECT " + t.columnList() + " FROM " + quote(t.name) + " WHERE " + where);
                 PreparedStatement insert = insertStatement(dst, t)) {
                for (Object[] k : copy) {
                    for (int i = 0; i < k.length; i++) {
                        one.setObject(i + 1, k[i]);
                    }
                    try (ResultSet rs = one.executeQuery()) {
                        if (rs.next()) {
                            Object[] x = row(rs, t.columns.size(), 0);
                            put(insert, x);
                            result.rowsCopied++;
                            w.wrote(x);
                        }
                    }
                }
            }
        }
        if (!gone.isEmpty()) {
            String sql = "DELETE FROM " + quote(t.name) + " WHERE " + where;
            deletes.add(() -> {
                try (PreparedStatement del = dst.prepareStatement(sql)) {
                    Writer dw = new Writer(dst, null);
                    for (Object[] k : gone) {
                        put(del, k);
                        result.rowsDeleted++;
                        dw.wrote(k);
                    }
                    dst.commit();
                } catch (SQLException e) {
                    throw new Sql(e);
                }
            });
        }
    }

    /** An SQLException from a delete run after the files (Runnable). */
    private static final class Sql extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Sql(SQLException e) {
            super(e);
        }
    }

    /** The row with these key columns, or null. */
    private static Object[] readRow(Connection c, Table t, Object[] key) throws SQLException {
        try (PreparedStatement one = c.prepareStatement("SELECT " + t.columnList() + " FROM " + quote(t.name) + " WHERE " + where(t))) {
            for (int i = 0; i < key.length; i++) {
                if (key[i] instanceof byte[]) {
                    one.setBytes(i + 1, (byte[]) key[i]);
                } else {
                    one.setObject(i + 1, key[i]);
                }
            }
            try (ResultSet rs = one.executeQuery()) {
                return rs.next() ? row(rs, t.columns.size(), 0) : null;
            }
        }
    }

    /** The primary key's columns, each "= ?" (rowid for a table without one). */
    private static String where(Table t) {
        if (t.key.isEmpty()) {
            return "rowid = ?";
        }
        List<String> where = new ArrayList<>();
        for (int i : t.key) {
            where.add(t.columns.get(i) + " = ?");
        }
        return String.join(" AND ", where);
    }

    private static Object[] keyOf(Table t, Object[] row) {
        Object[] k = new Object[t.key.size()];
        for (int i = 0; i < k.length; i++) {
            k[i] = row[t.key.get(i)];
        }
        return k;
    }

    private static int compareKeys(Table t, Object[] x, Object[] y) {
        for (int i : t.key) {
            int c = compareValues(x[i], y[i]);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    /** SQLite's order: NULL, numbers, text (BINARY: UTF-8 bytes), blobs. */
    static int compareValues(Object a, Object b) {
        int ra = rank(a);
        int rb = rank(b);
        if (ra != rb) {
            return Integer.compare(ra, rb);
        }
        switch (ra) {
            case 0:
                return 0;
            case 1:
                return a instanceof Long && b instanceof Long ? Long.compare((Long) a, (Long) b)
                        : Double.compare(((Number) a).doubleValue(), ((Number) b).doubleValue());
            case 2:
                return compareBytes(((String) a).getBytes(StandardCharsets.UTF_8), ((String) b).getBytes(StandardCharsets.UTF_8));
            default:
                return compareBytes((byte[]) a, (byte[]) b);
        }
    }

    private static int rank(Object v) {
        return v == null ? 0 : v instanceof Number ? 1 : v instanceof String ? 2 : 3;
    }

    private static int compareBytes(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int c = Integer.compare(a[i] & 0xFF, b[i] & 0xFF);
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.length, b.length);
    }

    private static boolean sameRow(Object[] x, Object[] y) {
        for (int i = 0; i < x.length; i++) {
            if (x[i] instanceof byte[] && y[i] instanceof byte[]) {
                if (!Arrays.equals((byte[]) x[i], (byte[]) y[i])) {
                    return false;
                }
            } else if (compareValues(x[i], y[i]) != 0 || rank(x[i]) != rank(y[i])) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ repairing the store

    /**
     * Puts back in a store what a damaged version of it is made of, from a mirror in which that
     * version is sound (the caller checked it there, and holds the store's write lock): each
     * row whose data differs while everything else it records, its hash too, is the same. ref:
     * a version as RollingCheck names it. Returns how many rows were replaced; whether that
     * mended the version is for the caller to check.
     */
    public static int repairFrom(BackupStore store, BackupStore mirror, String[] ref) throws IOException {
        try {
            Map<String, Table> tables = new LinkedHashMap<>();
            for (Table t : tables(store.connection(), mirror.connection())) {
                tables.put(t.name, t);
            }
            long version = Long.parseLong(ref[ref.length - 1]);
            if (ref[0].equals("file")) {
                Table files = tables.get("files");
                int rows = repairRow(store, mirror, files, ref[1], version);
                try (PreparedStatement ps = mirror.connection().prepareStatement(
                        "SELECT data, parts, encoding, is_diff FROM files WHERE path = ? AND version = ?")) {
                    ps.setString(1, ref[1]);
                    ps.setLong(2, version);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next() || rs.getInt(4) != 0) {
                            return rows;
                        }
                        byte[] data = rs.getBytes(1);
                        if (rs.getInt(2) != 0) {
                            for (int i = 0; i + 16 <= data.length; i += 16) {
                                rows += repairRow(store, mirror, tables.get("file_parts"), (Object) Arrays.copyOfRange(data, i, i + 16));
                            }
                        } else if (rs.getInt(3) == FileEncoding.JAR) {
                            for (int group : JarGroups.needed(mirror, data)) {
                                rows += repairRow(store, mirror, tables.get("jar_groups"), (long) group);
                            }
                        }
                    }
                }
                return rows;
            }
            Long region = regionId(store, ref[1]);
            if (region == null || !region.equals(regionId(mirror, ref[1]))) {
                return 0;
            }
            if (ref[0].equals("chunk")) {
                return repairRow(store, mirror, tables.get("chunks"), region, Long.parseLong(ref[2]), Long.parseLong(ref[3]), version);
            }
            // These rows record no hash: only from a mirror the store has not changed in place since.
            return syncedRowids(mirror, store) == null ? 0 : repairRow(store, mirror, tables.get(ref[0]), region, version);
        } catch (SQLException e) {
            throw new IOException("Could not repair the store from its mirror: " + e.getMessage(), e);
        }
    }

    private static Long regionId(BackupStore store, String path) throws SQLException {
        try (PreparedStatement ps = store.connection().prepareStatement("SELECT region_id FROM regions WHERE path = ?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    /** The mirror's data in place of the store's in the row with this key (in the key's order), if that is all that differs: 1, else 0. */
    private static int repairRow(BackupStore store, BackupStore mirror, Table t, Object... key) throws SQLException {
        Object[] theirs = readRow(mirror.connection(), t, key);
        Object[] ours = readRow(store.connection(), t, key);
        if (theirs == null || ours == null || sameRow(ours, theirs)) {
            return 0;
        }
        int data = t.columns.indexOf(quote("data"));
        byte[] sound = (byte[]) theirs[data];
        Object[] otherwise = ours.clone();
        otherwise[data] = sound;
        int meta = t.name.equals("jar_groups") ? t.columns.indexOf(quote("meta")) : -1;  // (the group's hash covers both)
        if (meta >= 0) {
            otherwise[meta] = theirs[meta];
        }
        if (!sameRow(otherwise, theirs)) {
            return 0;  // another version of it: an edit since
        }
        try (PreparedStatement ps = store.connection().prepareStatement("UPDATE " + quote(t.name) + " SET data = ?"
                + (meta >= 0 ? ", meta = ?" : "") + " WHERE " + where(t))) {
            int at = 1;
            ps.setBytes(at++, sound);
            if (meta >= 0) {
                ps.setBytes(at++, (byte[]) theirs[meta]);
            }
            for (Object k : key) {
                if (k instanceof byte[]) {
                    ps.setBytes(at++, (byte[]) k);
                } else {
                    ps.setObject(at++, k);
                }
            }
            ps.executeUpdate();
        }
        store.wroteRow();
        return 1;
    }

    // ------------------------------------------------------------------ snapshot files

    /**
     * The folders of snapshot files a sync copies (relative to the store), in the order they
     * are copied: what a manifest needs (its payload, its private values) before the manifest,
     * whose arrival lists the snapshot. Removed in the opposite order.
     */
    private static final String[] FILE_DIRS = {"snapshots/payloads", PrivateData.DIR + "/snapshots", "snapshots"};

    /**
     * The snapshot files to copy ({from, to}: new and changed ones) and to remove (those the
     * store no longer has). A file is the same if its size and modification time (to the
     * second) are: a copy takes its source's time. Each side is listed once, a file's size and
     * time read with it (one call each: a network mirror pays for every one).
     */
    private static void planFiles(Path root, Path mirror, List<String[]> copies, List<Path> deletes) throws IOException {
        List<List<Path>> removals = new ArrayList<>();
        for (String dir : FILE_DIRS) {
            List<Path> removed = new ArrayList<>();
            removals.add(0, removed);
            Path to = mirror.resolve(dir);
            Map<String, Listed> source = files(root.resolve(dir));
            Map<String, Listed> there = files(to);
            for (Map.Entry<String, Listed> e : source.entrySet()) {
                Listed have = there.get(e.getKey());
                if (have == null || have.size != e.getValue().size || have.seconds != e.getValue().seconds) {
                    copies.add(new String[]{e.getValue().path.toString(), to.resolve(e.getKey()).toString()});
                }
            }
            for (Map.Entry<String, Listed> e : there.entrySet()) {
                if (!source.containsKey(e.getKey())) {
                    removed.add(e.getValue().path);
                }
            }
        }
        for (List<Path> removed : removals) {
            deletes.addAll(removed);
        }
    }

    /**
     * The mirror's snapshot files (its private section's too) compared byte for byte with the
     * store's, each one both have and a sync takes as the same (size and time): those differ
     * only by damage on one side. Whichever side still reads cleanly wins: a mirror's file
     * that does not is replaced by the store's that does, and a store's that does not by the
     * mirror's (unless the store is being written: reported then); both readable yet different, or both unreadable, are reported and left alone. The logs (with the
     * status files of runs that failed) and the copy index the same way (compareLocal).
     * Returns what it found, one line each; call it holding the mirror's write lock.
     */
    public static List<String> compareFiles(Path storeRoot, Path mirror) throws IOException {
        List<String> out = new ArrayList<>();
        compareFilesOf(storeRoot, mirror, out);
        Path privateStore = PrivateData.store(storeRoot);
        if (Files.isDirectory(privateStore)) {
            compareFilesOf(privateStore, PrivateData.store(mirror), out);
        }
        compareLocal(storeRoot, mirror, out);
        return out;
    }

    /**
     * compareFiles for the logs, the failed runs' status files and the copy index, which record
     * no hash: a mirror's copy that does not read cleanly is replaced by the store's that does;
     * one that differs while both read (or neither does) is reported and left as it is on
     * both sides, as nothing says which is sound.
     */
    private static void compareLocal(Path storeRoot, Path mirror, List<String> out) throws IOException {
        Path logs = PrivateData.logsDir(storeRoot);
        Path mirrorLogs = PrivateData.logsDir(mirror);
        Map<String, Listed[]> pairs = new TreeMap<>();
        pair(pairs, PrivateData.DIR + "/logs/", files(logs), files(mirrorLogs));
        pair(pairs, PrivateData.DIR + "/logs/" + NOTIFY_DIR + "/", files(logs.resolve(NOTIFY_DIR)), files(mirrorLogs.resolve(NOTIFY_DIR)));
        Listed index = listed(PrivateData.dir(storeRoot).resolve(PrivateData.COPY_INDEX));
        Listed mirrorIndex = listed(PrivateData.dir(mirror).resolve(PrivateData.COPY_INDEX));
        if (index != null && mirrorIndex != null) {
            pairs.put(PrivateData.DIR + "/" + PrivateData.COPY_INDEX, new Listed[]{index, mirrorIndex});
        }
        for (Map.Entry<String, Listed[]> e : pairs.entrySet()) {
            Listed source = e.getValue()[0];
            Listed have = e.getValue()[1];
            if (source.size != have.size || source.seconds != have.seconds || sameBytes(source.path, have.path)) {
                continue;  // changed since the last sync (the next copies it), or the same
            }
            boolean storeReads = readsCleanly(source.path);
            boolean mirrorReads = readsCleanly(have.path);
            if (storeReads && !mirrorReads) {
                Path tmp = have.path.resolveSibling(".mirror-" + have.path.getFileName() + ".tmp");
                Files.copy(source.path, tmp, StandardCopyOption.REPLACE_EXISTING);
                Files.setLastModifiedTime(tmp, Files.getLastModifiedTime(source.path));
                move(tmp, have.path);
                out.add(e.getKey() + ": damaged in the mirror, replaced by the store's");
            } else if (!storeReads && mirrorReads) {
                out.add(e.getKey() + ": damaged in the store (the mirror keeps its sound copy)");
            } else {
                out.add(e.getKey() + ": differs from the store's, and " + (storeReads ? "both read" : "neither reads")
                        + " cleanly: left as it is on both sides");
            }
        }
    }

    private static void pair(Map<String, Listed[]> pairs, String prefix, Map<String, Listed> source, Map<String, Listed> there) {
        for (Map.Entry<String, Listed> e : source.entrySet()) {
            Listed have = there.get(e.getKey());
            if (have != null && !e.getKey().contains(".tmp")) {
                pairs.put(prefix + e.getKey(), new Listed[]{e.getValue(), have});
            }
        }
    }

    private static void compareFilesOf(Path root, Path mirror, List<String> out) throws IOException {
        for (String dir : FILE_DIRS) {
            Map<String, Listed> theirs = files(root.resolve(dir));
            for (Map.Entry<String, Listed> e : files(mirror.resolve(dir)).entrySet()) {
                Listed have = e.getValue();
                Listed source = theirs.get(e.getKey());
                if (source == null || source.size != have.size || source.seconds != have.seconds || sameBytes(source.path, have.path)) {
                    continue;  // only in one, or changed since the last sync (the next copies it), or the same
                }
                String name = dir + "/" + e.getKey();
                boolean storeReads = readsCleanly(source.path);
                boolean mirrorReads = readsCleanly(have.path);
                if (storeReads && !mirrorReads) {
                    Path tmp = have.path.resolveSibling(".mirror-" + e.getKey() + ".tmp");
                    Files.copy(source.path, tmp, StandardCopyOption.REPLACE_EXISTING);
                    Files.setLastModifiedTime(tmp, Files.getLastModifiedTime(source.path));
                    move(tmp, have.path);
                    out.add(name + ": damaged in the mirror, replaced by the store's");
                } else if (!storeReads && mirrorReads) {
                    out.add(name + (replaceDamaged(root, source, have) ? ": damaged in the store, replaced by the mirror's"
                            : ": damaged in the store (the mirror keeps its sound copy)"));
                } else {
                    out.add(name + ": differs from the store's, and " + (storeReads ? "both read" : "neither reads")
                            + " cleanly: left as it is on both sides");
                }
            }
        }
    }

    /** The mirror's sound snapshot file in place of the store's damaged one; false if the store is being written or it cannot be. */
    private static boolean replaceDamaged(Path root, Listed damaged, Listed sound) {
        try (Closeable lock = BackupStore.writeLock(PrivateData.isPrivateStore(root) ? root.getParent().getParent() : root, false)) {
            Listed now = lock == null ? null : listed(damaged.path);
            if (now == null || now.size != damaged.size || now.seconds != damaged.seconds) {
                return false;
            }
            Path tmp = damaged.path.resolveSibling(".mirror-" + damaged.path.getFileName() + ".tmp");
            Files.copy(sound.path, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.setLastModifiedTime(tmp, Files.getLastModifiedTime(damaged.path));
            move(tmp, damaged.path);
            return true;
        } catch (IOException | RuntimeException e) {
            Log.warning("A damaged snapshot file could not be replaced by the mirror's: " + e.getMessage());
            return false;
        }
    }

    private static boolean sameBytes(Path a, Path b) throws IOException {
        try (java.io.InputStream x = new java.io.BufferedInputStream(Files.newInputStream(a), 1 << 16);
             java.io.InputStream y = new java.io.BufferedInputStream(Files.newInputStream(b), 1 << 16)) {
            byte[] bx = new byte[1 << 16];
            byte[] by = new byte[1 << 16];
            while (true) {
                int nx = fill(x, bx);
                int ny = fill(y, by);
                if (nx != ny) {
                    return false;
                }
                for (int i = 0; i < nx; i++) {
                    if (bx[i] != by[i]) {
                        return false;
                    }
                }
                if (nx < bx.length) {
                    return true;
                }
            }
        }
    }

    /** Reads into buf until it is full or the stream ends; returns how many bytes. */
    private static int fill(java.io.InputStream in, byte[] buf) throws IOException {
        int n = 0;
        while (n < buf.length) {
            int r = in.read(buf, n, buf.length - n);
            if (r < 0) {
                break;
            }
            n += r;
        }
        return n;
    }

    /** Whether a snapshot file reads: a .gz one to its end (its CRC checked), a .json one parsed. */
    static boolean readsCleanly(Path file) {
        String name = file.getFileName().toString();
        try {
            if (name.endsWith(".gz")) {
                try (java.io.InputStream in = new java.util.zip.GZIPInputStream(Files.newInputStream(file), 1 << 16)) {
                    byte[] buf = new byte[1 << 16];
                    while (in.read(buf) >= 0) {
                        // to the end: the trailer's CRC and length are checked there
                    }
                }
                return true;
            }
            if (name.endsWith(".json")) {
                Json.parseObject(Files.readAllBytes(file));
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Copies (each written beside its place, then moved into it), then removals. */
    private static void applyFiles(List<String[]> copies, List<Path> deletes, Result result) throws IOException {
        for (String[] c : copies) {
            Path from = java.nio.file.Paths.get(c[0]);
            Path dest = java.nio.file.Paths.get(c[1]);
            Files.createDirectories(dest.getParent());
            Path tmp = dest.resolveSibling(".mirror-" + dest.getFileName() + ".tmp");
            try {
                Files.copy(from, tmp, StandardCopyOption.REPLACE_EXISTING);
                Files.setLastModifiedTime(tmp, Files.getLastModifiedTime(from));
            } catch (java.nio.file.NoSuchFileException e) {
                Files.deleteIfExists(tmp);  // deleted from the store since it was listed: the next sync removes it here
                continue;
            }
            move(tmp, dest);
            result.filesCopied++;
        }
        for (Path d : deletes) {
            Files.deleteIfExists(d);
            if (!d.getFileName().toString().startsWith(".mirror-")) {
                result.filesDeleted++;
            }
        }
    }

    /**
     * Into its place, not flushed (a mirror is secondary: one cut short by a crash is set
     * right by the next sync, which compares files by size and time, and rows by what the
     * last whole sync recorded).
     */
    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** A snapshot file as listed: its size and modification time (whole seconds). */
    private static final class Listed {
        final Path path;
        final long size;
        final long seconds;

        Listed(Path path, BasicFileAttributes attrs) {
            this.path = path;
            this.size = attrs.size();
            this.seconds = attrs.lastModifiedTime().toMillis() / 1000;
        }
    }

    private static Map<String, Listed> files(Path dir) throws IOException {
        Map<String, Listed> out = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                String name = p.getFileName().toString();
                if (name.equals(".DS_Store") || name.startsWith("._")) {
                    continue;
                }
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (java.nio.file.NoSuchFileException e) {
                    continue;  // removed since listed
                }
                if (attrs.isRegularFile()) {
                    out.put(name, new Listed(p, attrs));
                }
            }
        }
        return out;
    }
}
