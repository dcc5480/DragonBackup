package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.snapshot.CopyIndex;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * An edit that was cut short (the computer stopped, the command was killed): delete, remove,
 * rewrite, move-private, move-main or apply-private-rules. private/unfinished-edit.json, on
 * the disk for good before the edit changes anything, and deleted once it is done, in both
 * sections of the store. Cut short, the store is consistent and every snapshot it lists
 * restores, but the edit is half done: what it was to erase may still be there (a removed
 * file's versions, a deleted snapshot's rows and payloads, a moved path's versions in the
 * section it left), or what it rewrote not yet named in the snapshots' notes. So the next
 * backup, and the next edit, finish it first, as it was asked (the same snapshots, patterns,
 * rules or replacement), whether or not anyone noticed it stopped. A rewrite also records
 * its random seed, so the random names it makes are the same when finished, and once its
 * rows are rewritten (one transaction) what it changed, which the snapshots' notes then
 * name. In private/, as the patterns and texts may name a player.
 */
public final class UnfinishedEdit {
    public static final String FILE = "unfinished-edit.json";
    static final String DELETE = "delete";
    static final String REMOVE = "remove";
    static final String REWRITE = "rewrite";
    static final String MOVE_PRIVATE = "move-private";
    static final String MOVE_MAIN = "move-main";
    static final String APPLY_RULES = "apply-private-rules";
    /** Record keys not part of what was asked: compared away by same. */
    private static final List<String> BOOKKEEPING = java.util.Arrays.asList("started", "compact", "seed", "note_at",
            "changed_main", "changed_private");

    private UnfinishedEdit() {
    }

    public static Path path(Path storeRoot) {
        return PrivateData.dir(storeRoot).resolve(FILE);
    }

    /**
     * The edit cut short in the store at storeRoot, or null if there is none. One that cannot
     * be read is none: it is written whole before the edit begins.
     */
    public static Map<String, Object> read(Path storeRoot) {
        Path file = path(storeRoot);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            Map<String, Object> edit = Json.parseObject(Files.readAllBytes(file));
            return edit.get("command") instanceof String ? edit : null;
        } catch (IOException | RuntimeException e) {
            Log.warning("Could not read " + file + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * What was cut short, for people: "a delete of snapshot(s) [3, 4]" (patterns counted,
     * texts and rules not shown).
     */
    public static String describe(Map<String, Object> edit) {
        String command = String.valueOf(edit.get("command"));
        int n = edit.get("paths") instanceof List ? ((List<?>) edit.get("paths")).size() : 0;
        switch (command) {
            case REMOVE:
                return "a remove of " + n + " pattern(s) from snapshot(s) " + snapshots(edit);
            case REWRITE:
                return "a rewrite";
            case MOVE_PRIVATE:
            case MOVE_MAIN:
                return "a " + command + " of " + n + " pattern(s)";
            case APPLY_RULES:
                return "an apply-private-rules";
            default:
                return "a " + command + " of snapshot(s) " + snapshots(edit);
        }
    }

    /** The edit's snapshot numbers. */
    static Set<Integer> snapshots(Map<String, Object> edit) {
        Set<Integer> out = new TreeSet<>();
        if (edit.get("snapshots") instanceof List) {
            for (Object o : (List<?>) edit.get("snapshots")) {
                if (o instanceof Number) {
                    out.add(((Number) o).intValue());
                }
            }
        }
        return out;
    }

    static boolean flag(Map<String, Object> edit, String key) {
        return Boolean.TRUE.equals(edit.get(key));
    }

    static String text(Map<String, Object> edit, String key) {
        return edit.get(key) instanceof String ? (String) edit.get(key) : null;
    }

    /** apply-private-rules' rules as recorded: {folder ("" for all): [rule lines]}. */
    @SuppressWarnings("unchecked")
    static Map<String, List<String>> rules(Map<String, Object> edit) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (edit.get("rules") instanceof Map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) edit.get("rules")).entrySet()) {
                List<String> lines = new ArrayList<>();
                if (e.getValue() instanceof List) {
                    for (Object line : (List<Object>) e.getValue()) {
                        lines.add(String.valueOf(line));
                    }
                }
                out.put(e.getKey(), lines);
            }
        }
        return out;
    }

    /** Threads to finish an edit with: those of the computer. */
    private static int threads() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }

    @SuppressWarnings("unchecked")
    static List<String> paths(Map<String, Object> edit) {
        List<String> out = new ArrayList<>();
        if (edit.get("paths") instanceof List) {
            for (Object o : (List<Object>) edit.get("paths")) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    /** A new record: command, then the snapshots (and what else the caller adds). */
    static Map<String, Object> of(String command, Set<Integer> snapshots, boolean compact) {
        Map<String, Object> edit = new LinkedHashMap<>();
        edit.put("command", command);
        List<Object> list = new ArrayList<>();
        for (int v : new TreeSet<>(snapshots)) {
            list.add((long) v);
        }
        edit.put("snapshots", list);
        edit.put("compact", compact);
        return edit;
    }

    /** Whether two records ask for the same edit (what they record on the side, such as when and a seed, aside). */
    static boolean same(Map<String, Object> a, Map<String, Object> b) {
        Map<String, Object> x = new LinkedHashMap<>(a);
        Map<String, Object> y = new LinkedHashMap<>(b);
        x.keySet().removeAll(BOOKKEEPING);
        y.keySet().removeAll(BOOKKEEPING);
        return Objects.equals(Json.write(x, false), Json.write(y, false));
    }

    /** Adds key to the record of the edit under way in the store at storeRoot, on the disk for good before this returns. */
    static void update(Path storeRoot, String key, Object value) throws IOException {
        Map<String, Object> record = read(storeRoot);
        if (record == null) {
            throw new IOException("The record of the edit under way is missing: " + path(storeRoot));
        }
        record.put(key, value);
        write(storeRoot, record);
    }

    private static void write(Path storeRoot, Map<String, Object> record) throws IOException {
        Path file = path(storeRoot);
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(FILE + ".tmp");
        Files.write(tmp, Json.write(record, true).getBytes(StandardCharsets.UTF_8));
        FileOps.replaceDurably(tmp, file);
    }

    /** Records the edit about to begin, on the disk for good before it changes anything. */
    static void begin(BackupStore store, Map<String, Object> edit) throws IOException {
        Map<String, Object> record = new LinkedHashMap<>(edit);
        record.put("started", ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        write(store.root, record);
        if (!DELETE.equals(edit.get("command"))) {
            // It goes by the snapshots' listings, which this changes: the next copy takes every
            // file, as a backup given one its snapshot no longer lists would fail. (A delete
            // leaves the other snapshots' listings alone.)
            CopyIndex.delete(store.root);
        }
    }

    /** The edit is done. */
    static void end(BackupStore store) throws IOException {
        Files.deleteIfExists(path(store.root));
    }

    /** Whether edits of this store are recorded: a store's, not its private section's (its store's record covers both). */
    static boolean recorded(BackupStore store) {
        return !PrivateData.isPrivateStore(store.root);
    }

    /**
     * Finishes the edit cut short in store, if there is one, as it was asked; the store's write
     * lock is held (by a backup, or by another edit before it begins). Returns a line for
     * people saying what it finished, or null if there was none.
     */
    public static String finishLocked(BackupStore store) throws IOException {
        if (!recorded(store)) {
            return null;
        }
        Map<String, Object> edit = read(store.root);
        if (edit == null) {
            Files.deleteIfExists(path(store.root));  // unreadable: none
            return null;
        }
        String what = describe(edit);
        Log.info("Finishing " + what + ", which was cut short");
        boolean compact = flag(edit, "compact");
        if (DELETE.equals(edit.get("command"))) {
            // Takes the recorded snapshots up itself (SnapshotDeleter.deleteLocked).
            new SnapshotDeleter(store, Collections.emptySet(), flag(edit, "force"), compact).deleteLocked(false);
        } else if (REMOVE.equals(edit.get("command"))) {
            Set<Integer> selected = snapshots(edit);
            selected.retainAll(store.manifestFiles().keySet());
            new StoreEditor(store, paths(edit), selected, text(edit, "note"), compact).removeAll(false);
        } else if (REWRITE.equals(edit.get("command"))) {
            StoreRewriter.of(store, edit, threads()).rewriteAll(false);
        } else if (MOVE_PRIVATE.equals(edit.get("command")) || MOVE_MAIN.equals(edit.get("command"))) {
            SectionMover mover = new SectionMover(store, MOVE_PRIVATE.equals(edit.get("command")), paths(edit), text(edit, "note"), compact, threads());
            mover.leaveCopies = flag(edit, "leave_copies");
            mover.moveHoldingLock(false);
        } else if (APPLY_RULES.equals(edit.get("command"))) {
            SectionMover.applyRulesHoldingLock(store, rules(edit), text(edit, "note"), compact, threads(), flag(edit, "leave_copies"), false,
                    EditProgress.NONE);
        } else {
            throw new IOException("An edit this version cannot finish was cut short (" + edit.get("command") + ", in " + path(store.root)
                    + "): finish it with the version that started it");
        }
        Log.info("Finished " + what);
        return "Finished " + what + " first: it had been cut short";
    }
}
