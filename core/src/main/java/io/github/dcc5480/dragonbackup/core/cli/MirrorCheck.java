package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.snapshot.RollingCheck;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.MirrorSync;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A mirror's rolling check (mod-mirror --check-every N), after each sync: an Nth of the mirror
 * checked each time, so that it is all checked once every N syncs, as the rolling read reads
 * a world's files again an Nth at each backup. Two cursors go through it, each its own Nth of
 * the pass: the stored data, and the private section's. Each slice (RollingCheck) takes whole
 * region files and files, by stored bytes: every stored version rebuilt and checked against
 * its recorded hash, and the index compared with the store's, so that a version the store
 * holds is neither missing nor recorded otherwise (no manifests needed). New data is checked
 * as its cursor reaches it, as is data changed in place: within a pass. A cursor that reaches
 * the end waits for the other; then the pass is done ({@link MirrorSync#VERIFIED_KEY}), and
 * the next slice starts a new one by comparing the snapshot files, logs and copy index with
 * the store's (MirrorSync.compareFiles).
 *
 * <p>A slice that finds damage clears the mirror's sync state, so the next sync compares it
 * whole and copies the store's sound rows over it (each checked by its hash first); the slice
 * after that checks those keys again first, once. The first failing version is checked in the
 * store too, to say whether the store's copy is sound. State: {@link MirrorSync#CHECK_KEY} in
 * the mirror.
 */
final class MirrorCheck {
    private static final String ROWS = "rows";
    private static final String PRIVATE_ROWS = "private_rows";
    private static final String PASS = "pass";
    private static final String RECHECK = "recheck";

    /** What one slice did and found. */
    static final class Outcome {
        /** One line per problem found, then (if any) a last line: what is done about them. */
        final List<String> problems = new ArrayList<>();
        /** The snapshot files, logs and copy index that differed from the store's (at the start of a pass). */
        final List<String> fileNotes = new ArrayList<>();
        /** A pass ended (true if nothing was found in it), or this slice found damage (false); else null. */
        Boolean verified;
        /** What this slice checked, or null if nothing. */
        String checked;
    }

    private MirrorCheck() {
    }

    /** One slice of the mirror's check, an every-th of it; null if another sync or check holds it. */
    static Outcome run(Path store, Path mirror, int every, int threads) throws IOException {
        try (Closeable lock = BackupStore.writeLock(mirror, false)) {
            if (lock == null) {
                return null;
            }
            Outcome out = new Outcome();
            Instant now = Instant.now();
            Map<String, Object> state;
            List<String> problems = new ArrayList<>();
            String[] firstBad = null;
            Boolean storeSound = null;
            Map<String, Object> recheckNext = new LinkedHashMap<>();
            List<String> done = new ArrayList<>();
            long bytes = 0;
            int keys = 0;
            try (BackupStore m = BackupStore.openReadOnly(mirror); BackupStore s = BackupStore.openReadOnly(store)) {
                state = parse(m.meta(MirrorSync.CHECK_KEY));
                if (!(state.get(PASS) instanceof Map)) {
                    Map<String, Object> pass = new LinkedHashMap<>();
                    pass.put("started", now.toString());
                    pass.put("problems", 0);
                    state.put(PASS, pass);
                    state.remove(ROWS);
                    state.remove(PRIVATE_ROWS);
                    try {
                        out.fileNotes.addAll(MirrorSync.compareFiles(store, mirror));
                    } catch (IOException | RuntimeException e) {
                        out.fileNotes.add("its snapshot files could not be compared with the store's: " + e.getMessage());
                    }
                }
                Map<String, Object> recheck = map(state.remove(RECHECK));
                // The stored data, the main section's and the private section's.
                for (String section : new String[]{ROWS, PRIVATE_ROWS}) {
                    Map<String, Object> cursor = map(state.get(section));
                    state.put(section, cursor);
                    boolean isPrivate = section.equals(PRIVATE_ROWS);
                    boolean mirrorHas = !isPrivate || Files.isDirectory(PrivateData.store(mirror));
                    boolean storeHas = !isPrivate || Files.isDirectory(PrivateData.store(store));
                    if (!mirrorHas) {
                        if (storeHas && !Boolean.TRUE.equals(cursor.get("done"))) {
                            problems.add("private: the mirror has no private section, and the store has one");
                        }
                        cursor.put("done", true);
                        continue;
                    }
                    List<String> again = strings(recheck.get(section));
                    if (Boolean.TRUE.equals(cursor.get("done")) && again.isEmpty()) {
                        continue;
                    }
                    BackupStore mp = isPrivate ? PrivateData.openReadOnly(m) : m;
                    BackupStore sp = null;
                    try {
                        sp = !storeHas ? null : isPrivate ? PrivateData.openReadOnly(s) : s;
                        // Compared with the rows the sync read of the store (a backup may have
                        // added more since); not at all if the store has changed in place since.
                        Map<String, Long> upTo = sp == null ? null : MirrorSync.syncedRowids(mp, sp);
                        double budget = Boolean.TRUE.equals(cursor.get("done")) ? 0 : Math.ceil((double) mp.usedDatabaseBytes() / every);
                        RollingCheck.Slice slice = RollingCheck.check(mp, upTo == null ? null : sp, upTo, RollingCheck.keys(mp, upTo == null ? null : sp),
                                (String) cursor.get("after"), budget, again, threads);
                        if (!Boolean.TRUE.equals(cursor.get("done"))) {
                            if (slice.last != null) {
                                cursor.put("after", slice.last);
                            }
                            if (slice.reachedEnd) {
                                cursor.put("done", true);
                            }
                        }
                        bytes += slice.bytes;
                        keys += slice.keys.size();
                        for (String p : slice.problems) {
                            problems.add(isPrivate ? "private: " + p : p);
                        }
                        // Checked again after the next sync, unless this was the check again.
                        List<String> next = new ArrayList<>();
                        for (String k : slice.damagedKeys) {
                            if (!again.contains(k) && next.size() < 64) {
                                next.add(k);
                            }
                        }
                        if (!next.isEmpty()) {
                            recheckNext.put(section, next);
                        }
                        if (firstBad == null && slice.first != null) {
                            firstBad = slice.first;
                            // Is the store's copy sound? (No store section: it has none.)
                            try {
                                storeSound = sp != null && RollingCheck.problemIn(sp, firstBad) == null;
                            } catch (RuntimeException e) {
                                storeSound = false;
                            }
                        }
                    } finally {
                        if (isPrivate) {
                            mp.close();
                            if (sp != null) {
                                sp.close();
                            }
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                state = new LinkedHashMap<>();  // a fresh start next time
                problems.add(e.getMessage() == null ? e.toString() : e.getMessage());
            }
            if (bytes > 0 || keys > 0) {
                done.add(keys + " region file" + (keys == 1 ? "" : "s") + " and files (" + FileOps.formatBytes(bytes) + " stored)");
            }
            Map<String, Object> pass = map(state.get(PASS));
            int passProblems = (pass.get("problems") instanceof Number ? ((Number) pass.get("problems")).intValue() : 0) + problems.size();
            pass.put("problems", passProblems);
            boolean passEnded = state.containsKey(PASS) && isDone(state, ROWS) && isDone(state, PRIVATE_ROWS);
            if (!recheckNext.isEmpty()) {
                state.put(RECHECK, recheckNext);
            }
            if (passEnded) {
                state.remove(PASS);  // the next slice starts a new pass
                done.add("a pass through the whole mirror ended (started " + pass.get("started") + ")");
                out.verified = passProblems == 0;
            }
            if (!problems.isEmpty()) {
                out.verified = false;
            }
            out.checked = done.isEmpty() ? null : "checked " + String.join(", ", done);
            state.put("at", now.toString());
            try (BackupStore m = BackupStore.open(mirror)) {
                m.setMeta(MirrorSync.CHECK_KEY, Json.write(state, false));
                if (passEnded) {
                    Map<String, Object> verified = new LinkedHashMap<>();
                    verified.put("at", now.toString());
                    verified.put("ok", passProblems == 0);
                    verified.put("problems", passProblems);
                    m.setMeta(MirrorSync.VERIFIED_KEY, Json.write(verified, false));
                }
                if (!problems.isEmpty()) {
                    // The next sync compares it whole: what the store holds soundly (each row it
                    // would copy over the mirror's checked first) is copied over the damage.
                    m.setMeta(MirrorSync.STATE_KEY, null);
                }
                m.flush();
            }
            out.problems.addAll(problems);
            if (!problems.isEmpty()) {
                out.problems.add(Boolean.TRUE.equals(storeSound)
                        ? "the store's copy is undamaged, and the next sync copies it over what differs (the check after it looks again)"
                        : storeSound == null ? "see verify all --deep on the mirror; the next sync compares it whole with the store"
                        : "the store is damaged there too (see verify all --deep on the store); the next sync copies over the mirror's"
                        + " damage only what the store holds soundly");
            }
            return out;
        }
    }

    private static boolean isDone(Map<String, Object> state, String cursor) {
        return Boolean.TRUE.equals(map(state.get(cursor)).get("done"));
    }

    private static Map<String, Object> parse(String json) {
        if (json == null) {
            return new LinkedHashMap<>();
        }
        try {
            return new LinkedHashMap<>(Json.parseObject(json));
        } catch (IOException | RuntimeException e) {
            return new LinkedHashMap<>();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<>();
    }

    private static List<?> list(Object o) {
        return o instanceof List ? (List<?>) o : new ArrayList<>();
    }

    private static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        for (Object v : list(o)) {
            if (v instanceof String) {
                out.add((String) v);
            }
        }
        return out;
    }
}
