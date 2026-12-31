package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.snapshot.CopyIndex;
import io.github.dcc5480.dragonbackup.core.snapshot.RollingCheck;
import io.github.dcc5480.dragonbackup.core.snapshot.SnapshotCreator;
import io.github.dcc5480.dragonbackup.core.snapshot.StoreDamage;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.MirrorSync;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The rolling check of a store's own data (mod-mirror --check-store-every N, after a backup;
 * java-engine.md, "Damage in the store"): an Nth of it each time, by region file and file, as a
 * mirror's is checked (MirrorCheck, RollingCheck). Nothing else reads what is stored already: a
 * backup compares the world with recorded hashes only.
 *
 * <p>A version that fails and is not known yet: everything is checked at once, and what fails is
 * listed (StoreDamage). The next backup then reads the whole world, repairs what it has still
 * and stores nothing against the rest. Both read the store without its lock, so a backup started
 * meanwhile does not wait: only the damaged region files and files are checked again with it held.
 *
 * <p>With mirrors, what a mirror holds soundly is put back from it first (MirrorSync.repairFrom),
 * each mirror asked for what those before it could not mend; only what is left is listed and
 * waits for a backup. What stays listed is looked for in the mirrors again each time.
 */
final class StoreCheck {
    /** In a store's private/ folder: how far the check of each section is. */
    static final String FILE = "store-check.json";
    private static final String[] SECTIONS = {"rows", "private_rows"};

    private StoreCheck() {
    }

    /** What a check says: {store, checked, damaged? (how many versions), example?, repaired? (of them, from mirrors), left?}. */
    static Map<String, Object> run(Path store, List<Path> mirrors, int every, int threads, boolean whole) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("store", store.toString());
        try {
            Map<String, Object> state = read(progress(store));
            boolean found = slice(store, state, every, threads, out);
            if (found || whole) {
                // Rare, and what waits for it is the repair: some more threads, still below everything else.
                all(store, Math.max(threads, Runtime.getRuntime().availableProcessors() / 4), mirrors, out);
            } else if (!mirrors.isEmpty()) {
                again(store, mirrors, out);
            }
            // Only now: cut short before (the computer turned off), the same part is checked again after the next
            // backup, and damage it found is found again.
            write(progress(store), state);
        } catch (IOException | RuntimeException e) {
            out.put("failed", String.valueOf(e.getMessage()));
            Log.warning("The store " + store + " could not be checked: " + e.getMessage());
        }
        return out;
    }

    private static Path progress(Path store) {
        return store.resolve(PrivateData.DIR).resolve(FILE);
    }

    /** Checks the next slice and moves state on past it; true if it found damage not known yet. */
    private static boolean slice(Path store, Map<String, Object> state, int every, int threads, Map<String, Object> out) throws IOException {
        long bytes = 0;
        int keys = 0;
        boolean found = false;
        boolean ended = true;
        try (BackupStore main = BackupStore.openReadOnly(store)) {
            for (String section : SECTIONS) {
                try (Section part = new Section(main, section, true)) {
                    BackupStore s = part.store;
                    if (s == null) {
                        continue;
                    }
                    Object at = state.get(section);
                    Map<String, Object> cursor = new LinkedHashMap<>();
                    if (at instanceof Map) {
                        for (Map.Entry<?, ?> e : ((Map<?, ?>) at).entrySet()) {
                            cursor.put((String) e.getKey(), e.getValue());
                        }
                    }
                    state.put(section, cursor);
                    if (Boolean.TRUE.equals(cursor.get("done"))) {
                        continue;
                    }
                    RollingCheck.Slice slice = RollingCheck.check(s, null, null, RollingCheck.keys(s, null), (String) cursor.get("after"),
                            Math.ceil((double) s.usedDatabaseBytes() / every), Collections.<String>emptyList(), threads);
                    bytes += slice.bytes;
                    keys += slice.keys.size();
                    if (!slice.refs.isEmpty()) {
                        Set<String> known = StoreDamage.read(s).versions;
                        for (String[] ref : slice.refs) {
                            found |= !known.contains(StoreDamage.join(ref));
                        }
                    }
                    if (slice.last != null) {
                        cursor.put("after", slice.last);
                    }
                    if (slice.reachedEnd) {
                        cursor.put("done", true);
                    }
                    ended &= slice.reachedEnd;
                }
            }
        }
        if (ended) {
            for (String section : SECTIONS) {
                state.remove(section);  // the next one starts again
            }
        }
        out.put("checked", keys + " region file" + (keys == 1 ? "" : "s") + " and files (" + FileOps.formatBytes(bytes) + " stored)"
                + (ended ? ", the last of the store" : ""));
        Log.info("Store " + store + ": checked " + out.get("checked"));
        return found;
    }

    /** Checks everything, then what fails once more with the lock held (no edit or backup changes it), and lists it. */
    private static void all(Path store, int threads, List<Path> mirrors, Map<String, Object> out) throws IOException {
        Map<String, List<String>> suspects = new LinkedHashMap<>();
        try (BackupStore main = BackupStore.openReadOnly(store)) {
            for (String section : SECTIONS) {
                try (Section s = new Section(main, section, true)) {
                    if (s.store != null) {
                        suspects.put(section, RollingCheck.check(s.store, null, null, RollingCheck.keys(s.store, null), null, Double.MAX_VALUE,
                                Collections.<String>emptyList(), threads).damagedKeys);
                    }
                }
            }
        }
        int damaged = 0;
        int left = 0;
        int news = 0;
        String example = null;
        Map<String, Set<String>> lists = new LinkedHashMap<>();
        try (Closeable lock = BackupStore.writeLock(store, true); BackupStore main = BackupStore.open(store)) {
            for (String section : SECTIONS) {
                try (Section s = new Section(main, section, false)) {
                    if (s.store == null || !suspects.containsKey(section)) {
                        continue;
                    }
                    // Whole keys: what a backup made meanwhile stored on top of the damage is among them.
                    RollingCheck.Slice again = RollingCheck.check(s.store, null, null, RollingCheck.keys(s.store, null), null, 0,
                            suspects.get(section), threads);
                    Set<String> known = StoreDamage.read(s.store).versions;
                    Set<String> now = new HashSet<>();
                    for (String[] ref : again.refs) {
                        now.add(StoreDamage.join(ref));
                    }
                    for (String v : now) {
                        news += known.contains(v) ? 0 : 1;
                    }
                    damaged += now.size();
                    if (example == null && !again.problems.isEmpty()) {
                        example = again.problems.get(0);
                    }
                    for (String problem : again.problems) {
                        Log.warning("Damaged in the store: " + problem);
                    }
                    Set<String> remain = repair(s.store, section, mirrors, now);
                    left += remain.size();
                    lists.put(section, remain);
                }
            }
            // The lists last: cut short before them, the damage still counts as not known and is found again.
            if (news > 0 && left > 0) {
                main.setMeta(SnapshotCreator.READ_ALL_NEXT, "1");
                main.flush();
                CopyIndex.delete(store);
            }
            for (Map.Entry<String, Set<String>> list : lists.entrySet()) {
                try (Section s = new Section(main, list.getKey(), false)) {
                    StoreDamage.write(s.store, list.getValue());
                }
            }
        }
        if (news > 0) {
            out.put("damaged", (long) damaged);
            out.put("example", example);
            out.put("repaired", (long) damaged - left);
            out.put("left", (long) left);
            Log.warning("The store " + store + " is damaged: " + damaged + " stored version(s) are not as they were stored. "
                    + (mirrors.isEmpty() ? "" : (damaged - left) + " repaired from a mirror. ")
                    + (left == 0 ? "" : "The next backup reads the whole world and repairs what it can. ") + "(A failing disk does this: check it.)");
        }
    }

    /** What is known to be damaged since an earlier time, from a mirror that was not there then; not while the store is in use. */
    private static void again(Path store, List<Path> mirrors, Map<String, Object> out) throws IOException {
        boolean any = false;
        try (BackupStore main = BackupStore.openReadOnly(store)) {
            for (String section : SECTIONS) {
                try (Section s = new Section(main, section, true)) {
                    any |= s.store != null && !StoreDamage.read(s.store).isEmpty();
                }
            }
        }
        if (!any) {
            return;
        }
        int repaired = 0;
        int left = 0;
        try (Closeable lock = BackupStore.writeLock(store, false)) {
            if (lock == null) {
                return;
            }
            try (BackupStore main = BackupStore.open(store)) {
                for (String section : SECTIONS) {
                    try (Section s = new Section(main, section, false)) {
                        if (s.store == null) {
                            continue;
                        }
                        Set<String> known = StoreDamage.read(s.store).versions;
                        Set<String> remain = known.isEmpty() ? known : repair(s.store, section, mirrors, known);
                        if (remain.size() < known.size()) {
                            StoreDamage.write(s.store, remain);
                        }
                        repaired += known.size() - remain.size();
                        left += remain.size();
                    }
                }
            }
        }
        if (repaired > 0) {
            out.put("repaired", (long) repaired);
            out.put("left", (long) left);
            Log.info("The store " + store + ": " + repaired + " damaged version(s) repaired from a mirror, " + left + " left");
        }
    }

    /** Puts back what the mirrors hold soundly of these versions of a section, and returns those still damaged. */
    private static Set<String> repair(BackupStore section, String name, List<Path> mirrors, Set<String> damaged) {
        Set<String> left = damaged;
        for (Path mirror : mirrors) {
            if (left.isEmpty()) {
                break;
            }
            if (!Files.isRegularFile(mirror.resolve(BackupStore.DB_FILENAME))) {
                continue;  // its drive is not connected
            }
            int rows = 0;
            try (BackupStore m = BackupStore.openReadOnly(mirror); Section s = new Section(m, name, true)) {
                String id = section.storeId();
                if (s.store == null || id == null || !id.equals(s.store.meta(MirrorSync.OF_KEY))) {
                    continue;
                }
                for (String v : left) {
                    String[] ref = StoreDamage.parts(v);
                    if (RollingCheck.problemIn(s.store, ref) == null) {
                        rows += MirrorSync.repairFrom(section, s.store, ref);
                    }
                }
            } catch (IOException | RuntimeException e) {
                Log.warning("The store could not be repaired from the mirror " + mirror + ": " + e.getMessage());
            }
            if (rows > 0) {
                section.flush();
                int before = left.size();
                left = StoreDamage.of(left).remaining(section);
                Log.info("From the mirror " + mirror + ": " + rows + " damaged row(s) replaced, " + (before - left.size()) + " of " + before + " version(s) sound again");
            }
        }
        return left;
    }

    /** The store itself, or its private section (closed with this); store is null if there is none. */
    private static final class Section implements Closeable {
        final BackupStore store;
        private final boolean own;

        Section(BackupStore main, String name, boolean readOnly) throws IOException {
            own = name.equals("private_rows");
            store = !own ? main
                    : !Files.isRegularFile(PrivateData.store(main.root).resolve(BackupStore.DB_FILENAME)) ? null
                    : readOnly ? PrivateData.openReadOnly(main) : PrivateData.open(main);
        }

        @Override
        public void close() {
            if (own && store != null) {
                store.close();
            }
        }
    }

    private static Map<String, Object> read(Path file) {
        try {
            return new LinkedHashMap<>(FileOps.readJsonObject(file));
        } catch (IOException | RuntimeException e) {
            return new LinkedHashMap<>();  // none yet, or it does not read: from the start
        }
    }

    private static void write(Path file, Map<String, Object> state) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(FILE + ".tmp");
            Files.write(tmp, Json.write(state, false).getBytes(StandardCharsets.UTF_8));
            FileOps.replaceWithRetries(tmp, file);
        } catch (IOException | RuntimeException e) {
            Log.warning("How far the store's check is could not be recorded: " + e.getMessage());
        }
    }

    /** Each store's check; whole: all of it now (something else found damage), not only a slice. */
    static List<Map<String, Object>> stores(Path store, Path environmentStore, List<String> mirrorFolders, int every, int threads, boolean whole) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Path s : new Path[]{store, environmentStore}) {
            if (s != null && Files.isRegularFile(s.resolve(BackupStore.DB_FILENAME))) {
                List<Path> mirrors = new ArrayList<>();
                for (String folder : mirrorFolders) {
                    mirrors.add(Main.mirrorOf(folder, s, s != store));
                }
                out.add(run(s, mirrors, every, threads, whole));
            }
        }
        return out;
    }
}
