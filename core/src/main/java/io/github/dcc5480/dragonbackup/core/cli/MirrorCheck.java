package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.snapshot.RollingCheck;
import io.github.dcc5480.dragonbackup.core.snapshot.Verifier;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.MirrorSync;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A mirror's rolling check (mod-mirror --verify-every-hours H), after each sync: a share of
 * the mirror checked each time, so that it is all checked about once every H hours of syncs,
 * in pieces. Three cursors go through it, each its own share of the pass:
 * <ul>
 * <li>the stored data (RollingCheck: every stored version of a slice of the region files and
 * files rebuilt and checked against its recorded hash; no manifests needed), by stored bytes;
 * <li>the private part's stored data, the same way;
 * <li>the snapshots, by number: every version each one names is there (Verifier, not deep:
 * the reference check, which reads the snapshot's manifest).
 * </ul>
 * The share is the time since the last slice over H, at most {@link #maxShare} (a sync after a
 * long pause checks no more than that); what a slice checks beyond its share (it checks whole
 * region files and files) is taken from the next ones, what it checks short of it is added to
 * the next. New data is checked as its cursor reaches it, as is data changed in place: within
 * about a pass. A cursor that reaches the end waits for the others; then the pass is done
 * ({@link MirrorSync#VERIFIED_KEY}), and the next slice starts a new one by comparing the
 * snapshot files, logs and copy index with the store's (MirrorSync.compareFiles).
 *
 * <p>A slice that finds damage clears the mirror's sync state, so the next sync compares it
 * whole and copies the store's sound rows over it; the slice after that checks those keys and
 * snapshots again first, once. The first failing version is checked in the store too, to say
 * whether the store's copy is sound. State: {@link MirrorSync#CHECK_KEY} in the mirror.
 */
final class MirrorCheck {
    /** The most of the mirror one slice checks (system property dragonbackup.mirrorCheckMaxShare, 0.25 by default). */
    static double maxShare() {
        try {
            double v = Double.parseDouble(System.getProperty("dragonbackup.mirrorCheckMaxShare", "0.25"));
            return v > 0 && v <= 1 ? v : 0.25;
        } catch (NumberFormatException e) {
            return 0.25;
        }
    }

    private static final String ROWS = "rows";
    private static final String PRIVATE_ROWS = "private_rows";
    private static final String SNAPSHOTS = "snapshots";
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

    /** One slice of the mirror's check; null if another sync or check holds it. */
    static Outcome run(Path store, Path mirror, double periodHours, int threads) throws IOException {
        try (Closeable lock = BackupStore.writeLock(mirror, false)) {
            if (lock == null) {
                return null;
            }
            Outcome out = new Outcome();
            Instant now = Instant.now();
            Map<String, Object> state;
            List<String> problems = new ArrayList<>();
            String[] firstBadRow = null;
            boolean firstBadPrivate = false;
            Integer firstBadSnapshot = null;
            Map<String, Object> recheckNext = new LinkedHashMap<>();
            List<String> done = new ArrayList<>();
            long bytes = 0;
            int keys = 0;
            int snapshots = 0;
            try (BackupStore m = BackupStore.openReadOnly(mirror)) {
                state = parse(m.meta(MirrorSync.CHECK_KEY));
                double share = share(state, now, periodHours);
                if (!(state.get(PASS) instanceof Map)) {
                    Map<String, Object> pass = new LinkedHashMap<>();
                    pass.put("started", now.toString());
                    pass.put("problems", 0);
                    state.put(PASS, pass);
                    for (String c : new String[]{ROWS, PRIVATE_ROWS, SNAPSHOTS}) {
                        state.remove(c);
                    }
                    try {
                        out.fileNotes.addAll(MirrorSync.compareFiles(store, mirror));
                    } catch (IOException | RuntimeException e) {
                        out.fileNotes.add("its snapshot files could not be compared with the store's: " + e.getMessage());
                    }
                }
                Map<String, Object> recheck = map(state.remove(RECHECK));
                // The stored data, the main part's and the private part's.
                for (String part : new String[]{ROWS, PRIVATE_ROWS}) {
                    Map<String, Object> cursor = map(state.get(part));
                    state.put(part, cursor);
                    boolean isPrivate = part.equals(PRIVATE_ROWS);
                    if (isPrivate && !Files.isDirectory(PrivateData.store(mirror))) {
                        cursor.put("done", true);
                        continue;
                    }
                    List<String> again = strings(recheck.get(part));
                    if (Boolean.TRUE.equals(cursor.get("done")) && again.isEmpty()) {
                        continue;
                    }
                    BackupStore s = isPrivate ? PrivateData.openReadOnly(m) : m;
                    try {
                        double budget = Boolean.TRUE.equals(cursor.get("done")) ? 0
                                : budget(cursor, share, s.usedDatabaseBytes());
                        if (budget <= 0 && again.isEmpty()) {
                            cursor.put("credit", budget);  // ahead of its pace: nothing this time
                            continue;
                        }
                        RollingCheck.Slice slice = RollingCheck.check(s, RollingCheck.keys(s), (String) cursor.get("after"), budget, again, threads);
                        if (!Boolean.TRUE.equals(cursor.get("done"))) {
                            if (slice.last != null) {
                                cursor.put("after", slice.last);
                            }
                            cursor.put("credit", budget - slice.bytes);
                            if (slice.reachedEnd) {
                                cursor.put("done", true);
                                cursor.remove("credit");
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
                            recheckNext.put(part, next);
                        }
                        if (firstBadRow == null && slice.first != null) {
                            firstBadRow = slice.first;
                            firstBadPrivate = isPrivate;
                        }
                    } finally {
                        if (isPrivate) {
                            s.close();
                        }
                    }
                }
                // The snapshots' references.
                Map<String, Object> cursor = map(state.get(SNAPSHOTS));
                state.put(SNAPSHOTS, cursor);
                List<Integer> again = new ArrayList<>();
                for (Object v : list(recheck.get(SNAPSHOTS))) {
                    if (v instanceof Number) {
                        again.add(((Number) v).intValue());
                    }
                }
                List<Integer> versions = m.snapshotVersions();
                List<Integer> toCheck = new ArrayList<>();
                for (int v : again) {
                    if (versions.contains(v)) {
                        toCheck.add(v);
                    }
                }
                int fromAgain = toCheck.size();
                double budget = 0;
                if (!Boolean.TRUE.equals(cursor.get("done"))) {
                    budget = budget(cursor, share, versions.size());
                    Object after = cursor.get("after");
                    int i = 0;
                    while (i < versions.size() && after instanceof Number && versions.get(i) <= ((Number) after).intValue()) {
                        i++;
                    }
                    int taken = 0;
                    while (i < versions.size() && taken < budget) {
                        toCheck.add(versions.get(i++));
                        taken++;
                    }
                    if (taken > 0) {
                        cursor.put("after", toCheck.get(toCheck.size() - 1));
                    }
                    cursor.put("credit", budget - taken);
                    if (i >= versions.size()) {
                        cursor.put("done", true);
                        cursor.remove("credit");
                    }
                }
                if (!toCheck.isEmpty()) {
                    Verifier verifier = new Verifier(m, threads);
                    List<Integer> next = new ArrayList<>();
                    try {
                        for (int n = 0; n < toCheck.size(); n++) {
                            int v = toCheck.get(n);
                            String problem;
                            try {
                                Verifier.Result r = verifier.verify(v, false);
                                problem = r.valid() ? null : !r.mismatches.isEmpty() ? "damaged: " + r.mismatches.get(0)
                                        : "missing: " + r.missing.get(0);
                            } catch (IOException | RuntimeException e) {
                                problem = e.getMessage() == null ? e.toString() : e.getMessage();
                            }
                            snapshots++;
                            if (problem != null) {
                                problems.add("snapshot " + v + " " + problem);
                                if (firstBadSnapshot == null) {
                                    firstBadSnapshot = v;
                                }
                                if (n >= fromAgain) {
                                    next.add(v);
                                }
                            }
                        }
                    } finally {
                        verifier.close();
                    }
                    if (!next.isEmpty()) {
                        recheckNext.put(SNAPSHOTS, next);
                    }
                }
            } catch (IOException | RuntimeException e) {
                state = new LinkedHashMap<>();  // a fresh start next time
                problems.add(e.getMessage() == null ? e.toString() : e.getMessage());
            }
            if (bytes > 0 || keys > 0) {
                done.add(keys + " region file" + (keys == 1 ? "" : "s") + " and files (" + FileOps.formatBytes(bytes) + " stored)");
            }
            if (snapshots > 0) {
                done.add(snapshots + " snapshot" + (snapshots == 1 ? "'s" : "s'") + " references");
            }
            Map<String, Object> pass = map(state.get(PASS));
            int passProblems = (pass.get("problems") instanceof Number ? ((Number) pass.get("problems")).intValue() : 0) + problems.size();
            pass.put("problems", passProblems);
            boolean passEnded = state.containsKey(PASS) && isDone(state, ROWS) && isDone(state, PRIVATE_ROWS) && isDone(state, SNAPSHOTS);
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
            Boolean storeSound = null;
            if (firstBadRow != null || firstBadSnapshot != null) {
                try (BackupStore s = BackupStore.openReadOnly(store)) {
                    if (firstBadRow != null) {
                        if (firstBadPrivate) {
                            try (BackupStore p = PrivateData.openReadOnly(s)) {
                                storeSound = RollingCheck.problemIn(p, firstBadRow) == null;
                            }
                        } else {
                            storeSound = RollingCheck.problemIn(s, firstBadRow) == null;
                        }
                    } else {
                        Verifier verifier = new Verifier(s, threads);
                        try {
                            storeSound = s.snapshotVersions().contains(firstBadSnapshot) && verifier.verify(firstBadSnapshot, false).valid();
                        } finally {
                            verifier.close();
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    storeSound = false;
                }
            }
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

    /** This slice's share of the pass: the time since the last slice over the period, at most maxShare (all of it for a new mirror's first). */
    static double share(Map<String, Object> state, Instant now, double periodHours) {
        double max = maxShare();
        Object at = state.get("at");
        if (!(at instanceof String)) {
            return max;
        }
        try {
            double hours = Duration.between(Instant.parse((String) at), now).toMillis() / 3_600_000.0;
            return Math.max(0, Math.min(max, hours / periodHours));
        } catch (RuntimeException e) {
            return max;
        }
    }

    /** What a cursor may check now: its share of total and what it carries, at most maxShare of total. */
    private static double budget(Map<String, Object> cursor, double share, double total) {
        double credit = cursor.get("credit") instanceof Number ? ((Number) cursor.get("credit")).doubleValue() : 0;
        return Math.min(credit + share * total, maxShare() * total);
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
