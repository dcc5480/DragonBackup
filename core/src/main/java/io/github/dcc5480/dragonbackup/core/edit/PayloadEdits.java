package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Changes snapshots' payloads for the store editing tools, in an order that leaves a
 * consistent store at every step: new payloads are written under new names, for the changed
 * snapshots and for every snapshot whose payload is, or is based on, a changed one's; then
 * each manifest is rewritten to name its new payload (with an edit note); only then are the
 * payloads no manifest names deleted.
 */
final class PayloadEdits {
    private PayloadEdits() {
    }

    /** Changes a snapshot's payload sections in place. */
    interface Transform {
        void apply(int version, Map<String, Object> regions, Map<String, Object> files) throws IOException;
    }

    /**
     * Rewrites the payloads of the changed snapshots (and those that depend on them),
     * applying transform to each, and appends editNote(version) to the manifest's edits when
     * it is not null. dropFiles (or null): payload files of deleted snapshots, which the
     * snapshots that name them stop naming. Returns the number of payload files written.
     */
    @SuppressWarnings("unchecked")
    static long rewrite(BackupStore store, TreeMap<Integer, Path> manifests, Set<Integer> changed, Transform transform,
                        java.util.function.IntFunction<Map<String, Object>> editNote, Set<String> dropFiles) throws IOException {
        if (!store.manifestFiles().keySet().equals(manifests.keySet())) {
            throw new IOException("The store's snapshots changed while editing: run the command again");
        }
        Map<Integer, Map<String, Object>> mains = new TreeMap<>();
        Set<String> oldFiles = new HashSet<>();
        if (dropFiles != null) {
            oldFiles.addAll(dropFiles);
        }
        for (int v : manifests.keySet()) {
            Map<String, Object> main = Manifests.loadMain(store, v);
            mains.put(v, main);
            if (changed.contains(v)) {
                oldFiles.addAll(payloadFiles(main));
            }
        }
        // A delta names a full payload, and a snapshot sharing another's payload names its
        // delta base too, so one pass finds every snapshot that names a changed payload.
        Set<Integer> rewrite = new TreeSet<>(changed);
        for (Map.Entry<Integer, Map<String, Object>> e : mains.entrySet()) {
            for (String f : payloadFiles(e.getValue())) {
                if (oldFiles.contains(f)) {
                    rewrite.add(e.getKey());
                }
            }
        }
        for (int v : rewrite) {
            oldFiles.addAll(payloadFiles(mains.get(v)));
        }
        String stamp = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"));
        Map<String, Object> previous = null;
        String previousFile = null;
        long written = 0;
        Integer prevVersion = null;
        for (int v : manifests.keySet()) {
            if (!rewrite.contains(v)) {
                previous = null;
                prevVersion = v;
                continue;
            }
            Map<String, Object> m = Manifests.load(store, v);
            Map<String, Object> regions = new LinkedHashMap<>(section(m, "regions"));
            Map<String, Object> files = new LinkedHashMap<>(section(m, "other_files"));
            if (changed.contains(v)) {
                transform.apply(v, regions, files);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("regions", regions);
            payload.put("other_files", files);
            Map<String, Object> main = mains.get(v);
            if (previous == null && prevVersion != null) {
                previous = payloadOf(store, prevVersion);
                previousFile = (String) mains.get(prevVersion).get("payload_file");
            }
            String file;
            String deltaOf;
            if (previous != null && previousFile != null && Manifests.jsonEquals(previous, payload)) {
                file = previousFile;
                deltaOf = (String) mains.get(prevVersion).get("payload_delta_of");
            } else {
                String name = manifests.get(v).getFileName().toString();
                // Never an existing file: an edit within the same second as the last one would
                // overwrite a payload other snapshots still name, or base their deltas on.
                String stem = name.substring(0, name.length() - ".json".length()) + ".edited-" + stamp;
                Path path = store.payloadsDir.resolve(stem + ".payload.json.gz");
                for (int n = 2; Files.exists(path); n++) {
                    path = store.payloadsDir.resolve(stem + "-" + n + ".payload.json.gz");
                }
                String base = prevVersion == null ? null : Manifests.payloadBaseForNext(store, prevVersion);
                deltaOf = Manifests.writePayload(store, path, payload, base);
                file = store.snapshotsDir.relativize(path).toString().replace('\\', '/');
                written++;
            }
            main.remove("regions");
            main.remove("other_files");
            main.remove("regions_file");
            main.put("payload_file", file);
            if (deltaOf != null) {
                main.put("payload_delta_of", deltaOf);
            } else {
                main.remove("payload_delta_of");
            }
            // keys_exact stays as it was: the keys are as Manifests.load gave them, unchanged.
            Map<String, Object> edit = changed.contains(v) ? editNote.apply(v) : null;
            if (edit != null) {
                List<Object> edits = main.get(Manifests.EDITS_KEY) instanceof List
                        ? new ArrayList<>((List<Object>) main.get(Manifests.EDITS_KEY)) : new ArrayList<>();
                // An edit cut short and finished names the time it began, and is noted once.
                edits.removeIf(e -> e instanceof Map && edit.get("at").equals(((Map<?, ?>) e).get("at"))
                        && edit.get("action").equals(((Map<?, ?>) e).get("action")));
                edits.add(edit);
                main.put(Manifests.EDITS_KEY, edits);
            }
            Manifests.writeMain(store, manifests.get(v), main);
            previous = payload;
            previousFile = file;
            prevVersion = v;
        }
        Set<String> named = new HashSet<>();
        for (int v : store.manifestFiles().keySet()) {
            named.addAll(payloadFiles(Manifests.loadMain(store, v)));
        }
        for (String f : oldFiles) {
            if (!named.contains(f)) {
                Files.deleteIfExists(store.snapshotsDir.resolve(f));
            }
        }
        return written;
    }

    /**
     * Deletes the payload files no manifest names (as its payload, the base of its delta, or
     * an older format's regions file): those an edit cut short left (the old payloads of the
     * snapshots it had moved on, which may name what it removed, or a new one written before
     * its manifest), or a backup's that failed before its manifest; and the temporary files
     * of a payload, a manifest or a snapshot's private file being written when a run was cut
     * short. With the store's write lock held, so no backup is writing one. Returns how many
     * payload files. None while a snapshot the store holds has lost its manifest
     * (BackupStore.missingSnapshots): its payload is unnamed too, and kept for it.
     */
    static long dropUnnamed(BackupStore store) throws IOException {
        for (Path dir : new Path[]{store.payloadsDir, store.snapshotsDir, PrivateData.dir(store.root).resolve("snapshots")}) {
            if (Files.isDirectory(dir)) {
                try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json*.tmp")) {
                    for (Path p : ds) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        }
        if (!Files.isDirectory(store.payloadsDir) || !store.missingSnapshots().isEmpty()) {
            return 0;
        }
        Set<String> named = new HashSet<>();
        for (int v : store.manifestFiles().keySet()) {
            for (String f : payloadFiles(Manifests.loadMain(store, v))) {
                named.add(Paths.get(f).getFileName().toString());
            }
        }
        long dropped = 0;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(store.payloadsDir, "*.payload.json.gz")) {
            for (Path p : ds) {
                if (!named.contains(p.getFileName().toString()) && Files.deleteIfExists(p)) {
                    dropped++;
                }
            }
        }
        return dropped;
    }

    /** A new edit note: {"at": now, "action": action}, with the note if there is one. */
    static Map<String, Object> note(String action, String note) {
        Map<String, Object> edit = new LinkedHashMap<>();
        edit.put("at", ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        edit.put("action", action);
        if (note != null) {
            edit.put("note", note);
        }
        return edit;
    }

    private static Map<String, Object> payloadOf(BackupStore store, int version) throws IOException {
        Map<String, Object> m = Manifests.load(store, version);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("regions", section(m, "regions"));
        payload.put("other_files", section(m, "other_files"));
        return payload;
    }

    private static List<String> payloadFiles(Map<String, Object> main) {
        List<String> out = new ArrayList<>();
        for (String k : new String[]{"payload_file", "payload_delta_of", "regions_file"}) {
            if (main.get(k) instanceof String) {
                out.add((String) main.get(k));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> section(Map<String, Object> m, String name) {
        Object v = m.get(name);
        return v instanceof Map ? (Map<String, Object>) v : new LinkedHashMap<>();
    }
}
