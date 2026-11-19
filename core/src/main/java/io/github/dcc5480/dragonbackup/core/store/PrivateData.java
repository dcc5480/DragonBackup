package io.github.dcc5480.dragonbackup.core.store;

import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a store keeps for this machine only, in {@code <store>/private/} (store format 9):
 * for each snapshot ({@code private/snapshots/<manifest name>}) the paths of the folders it
 * came from, of the stores it links to and of the rule files it used, who asked for it and
 * where an import came from; and the logs with the mods' status files ({@code private/logs/}).
 *
 * <p>The manifests hold no absolute path. A link to another store in the same backup folder
 * (a world store's environment store) is kept in the manifest relative to that folder as
 * well, so a store copied without {@code private/}, to share it or to move it, still
 * restores, links included.
 */
public final class PrivateData {
    public static final String DIR = "private";
    /** Manifest metadata kept in the private file instead. */
    public static final List<String> KEYS = Collections.unmodifiableList(Arrays.asList(
            "world_root", "environment_root", "linked_world_root", "linked_world_roots", "linked_environment_root",
            "environment_store", "linked_world_store", "linked_environment_store", "policy_files", "initiated_by",
            "import_source", "symlinks", "policy_rules"));
    /** Links to other stores: also in the manifest, relative to the backup folder, when inside it. */
    public static final List<String> STORE_LINKS = Collections.unmodifiableList(Arrays.asList(
            "environment_store", "linked_world_store", "linked_environment_store"));

    private PrivateData() {
    }

    public static Path dir(Path storeRoot) {
        return storeRoot.resolve(DIR);
    }

    /**
     * The private store: a store of its own (store format 10) holding the files rules mark
     * private ("?"), which snapshots name by "private_snapshot" in their metadata.
     */
    public static Path store(Path storeRoot) {
        return dir(storeRoot).resolve("store");
    }

    /**
     * A store's private part, opened for writing (made if missing), once it is known to be
     * this store's: a private part takes its store's identity (BackupStore.storeId) when first
     * opened, and one with another's is refused. A store made again beside an old private/
     * folder would otherwise number its snapshots over the old private ones.
     */
    public static BackupStore open(BackupStore main) throws IOException {
        BackupStore priv = BackupStore.open(store(main.root));
        try {
            String mine = main.storeId();
            String theirs = priv.storeId();
            if (theirs == null && mine != null) {
                priv.setStoreId(mine);
            } else if (theirs != null && !theirs.equals(mine)) {
                throw notOurs(main);
            }
            return priv;
        } catch (IOException | RuntimeException e) {
            priv.close();
            throw e;
        }
    }

    /** A store's private part, opened only to read it, refused as open() refuses it. */
    public static BackupStore openReadOnly(BackupStore main) throws IOException {
        BackupStore priv = BackupStore.openReadOnly(store(main.root));
        String theirs = priv.storeId();
        if (theirs != null && !theirs.equals(main.storeId())) {
            priv.close();
            throw notOurs(main);
        }
        return priv;
    }

    private static IOException notOurs(BackupStore main) {
        return new IOException("The private part in " + store(main.root) + " belongs to another store: it was not made with this"
                + " one's snapshots (as when a store is made again beside an old " + DIR + "/ folder). Move " + DIR
                + "/store elsewhere or delete it, then try again");
    }

    /** Whether a store's root is a private part (as store(storeRoot) names it). */
    public static boolean isPrivateStore(Path root) {
        Path parent = root.toAbsolutePath().normalize().getParent();
        return root.getFileName() != null && root.getFileName().toString().equals("store") && parent != null
                && parent.getFileName() != null && parent.getFileName().toString().equals(DIR);
    }

    public static Path logsDir(Path storeRoot) {
        return dir(storeRoot).resolve("logs");
    }

    /** The private file of the snapshot whose main manifest is manifestPath. */
    public static Path snapshotFile(Path storeRoot, Path manifestPath) {
        return dir(storeRoot).resolve("snapshots").resolve(manifestPath.getFileName().toString());
    }

    /** The backup folder a store is in: its parent, or for an environment store (in _environments/) the parent of that. */
    public static Path backupRoot(Path storeRoot) {
        Path resolved = storeRoot.toAbsolutePath().normalize();
        Path parent = resolved.getParent();
        if (parent != null && parent.getFileName() != null && parent.getFileName().toString().equals("_environments")
                && parent.getParent() != null) {
            return parent.getParent();
        }
        return parent;
    }

    /** A store path as a link relative to storeRoot's backup folder, or null if it is not inside it. */
    static String relativeLink(Path storeRoot, String target) {
        Path t = Paths.get(target);
        if (!t.isAbsolute()) {
            return null;
        }
        Path root = backupRoot(storeRoot);
        Path n = t.normalize();
        if (root == null || !n.startsWith(root) || n.equals(root)) {
            return null;
        }
        return root.relativize(n).toString().replace(File.separatorChar, '/');
    }

    /** Whether a relative link stays inside the backup folder (no "..", not absolute). */
    static boolean insideLink(String link) {
        String s = link.replace('\\', '/');
        if (s.isEmpty() || s.startsWith("/") || (s.length() > 1 && s.charAt(1) == ':')) {
            return false;
        }
        for (String part : s.split("/")) {
            if (part.equals("..")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Takes the private keys out of a manifest's metadata (in place) and returns them; links
     * to stores in the same backup folder stay in the metadata, relative to it.
     */
    public static Map<String, Object> split(Path storeRoot, Map<String, Object> metadata) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : KEYS) {
            if (!metadata.containsKey(key)) {
                continue;
            }
            Object value = metadata.remove(key);
            if (value == null) {
                continue;
            }
            if (STORE_LINKS.contains(key) && value instanceof String) {
                String s = (String) value;
                if (!Paths.get(s).isAbsolute()) {
                    // Already a link (a manifest loaded with its private file and written back).
                    if (insideLink(s)) {
                        metadata.put(key, s);
                    }
                    continue;
                }
                String link = relativeLink(storeRoot, s);
                if (link != null) {
                    metadata.put(key, link);
                }
            }
            out.put(key, value);
        }
        return out;
    }

    private static boolean isStore(Path p) {
        return Files.isRegularFile(p.resolve(BackupStore.DB_FILENAME));
    }

    /**
     * Puts a snapshot's private data back into its metadata (in place), and turns store links
     * into paths: the recorded path if a store is there, otherwise the link resolved against
     * this store's backup folder (a store that was moved or copied without private/).
     */
    public static void merge(Path storeRoot, Map<String, Object> metadata, Map<String, Object> privateData) {
        for (Map.Entry<String, Object> e : privateData.entrySet()) {
            if (!STORE_LINKS.contains(e.getKey())) {
                metadata.put(e.getKey(), e.getValue());
            }
        }
        for (String key : STORE_LINKS) {
            Object recorded = privateData.get(key);
            Object link = metadata.get(key);
            Path resolved = null;
            if (link instanceof String && !Paths.get((String) link).isAbsolute()) {
                Path root = backupRoot(storeRoot);
                resolved = root != null && insideLink((String) link) ? root.resolve((String) link).normalize() : null;
            } else if (link instanceof String) {
                resolved = Paths.get((String) link);  // a manifest from before format 9
            }
            if (recorded instanceof String && (resolved == null || !isStore(resolved) || isStore(Paths.get((String) recorded)))) {
                resolved = Paths.get((String) recorded);
            }
            if (resolved != null) {
                metadata.put(key, resolved.toString());
            } else {
                metadata.remove(key);
            }
        }
    }

    public static Map<String, Object> read(Path storeRoot, Path manifestPath) throws IOException {
        Path file = snapshotFile(storeRoot, manifestPath);
        if (!Files.isRegularFile(file)) {
            return new LinkedHashMap<>();
        }
        return Json.parseObject(new String(FileOps.readAllBytes(file), StandardCharsets.UTF_8));
    }

    /** Writes a snapshot's private data, keeping keys it already had that values does not set. */
    public static void write(Path storeRoot, Path manifestPath, Map<String, Object> values) throws IOException {
        if (values.isEmpty()) {
            return;
        }
        Map<String, Object> data = read(storeRoot, manifestPath);
        data.putAll(values);
        Path file = snapshotFile(storeRoot, manifestPath);
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, Json.write(data, true).getBytes(StandardCharsets.UTF_8));
        FileOps.replaceDurably(tmp, file);
    }

    /**
     * Store format 9: moves every manifest's private metadata into private/snapshots/ and the
     * logs (with the mods' status files) from logs/ into private/logs/.
     */
    @SuppressWarnings("unchecked")
    static void upgrade(Path storeRoot) throws IOException {
        Path snapshots = storeRoot.resolve("snapshots");
        if (Files.isDirectory(snapshots)) {
            List<Path> manifests = new ArrayList<>();
            try (DirectoryStream<Path> s = Files.newDirectoryStream(snapshots, "*.json")) {
                s.forEach(manifests::add);
            }
            for (Path manifestPath : manifests) {
                Map<String, Object> manifest = Json.parseObject(new String(FileOps.readAllBytes(manifestPath), StandardCharsets.UTF_8));
                if (!(manifest.get("metadata") instanceof Map)) {
                    continue;
                }
                Map<String, Object> metadata = (Map<String, Object>) manifest.get("metadata");
                Map<String, Object> values = split(storeRoot, metadata);
                if (values.isEmpty()) {
                    continue;
                }
                write(storeRoot, manifestPath, values);
                Path tmp = manifestPath.resolveSibling(manifestPath.getFileName() + ".tmp");
                Files.write(tmp, Json.write(manifest, false).getBytes(StandardCharsets.UTF_8));
                Files.move(tmp, manifestPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
        }
        moveLogs(storeRoot.resolve("logs"), logsDir(storeRoot));
    }

    /** Moves an old logs folder into the new one; a log both have keeps the old lines first. */
    static void moveLogs(Path from, Path to) throws IOException {
        if (!Files.isDirectory(from)) {
            return;
        }
        Files.createDirectories(to);
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(from)) {
            s.forEach(entries::add);
        }
        for (Path entry : entries) {
            Path target = to.resolve(entry.getFileName().toString());
            if (Files.isDirectory(entry)) {
                moveLogs(entry, target);
            } else if (!Files.exists(target)) {
                Files.move(entry, target);
            } else {
                byte[] old = Files.readAllBytes(entry);
                byte[] current = Files.readAllBytes(target);
                byte[] joined = Arrays.copyOf(old, old.length + current.length);
                System.arraycopy(current, 0, joined, old.length, current.length);
                Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
                Files.write(tmp, joined);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                Files.delete(entry);
            }
        }
        try {
            Files.delete(from);
        } catch (IOException ignored) {
            // something else appeared in it meanwhile; it stays
        }
    }
}
