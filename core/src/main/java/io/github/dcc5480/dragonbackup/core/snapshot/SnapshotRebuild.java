package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rebuilds the snapshots a store holds whose manifests are missing (BackupStore.missingSnapshots:
 * lost, deleted by hand, or left behind when the store was copied), for recover --missing-snapshots.
 * Their rows are still in the store; a backup leaves them alone and edits refuse to run
 * meanwhile (EditGuard). Oldest first, each on the one before it:
 *
 * <ul>
 * <li>If its payload is still there (snapshots/payloads/&lt;time&gt;_&lt;n&gt;.payload.json.gz,
 * or the newest an edit wrote for it), the payload lists everything the snapshot held: the
 * manifest is written again around it, exact but for what only the manifest said (its name,
 * notes and stats; its time from the payload's name). Named "Rebuilt: manifest lost".</li>
 * <li>Else it is rebuilt from the rows stored under its number, as a cut-off backup is kept
 * (CutOffBackups.fromRows): the snapshot before it, with those in place. What it removed, and
 * what it shared with the snapshot before unchanged, is as there; a partial snapshot
 * ("Partial: manifest lost"), which restores refuse without --allow-partial.</li>
 * </ul>
 *
 * Both are marked in their metadata (REBUILT_KEY). The private section's missing snapshots are
 * rebuilt first, so a main snapshot rebuilt from rows names its own private section when that is
 * there.
 */
public final class SnapshotRebuild {
    /** Metadata of a rebuilt snapshot: {"reason": ..., "from": "payload" | "rows", "created_at_estimated": bool}. */
    public static final String REBUILT_KEY = "rebuilt";
    private static final Pattern PAYLOAD_NAME = Pattern.compile("(.+?)_(\\d+)(\\.edited-.+)?\\.payload\\.json\\.gz");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss'Z'").withZone(ZoneOffset.UTC);

    private SnapshotRebuild() {
    }

    /**
     * Rebuilds the missing snapshots of the store at root and of its private section, with the
     * store's write lock held. Returns a line for people per snapshot rebuilt.
     */
    public static List<String> rebuildMissing(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        Path privateStore = PrivateData.store(root);
        if (Files.isRegularFile(privateStore.resolve(BackupStore.DB_FILENAME))) {
            try (BackupStore main = BackupStore.openReadOnly(root); BackupStore priv = PrivateData.open(main)) {
                for (String line : rebuild(priv)) {
                    out.add("Private section: " + line);
                }
            }
        }
        try (BackupStore store = BackupStore.open(root)) {
            out.addAll(rebuild(store));
        }
        return out;
    }

    private static List<String> rebuild(BackupStore store) throws IOException {
        List<String> out = new ArrayList<>();
        for (int v : store.missingSnapshots()) {
            Path payload = payloadOf(store, v);
            String relative = payload == null ? null : store.snapshotsDir.relativize(payload).toString().replace('\\', '/');
            Map<String, Object> read = null;
            if (relative != null) {
                try {
                    read = Manifests.readGzipJson(payload);
                    Manifests.loadPayload(store.snapshotsDir, relative);  // and its base, if a delta
                } catch (IOException | RuntimeException e) {
                    read = null;  // unreadable: from the rows instead
                }
            }
            Map<String, Object> head = head(store, v, read != null ? payload : null);
            if (read != null) {
                Map<String, Object> manifest = new LinkedHashMap<>(head);
                manifest.put("name", "Rebuilt: manifest lost");
                manifest.put("payload_file", relative);
                manifest.put("payload_format", "json.gz");
                if (read.get("delta_of") instanceof String) {
                    manifest.put("payload_delta_of", read.get("delta_of"));
                }
                Map<String, Object> full = Manifests.loadPayload(store.snapshotsDir, relative);
                manifest.put("regions_count", (long) (full.get("regions") instanceof Map ? ((Map<?, ?>) full.get("regions")).size() : 0));
                manifest.put("other_files_count", (long) (full.get("other_files") instanceof Map ? ((Map<?, ?>) full.get("other_files")).size() : 0));
                Manifests.writeMain(store, store.newManifestPath(v), manifest);
                store.holdSnapshots(java.util.Collections.singleton(v));
                store.flush();
                out.add("Snapshot " + v + ": manifest rebuilt around its payload, which lists everything it held (its name, notes and"
                        + " stats are lost)");
            } else {
                Integer before = store.manifestFiles().lowerKey(v);
                CutOffBackups.fromRows(store, v, head, "manifest lost");
                out.add("Snapshot " + v + ": its payload is gone too, so it is rebuilt from what was stored under its number, the rest as in "
                        + (before == null ? "no snapshot (it lists only that)" : "snapshot " + before)
                        + "; a partial snapshot (restores need --allow-partial)");
            }
        }
        return out;
    }

    /**
     * The payload a missing snapshot left, or null: the one named for it (its manifest's stem),
     * or of several (the original and those edits wrote) the newest.
     */
    private static Path payloadOf(BackupStore store, int version) throws IOException {
        if (!Files.isDirectory(store.payloadsDir)) {
            return null;
        }
        Path best = null;
        long bestTime = Long.MIN_VALUE;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(store.payloadsDir, "*.payload.json.gz")) {
            for (Path p : ds) {
                Matcher m = PAYLOAD_NAME.matcher(p.getFileName().toString());
                if (m.matches() && Integer.parseInt(m.group(2)) == version) {
                    long time = Files.getLastModifiedTime(p).toMillis();
                    if (time > bestTime) {
                        best = p;
                        bestTime = time;
                    }
                }
            }
        }
        return best;
    }

    /**
     * A missing snapshot's manifest without its payload, as far as it can be known: what does
     * not change between snapshots from the one before it (or after it), and its time from its
     * payload's name, else the one before's (marked estimated).
     */
    private static Map<String, Object> head(BackupStore store, int version, Path payload) throws IOException {
        TreeMap<Integer, Path> manifests = store.manifestFiles();
        Integer near = manifests.lowerKey(version) != null ? manifests.lowerKey(version) : manifests.higherKey(version);
        Map<String, Object> other = near == null ? new LinkedHashMap<>() : Manifests.loadMain(store, near);
        Map<String, Object> head = new LinkedHashMap<>();
        head.put("version", (long) version);
        head.put("name", null);
        for (String k : new String[]{"snapshot_kind", "minecraft_version", "data_version", "world_name"}) {
            head.put(k, other.get(k));
        }
        String created = null;
        if (payload != null) {
            Matcher m = PAYLOAD_NAME.matcher(payload.getFileName().toString());
            if (m.matches()) {
                try {
                    created = ZonedDateTime.parse(m.group(1), STAMP).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                } catch (RuntimeException e) {
                    created = null;
                }
            }
        }
        boolean estimated = created == null;
        if (estimated) {
            created = other.get("created_at") instanceof String ? (String) other.get("created_at")
                    : ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        }
        head.put("created_at", created);
        head.put("enable_diffs", other.getOrDefault("enable_diffs", Boolean.TRUE));
        if (other.containsKey("keys_exact")) {
            head.put("keys_exact", other.get("keys_exact"));
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        Map<String, Object> rebuilt = new LinkedHashMap<>();
        rebuilt.put("reason", "manifest lost");
        rebuilt.put("from", payload != null ? "payload" : "rows");
        rebuilt.put("at", ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        rebuilt.put("created_at_estimated", estimated);
        meta.put(REBUILT_KEY, rebuilt);
        if (payload != null) {
            // Its private section: under its own number if the private section has one.
            Path privateStore = PrivateData.store(store.root);
            if (!PrivateData.isPrivateStore(store.root) && Files.isRegularFile(privateStore.resolve(BackupStore.DB_FILENAME))) {
                try (BackupStore priv = PrivateData.openReadOnly(store)) {
                    if (priv.manifestFiles().containsKey(version)) {
                        meta.put(SnapshotCreator.PRIVATE_SNAPSHOT_KEY, (long) version);
                    } else if (other.get("metadata") instanceof Map
                            && ((Map<?, ?>) other.get("metadata")).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY) != null && near != null && near < version) {
                        meta.put(SnapshotCreator.PRIVATE_SNAPSHOT_KEY, ((Map<?, ?>) other.get("metadata")).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY));
                    }
                }
            }
        }
        head.put("metadata", meta);
        head.put("engine", "java");
        Manifests.putWriter(head);
        return head;
    }
}
