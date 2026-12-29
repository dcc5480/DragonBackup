package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.snapshot.LargeFiles;
import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.SnapshotCreator;
import io.github.dcc5480.dragonbackup.core.snapshot.SourceScan;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.util.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Finds, among an import's sources, backups that hold only the files changed since an earlier
 * one (incremental: since the one before; differential: since the last full one), as some backup
 * mods make. Taken for whole worlds they would lose everything that had not changed. Nothing
 * inside such a zip says so, so it is told by how its files are named and laid out where a mod
 * records it, and else by what it holds.
 */
final class ChangedFilesOnly {
    /** What the source needs before it, the full backup first; empty if nothing shows that. */
    final List<String> before;
    /** How it was told, for the warning ("its name says so"). */
    final String because;

    private ChangedFilesOnly(List<String> before, String because) {
        this.before = before;
        this.because = because;
    }

    static ChangedFilesOnly asked() {
        return new ChangedFilesOnly(Collections.<String>emptyList(), "--incremental names it");
    }

    /**
     * By the file's (or folder's) name and the files beside it, or null: a metadata.json listing
     * it among a full backup's children; or a name ending in -partial, beside ones ending in -full.
     */
    static ChangedFilesOnly byName(String source, boolean url) {
        String label = ImportSources.label(source).toLowerCase(Locale.ROOT);
        if (url) {
            return label.endsWith("-partial") ? new ChangedFilesOnly(Collections.<String>emptyList(), "its name says so") : null;
        }
        Path file = Paths.get(source);
        Path folder = file.getParent();
        if (folder == null) {
            return null;
        }
        Path metadata = folder.resolve("metadata.json");
        if (Files.isRegularFile(metadata)) {
            try {
                Map<String, Object> chain = Json.parseObject(Files.readAllBytes(metadata));
                Object children = chain.get("children");
                String name = file.getFileName().toString();
                if (children instanceof List && ((List<?>) children).contains(name)) {
                    List<String> before = new ArrayList<>();
                    if (chain.get("fullBackup") instanceof String) {
                        before.add(folder.resolve((String) chain.get("fullBackup")).normalize().toString());
                    }
                    if (!"DIFFERENTIAL".equals(chain.get("backupType"))) {
                        for (Object c : ((List<?>) children).subList(0, ((List<?>) children).indexOf(name))) {
                            before.add(folder.resolve(String.valueOf(c)).normalize().toString());
                        }
                    }
                    return new ChangedFilesOnly(before, "metadata.json beside it says so");
                }
            } catch (IOException | RuntimeException e) {
                // some other metadata.json
            }
        }
        if (!label.endsWith("-partial")) {
            return null;
        }
        List<String> before = new ArrayList<>();
        try (java.util.stream.Stream<Path> children = Files.list(folder)) {
            List<Path> all = new ArrayList<>();
            children.forEach(all::add);
            Collections.sort(all);  // their names hold the time
            for (Path p : all) {
                String l = ImportSources.label(p.toString()).toLowerCase(Locale.ROOT);
                if (p.equals(file)) {
                    break;
                }
                if (l.startsWith("incomplete")) {
                    continue;  // one that was being written
                }
                if (l.endsWith("-full")) {
                    before.clear();
                    before.add(p.toString());
                } else if (l.endsWith("-partial") && !String.valueOf(folder.getFileName()).equalsIgnoreCase("differential")) {
                    before.add(p.toString());
                }
            }
        } catch (IOException e) {
            // the name is enough
        }
        return new ChangedFilesOnly(before, "its name says so");
    }

    /** What {@link #byContent} found of a world beside the last whole one before it. */
    static final class Compared {
        /** Told to hold only changed files, or null. */
        ChangedFilesOnly found;
        int regionsMissing;
        int regions;
    }

    /**
     * By what a world holds, beside the last snapshot of the whole world before it (full, number
     * version): it lacks files that one had, and of the region files it has none is as it was
     * then. A copy of a whole world that lost files (chunks trimmed, a dimension reset) nearly
     * always has region files nobody has been near since. A missing file alone tells nothing.
     */
    static Compared byContent(BackupStore store, int version, Map<String, Object> full, Path world) throws IOException {
        Compared result = new Compared();
        Set<String> movedFrom = new HashSet<>();  // where region files Minecraft moved were before
        try (java.util.stream.Stream<Path> files = Files.walk(world)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String from = SnapshotCreator.movedFrom(SourceScan.relative(world, p));
                if (from != null) {
                    movedFrom.add(from);
                }
            }
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        List<Map.Entry<String, Object>> there = new ArrayList<>();
        for (Map.Entry<String, Object> e : entries(full, "regions").entrySet()) {
            if (!SnapshotCreator.holdsChunks(e.getValue())) {
                continue;
            }
            result.regions++;
            if (Files.isRegularFile(world.resolve(e.getKey()))) {
                there.add(e);
            } else if (movedFrom.contains(e.getKey())) {
                result.regions--;  // changed by the update that moved it: tells nothing either way
            } else {
                result.regionsMissing++;
            }
        }
        int filesMissing = 0;
        List<Map.Entry<String, Object>> filesThere = new ArrayList<>();
        for (Map.Entry<String, Object> e : entries(full, "other_files").entrySet()) {
            Manifests.Ref ref = Manifests.parseFileRef(e.getValue());
            if (ref.version == null || ref.removed) {
                continue;
            }
            if (Files.isRegularFile(world.resolve(e.getKey()))) {
                filesThere.add(e);
            } else {
                filesMissing++;
            }
        }
        if (result.regionsMissing == 0 && filesMissing == 0) {
            return result;
        }
        for (Map.Entry<String, Object> e : there) {
            Map<?, ?> entry = (Map<?, ?>) e.getValue();
            Path p = world.resolve(e.getKey());
            if (Long.valueOf(Files.size(p)).equals(entry.get(Manifests.FILE_SIZE_KEY))
                    && SnapshotCreator.hex(XXHash.xxh3Digest(Files.readAllBytes(p))).equals(entry.get(Manifests.FILE_XXH3_KEY))) {
                return result;  // an unchanged region file: a copy of the whole world
            }
        }
        if (result.regionsMissing == 0) {
            // Every region file changed (a small world): by the other files then. Some mods write
            // theirs again at each save as they were, so a few unchanged ones tell nothing.
            int same = 0;
            for (Map.Entry<String, Object> e : filesThere) {
                BackupStore.Row row = store.getFileInfo(e.getKey(), Manifests.parseFileRef(e.getValue()).version);
                same += row != null && row.contentHash != null
                        && Arrays.equals(row.contentHash, LargeFiles.fileHash(world.resolve(e.getKey()))) ? 1 : 0;
            }
            if (filesMissing <= same) {
                return result;
            }
        }
        result.found = new ChangedFilesOnly(Collections.<String>emptyList(), (result.regionsMissing > 0
                ? result.regionsMissing + " of the " + result.regions + " region files" : filesMissing + " of the files") + " of snapshot "
                + version + " are not in it, and none of the region files that are is unchanged");
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entries(Map<String, Object> manifest, String key) {
        Object v = manifest.get(key);
        return v instanceof Map ? (Map<String, Object>) v : Collections.<String, Object>emptyMap();
    }
}
