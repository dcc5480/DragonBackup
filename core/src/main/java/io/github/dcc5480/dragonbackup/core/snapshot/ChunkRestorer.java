package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.io.RegionFile;
import io.github.dcc5480.dragonbackup.core.io.RegionWriter;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Restores a rectangle of chunks from a snapshot into an existing world, in place. Chunks
 * outside the range keep their exact bytes; chunks inside are replaced by the snapshot's
 * version or removed if it had none. Original region
 * files are copied to a backup folder first; 1.17+ entities/ and poi/ chunks follow.
 *
 * <p>Safety checks (skipped with force): chunks saved by a newer Minecraft version than
 * the world are refused, as are 1.7.10 Forge worlds whose block/item id maps conflict.
 *
 * <p>Region files the rules made private are read from the snapshot's private section, as a
 * whole restore reads them; a store copied without its private section refuses to restore
 * a folder it then has no listing for, instead of removing its chunks.
 */
public final class ChunkRestorer {
    private ChunkRestorer() {
    }

    public static final String[] RELATED_FOLDERS = {"entities", "poi"};

    /**
     * A snapshot's listing with its private section's (see SnapshotCreator.backUpPrivateFiles),
     * and the store each key is read from.
     */
    private static final class Parts implements java.io.Closeable {
        final BackupStore store;
        final Map<String, Object> regions = new LinkedHashMap<>();
        final Map<String, Object> otherFiles = new LinkedHashMap<>();
        final java.util.Set<String> privateKeys = new HashSet<>();
        BackupStore privateStore;
        /** The snapshot names a private section that the store does not have. */
        boolean privateMissing;

        @SuppressWarnings("unchecked")
        Parts(BackupStore store, Map<String, Object> manifest, boolean open) throws IOException {
            this.store = store;
            regions.putAll((Map<String, Object>) manifest.get("regions"));
            otherFiles.putAll((Map<String, Object>) manifest.get("other_files"));
            Object meta = manifest.get("metadata");
            Object version = meta instanceof Map ? ((Map<?, ?>) meta).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY) : null;
            if (!(version instanceof Number)) {
                return;
            }
            Path path = PrivateData.store(store.root);
            if (!Files.isDirectory(path)) {
                privateMissing = true;
                return;
            }
            BackupStore priv = PrivateData.openReadOnly(store);
            try {
                Map<String, Object> part = Manifests.load(priv, ((Number) version).intValue());
                for (String listing : new String[]{"regions", "other_files"}) {
                    Map<String, Object> entries = (Map<String, Object>) part.get(listing);
                    privateKeys.addAll(entries.keySet());
                    (listing.equals("regions") ? regions : otherFiles).putAll(entries);
                }
            } catch (IOException | RuntimeException e) {
                priv.close();
                throw e;
            }
            if (open) {
                privateStore = priv;
            } else {
                priv.close();
            }
        }

        BackupStore storeOf(String key) {
            return privateKeys.contains(key) ? privateStore : store;
        }

        @Override
        public void close() {
            if (privateStore != null) {
                privateStore.close();
            }
        }
    }

    /** The region files a snapshot lists, its private section's included (what restore-chunks can restore). */
    public static Map<String, Object> allRegions(BackupStore store, Map<String, Object> manifest) throws IOException {
        return new Parts(store, manifest, false).regions;
    }

    /** Region folders of a dimension relative to a save folder: before Minecraft 26.1, and from 26.1. */
    static List<String> dimensionRegionFolders(String dimension) {
        int colon = dimension.lastIndexOf(':');
        String namespace = colon < 0 ? "" : dimension.substring(0, colon);
        String name = dimension.substring(colon + 1);
        if (name.equals("nether")) {
            name = "the_nether";
        } else if (name.equals("end")) {
            name = "the_end";
        }
        if (namespace.isEmpty() || namespace.equals("minecraft")) {
            switch (name) {
                case "overworld":
                    return Arrays.asList("region", "dimensions/minecraft/overworld/region");
                case "the_nether":
                    return Arrays.asList("DIM-1/region", "dimensions/minecraft/the_nether/region");
                case "the_end":
                    return Arrays.asList("DIM1/region", "dimensions/minecraft/the_end/region");
                default:
                    break;
            }
        }
        return Collections.singletonList("dimensions/" + (namespace.isEmpty() ? "minecraft" : namespace) + "/" + name + "/region");
    }

    /**
     * The region folder (store key prefix) to restore. A value containing '/' (or plain
     * "region") is a folder and used as given. Otherwise it names a dimension, found in the
     * snapshot either at the top level or inside one save folder of a multi-folder snapshot
     * (Bukkit keeps {@code <world>_nether/DIM-1/region} before 26.1).
     */
    public static String resolveRegionDir(Map<String, Object> regions, Path world, String dimension) {
        if (dimension.contains("/") || dimension.equals("region")) {
            return BackupStore.normalizeKey(dimension).replaceAll("/+$", "");
        }
        List<String> candidates = dimensionRegionFolders(dimension);
        java.util.TreeSet<String> found = new java.util.TreeSet<>();
        for (String key : regions.keySet()) {
            String k = BackupStore.normalizeKey(key);
            int slash = k.lastIndexOf('/');
            String folder = slash < 0 ? "" : k.substring(0, slash);
            for (String c : candidates) {
                // A prefix is one save folder of a multi-folder snapshot; DIM<n> folders are
                // dimensions of a single save (DIM-1/region is the nether, not an overworld).
                if (folder.equals(c) || (folder.endsWith("/" + c)
                        && isSaveFolderName(folder.substring(0, folder.length() - c.length() - 1)))) {
                    found.add(folder);
                }
            }
        }
        if (found.isEmpty()) {
            for (String c : candidates) {
                if (Files.isDirectory(world.resolve(c))) {
                    found.add(c);
                }
            }
        }
        if (found.size() == 1) {
            return found.first();
        }
        if (found.isEmpty()) {
            throw new IllegalArgumentException("The snapshot has no chunks of dimension " + dimension + " (looked for "
                    + String.join(", ", candidates) + "); give the region folder instead");
        }
        throw new IllegalArgumentException("Dimension " + dimension + " is in several world folders (" + String.join(", ", found)
                + "); give the region folder instead");
    }

    private static boolean isSaveFolderName(String prefix) {
        return prefix.indexOf('/') < 0 && !prefix.matches("DIM-?\\d+");
    }

    /** level.dat of the save folder holding regionDir (in a multi-folder snapshot, that folder's own). */
    static String levelDatKey(String regionDir, Map<String, Object> otherFiles) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (String k : otherFiles.keySet()) {
            keys.add(BackupStore.normalizeKey(k));
        }
        String[] parts = regionDir.split("/");
        for (int i = parts.length - 1; i > 0; i--) {
            String dir = String.join("/", Arrays.copyOfRange(parts, 0, i)) + "/";
            for (String name : new String[]{"level.dat", "level.dat_old"}) {
                if (keys.contains(dir + name)) {
                    return dir + name;
                }
            }
        }
        return keys.contains("level.dat") || !keys.contains("level.dat_old") ? "level.dat" : "level.dat_old";
    }

    /** Exit code of restore-chunks when a safety check refuses the restore. */
    public static final int REFUSED_EXIT_CODE = 3;

    /** A safety check failed (newer Minecraft version, conflicting block ids); force restores anyway. */
    public static class RefusedException extends IOException {
        private static final long serialVersionUID = 1L;

        public RefusedException(String message) {
            super(message);
        }
    }

    /** A chunk too large for its region file lives in c.<x>.<z>.mcc beside it; its entry's compression byte has this bit. */
    static final int EXTERNAL_CHUNK_FLAG = 0x80;
    private static final java.util.regex.Pattern REGION_NAME = java.util.regex.Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mc[ar]");

    static boolean isExternal(byte[] blob) {
        return blob != null && blob.length > 4 && (blob[4] & EXTERNAL_CHUNK_FLAG) != 0;
    }

    /** The store key of the .mcc file for local chunk (lx, lz) of a region, or null. */
    static String externalChunkKey(String regionKey, int lx, int lz) {
        int slash = regionKey.lastIndexOf('/');
        java.util.regex.Matcher m = REGION_NAME.matcher(regionKey.substring(slash + 1));
        if (!m.matches()) {
            return null;
        }
        int cx = Integer.parseInt(m.group(1)) * 32 + lx;
        int cz = Integer.parseInt(m.group(2)) * 32 + lz;
        return regionKey.substring(0, slash + 1) + "c." + cx + "." + cz + ".mcc";
    }

    /** The c.&lt;x&gt;.&lt;z&gt;.mcc file of local chunk (lx, lz) of a region file, or null if its name is not r.x.z.mc?. */
    static java.nio.file.Path externalChunkPath(java.nio.file.Path regionPath, int lx, int lz) {
        String key = externalChunkKey(regionPath.getFileName().toString(), lx, lz);
        return key == null ? null : regionPath.resolveSibling(key);
    }

    /** What a restore did (or would do, for a dry run). */
    public static final class Report {
        public int chunksRestored;
        public int chunksRemoved;
        public final List<String> regionsWritten = new ArrayList<>();
        public final List<String> warnings = new ArrayList<>();
        public Path backupDir;
    }

    private static Map<String, Object> level(byte[] data) {
        if (data == null || data.length == 0) {
            return null;
        }
        try {
            return Nbt.parse(Compression.decompressNbtContainer(data).raw).value;
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<Long, String> fmlIds(Map<String, Object> level) {
        Map<Long, String> out = new LinkedHashMap<>();
        if (level == null || !(level.get("FML") instanceof Map)) {
            return out;
        }
        Object items = ((Map<?, ?>) level.get("FML")).get("ItemData");
        if (!(items instanceof List)) {
            return out;
        }
        for (Object entry : (List<?>) items) {
            if (entry instanceof Map && ((Map<?, ?>) entry).containsKey("K") && ((Map<?, ?>) entry).containsKey("V")) {
                Object v = ((Map<?, ?>) entry).get("V");
                if (v instanceof Number) {
                    out.put(((Number) v).longValue(), String.valueOf(((Map<?, ?>) entry).get("K")));
                }
            }
        }
        return out;
    }

    private static Long dataVersion(Map<String, Object> level) {
        if (level == null || !(level.get("Data") instanceof Map)) {
            return null;
        }
        Object dv = ((Map<?, ?>) level.get("Data")).get("DataVersion");
        return dv instanceof Number ? ((Number) dv).longValue() : null;
    }

    private static Long chunkDataVersion(byte[] blob) {
        byte[] raw = Compression.decompressChunk(blob);
        if (raw == null) {
            return null;
        }
        Object dv = Nbt.parse(raw).value.get("DataVersion");
        return dv instanceof Number ? ((Number) dv).longValue() : null;
    }

    @SuppressWarnings("unchecked")
    public static Report restore(BackupStore store, int version, Path world, int x1, int z1, int x2, int z2,
                                 String regionDir, boolean includeRelated, boolean force, boolean dryRun,
                                 Path backupRoot) throws IOException {
        return restore(store, version, world, x1, z1, x2, z2, regionDir, includeRelated, force, dryRun, backupRoot,
                io.github.dcc5480.dragonbackup.core.edit.EditProgress.NONE);
    }

    /** As above, telling progress of each chunk read from the store and each region file written. */
    public static Report restore(BackupStore store, int version, Path world, int x1, int z1, int x2, int z2,
                                 String regionDir, boolean includeRelated, boolean force, boolean dryRun,
                                 Path backupRoot, io.github.dcc5480.dragonbackup.core.edit.EditProgress progress) throws IOException {
        Map<String, Object> manifest = Manifests.load(store, version);
        try (Parts parts = new Parts(store, manifest, true)) {
            return restore(parts, manifest, version, world, x1, z1, x2, z2, regionDir, includeRelated, force, dryRun, backupRoot,
                    progress);
        }
    }

    private static Report restore(Parts parts, Map<String, Object> manifest, int version, Path world, int x1, int z1, int x2, int z2,
                                  String regionDir, boolean includeRelated, boolean force, boolean dryRun,
                                  Path backupRoot, io.github.dcc5480.dragonbackup.core.edit.EditProgress progress) throws IOException {
        Map<String, Object> regions = parts.regions;
        Manifests.checkSafeKey(regionDir);
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        List<String> notes = new ArrayList<>();
        ChunkRange held = ChunkRange.fromManifest(manifest);
        if (held != null && (!held.regionDir.equals(regionDir.replaceAll("/+$", "")) || minX < held.minX || maxX > held.maxX
                || minZ < held.minZ || maxZ > held.maxZ)) {
            Integer base = ChunkRange.baseSnapshot(manifest);
            notes.add("snapshot " + version + " is a chunk range backup of " + held.describe() + "; chunks outside it are as in "
                    + (base != null ? "snapshot " + base : "no earlier snapshot (it lists none of them)"));
        }

        Map<String, Object> otherFiles = parts.otherFiles;
        String levelKey = levelDatKey(regionDir.replaceAll("/+$", ""), otherFiles);
        Path levelPath = world.resolve(levelKey);
        Map<String, Object> targetLevel = level(Files.exists(levelPath) ? Files.readAllBytes(levelPath) : null);
        Map<String, Object> snapshotLevel = null;
        Object levelRef = otherFiles.get(levelKey);
        if (levelRef != null) {
            Manifests.Ref ref = Manifests.parseFileRef(levelRef);
            if (ref.version != null && !ref.removed) {
                snapshotLevel = level(Chains.fileData(parts.storeOf(levelKey), levelKey, ref.version));
            }
        }
        List<String> problems = new ArrayList<>();
        Map<Long, String> targetIds = fmlIds(targetLevel);
        Map<Long, String> snapshotIds = fmlIds(snapshotLevel);
        List<String> conflicts = new ArrayList<>();
        int conflictCount = 0;
        for (Map.Entry<Long, String> e : snapshotIds.entrySet()) {
            String other = targetIds.get(e.getKey());
            if (other != null && !other.equals(e.getValue())) {
                conflictCount++;
                if (conflicts.size() < 5) {
                    conflicts.add(e.getKey() + ": " + e.getValue() + " vs " + other);
                }
            }
        }
        if (conflictCount > 0) {
            problems.add("block/item id maps differ for " + conflictCount + " ids (" + String.join(", ", conflicts) + ")");
        }
        Long targetDataVersion = dataVersion(targetLevel);

        String base = regionDir.replaceAll("/+$", "");
        if (parts.privateMissing && regions.keySet().stream().noneMatch(k -> k.startsWith(base + "/"))) {
            throw new IOException("The snapshot has no region files in " + base + " and its private section (" + PrivateData.DIR
                    + "/store) is missing, as when the store was copied without " + PrivateData.DIR + "/; they may be there");
        }
        List<String> folders = new ArrayList<>();
        folders.add(base);
        if (includeRelated && base.endsWith("region")) {
            String parent = base.substring(0, base.length() - "region".length());
            for (String f : RELATED_FOLDERS) {
                folders.add(parent + f);
            }
        }
        LinkedHashMap<String, LinkedHashMap<Integer, byte[]>> plan = new LinkedHashMap<>();
        // Contents of the .mcc files of oversized chunks stored as chunks (store format 5).
        Map<String, Map<Integer, byte[]>> mccPlan = new HashMap<>();
        // Folders the snapshot has no region files in (entities/ before 1.17) take no time.
        List<String> stored = new ArrayList<>();
        for (String folder : folders) {
            if (regions.keySet().stream().anyMatch(k -> k.startsWith(folder + "/"))) {
                stored.add(folder);
            }
        }
        progress.stage("Reading chunks", (long) (maxX - minX + 1) * (maxZ - minZ + 1) * stored.size(), 0);
        for (String folder : folders) {
            boolean counted = stored.contains(folder);
            LinkedHashMap<String, List<int[]>> byRegion = new LinkedHashMap<>();
            for (int cx = minX; cx <= maxX; cx++) {
                for (int cz = minZ; cz <= maxZ; cz++) {
                    String key = BackupStore.normalizeKey(folder + "/r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
                    byRegion.computeIfAbsent(key, k -> new ArrayList<>()).add(new int[]{cx & 31, cz & 31});
                }
            }
            for (Map.Entry<String, List<int[]>> e : byRegion.entrySet()) {
                String key = e.getKey();
                Object entry = regions.get(key);
                if (entry == null) {
                    String mcr = key.substring(0, key.length() - 4) + ".mcr";
                    if (regions.get(mcr) != null || Files.exists(world.resolve(mcr))) {
                        key = mcr;
                        entry = regions.get(mcr);
                    }
                }
                Manifests.Ref asFile = otherFiles.get(key) == null ? null : Manifests.parseFileRef(otherFiles.get(key));
                if (asFile != null && asFile.version != null && !asFile.removed && !(entry instanceof Map && hasChunks((Map<String, Object>) entry))
                        && mayHoldChunks(parts.storeOf(key), key, asFile.version)) {
                    // Not chunk by chunk, so which chunks it held is not known here: they are not
                    // taken for absent, which would delete the world's.
                    problems.add(key + " was damaged when it was backed up, so the snapshot holds it as a whole file only"
                            + " (restore-files gives it); its chunks are left as they are");
                    continue;
                }
                LinkedHashMap<Integer, byte[]> regionPlan = plan.computeIfAbsent(key, k -> new LinkedHashMap<>());
                BackupStore store = parts.storeOf(key);
                ChunkFinisher finisher = new ChunkFinisher(store, key, entry);
                for (int[] local : e.getValue()) {
                    byte[] blob = null;
                    Object refObj = entry instanceof Map ? ((Map<String, Object>) entry).get(local[0] + "," + local[1]) : null;
                    if (refObj != null) {
                        Manifests.Ref ref = Manifests.parseChunkRef(refObj);
                        if (ref.version != null && !ref.removed) {
                            blob = Chains.chunkBlob(store, Manifests.rowsRegion(key, entry), local[0], local[1], ref.version);
                            if (blob == null) {
                                throw new IOException("Could not rebuild " + key + ":" + local[0] + "," + local[1] + " from the store");
                            }
                            ChunkFinisher.Finished finished = finisher.finish(local[0] + "," + local[1], blob);
                            blob = finished.blob;
                            byte[] full = blob;
                            if (finished.mcc != null) {
                                mccPlan.computeIfAbsent(key, k -> new HashMap<>()).put(local[0] + local[1] * 32, finished.mcc);
                                full = ChunkFinisher.joinExternal(blob, finished.mcc);
                            } else if (isExternal(blob)) {
                                String mccKey = externalChunkKey(key, local[0], local[1]);
                                Manifests.Ref mccRef = mccKey == null ? null : Manifests.parseFileRef(otherFiles.get(mccKey));
                                if (mccRef == null || mccRef.version == null || mccRef.removed) {
                                    throw new IOException("Chunk " + key + ":" + local[0] + "," + local[1]
                                            + " is stored in an external .mcc file the snapshot does not have");
                                }
                            }
                            Long chunkDv = chunkDataVersion(full);
                            if (targetDataVersion != null && chunkDv != null && chunkDv > targetDataVersion) {
                                problems.add(key + ":" + local[0] + "," + local[1] + " was saved by a newer Minecraft version (DataVersion "
                                        + chunkDv + " > world " + targetDataVersion + ")");
                            }
                        }
                    }
                    regionPlan.put(local[0] + local[1] * 32, blob);
                    if (counted) {
                        progress.items(1);
                    }
                }
            }
        }
        if (!problems.isEmpty() && !force) {
            throw new RefusedException("Refusing chunk restore (use --force to override): "
                    + String.join("; ", problems.subList(0, Math.min(10, problems.size()))));
        }
        Report report = new Report();
        report.warnings.addAll(notes);
        report.warnings.addAll(problems);
        if (dryRun) {
            for (Map<Integer, byte[]> p : plan.values()) {
                for (byte[] b : p.values()) {
                    if (b != null) {
                        report.chunksRestored++;
                    } else {
                        report.chunksRemoved++;
                    }
                }
            }
            return report;
        }
        Path backupDir = backupRoot != null ? backupRoot : world.toAbsolutePath().getParent().resolve(
                world.getFileName() + ".chunk-restore-backup-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        progress.stage("Writing region files", plan.size(), 0);
        List<Path[]> changed = new ArrayList<>();
        try {
            writeRegions(parts, world, regions, otherFiles, plan, mccPlan, backupDir, report, progress, changed);
        } catch (IOException | RuntimeException e) {
            // The files done already go back: a world half restored is neither one thing nor the other.
            List<String> left = new ArrayList<>();
            for (int i = changed.size() - 1; i >= 0; i--) {
                Path file = changed.get(i)[0];
                Path copy = changed.get(i)[1];
                try {
                    if (copy == null) {
                        Files.deleteIfExists(file);
                    } else {
                        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                        Files.copy(copy, tmp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                        FileOps.replaceWithRetries(tmp, file);
                    }
                } catch (IOException | RuntimeException failed) {
                    left.add(world.relativize(file).toString().replace('\\', '/'));
                }
            }
            throw new IOException(e.getMessage() + (left.isEmpty() ? "; the world was left as it was"
                    : "; these files could not be put back, and their originals are in " + backupDir + ": " + String.join(", ", left)), e);
        }
        return report;
    }

    /**
     * Whether a region file stored whole may hold chunks. The game leaves region files of no
     * bytes (a poi/ or entities/ file it opened and had nothing to put in), which are stored
     * whole too and are not damaged: they hold none, as one whose table of chunks is all zeros.
     */
    private static boolean mayHoldChunks(BackupStore store, String key, int version) {
        byte[] data;
        try {
            data = Chains.fileData(store, key, version);
        } catch (IOException e) {
            return true;  // a large file, or one that cannot be read
        }
        if (data == null) {
            return true;
        }
        for (int i = 0; i < Math.min(4096, data.length); i++) {
            if (data[i] != 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasChunks(Map<String, Object> entry) {
        for (String k : entry.keySet()) {
            if (!k.startsWith("_")) {
                return true;
            }
        }
        return false;
    }

    /** Writes each region file (and .mcc file) of the plan; changed gets each file about to be, with the copy of what it was (null: none). */
    private static void writeRegions(Parts parts, Path world, Map<String, Object> regions, Map<String, Object> otherFiles,
                                     Map<String, LinkedHashMap<Integer, byte[]>> plan, Map<String, Map<Integer, byte[]>> mccPlan,
                                     Path backupDir, Report report, io.github.dcc5480.dragonbackup.core.edit.EditProgress progress, List<Path[]> changed) throws IOException {
        for (Map.Entry<String, LinkedHashMap<Integer, byte[]>> e : plan.entrySet()) {
            progress.items(1);
            String key = e.getKey();
            Map<Integer, byte[]> regionPlan = e.getValue();
            Path path = world.resolve(key);
            byte[] snapshotTable = null;
            Object entry = regions.get(key);
            BackupStore store = parts.storeOf(key);
            if (entry instanceof Map && ((Map<?, ?>) entry).get(Manifests.TIMESTAMPS_KEY) instanceof Long) {
                snapshotTable = store.getTimestamps(Manifests.rowsRegion(key, entry), (int) (long) (Long) ((Map<?, ?>) entry).get(Manifests.TIMESTAMPS_KEY));
            }
            LinkedHashMap<Integer, byte[]> existing = new LinkedHashMap<>();
            LinkedHashMap<Integer, Integer> existingTs = new LinkedHashMap<>();
            if (Files.exists(path)) {
                keepCopy(path, backupDir.resolve(key));
                report.backupDir = backupDir;
                RegionFile region = new RegionFile(path);
                for (int x = 0; x < 32; x++) {
                    for (int z = 0; z < 32; z++) {
                        byte[] blob;
                        try {
                            blob = region.chunkBlob(x, z);
                        } catch (IOException damaged) {
                            // Damaged in the world: often why chunks are restored.
                            blob = null;
                            if (!regionPlan.containsKey(x + z * 32)) {
                                report.warnings.add(key + ":" + x + "," + z + " is damaged in the world and was left out ("
                                        + damaged.getMessage() + "); the region file as it was is in " + backupDir);
                            }
                        }
                        if (blob != null) {
                            existing.put(x + z * 32, blob);
                            existingTs.put(x + z * 32, region.timestamp(x, z));
                        }
                    }
                }
            }
            boolean anyRestore = false;
            for (byte[] b : regionPlan.values()) {
                if (b != null) {
                    anyRestore = true;
                }
            }
            if (existing.isEmpty() && !anyRestore) {
                continue;
            }
            RegionWriter writer = new RegionWriter();
            for (Map.Entry<Integer, byte[]> c : existing.entrySet()) {
                if (!regionPlan.containsKey(c.getKey())) {
                    writer.addChunk(c.getKey() % 32, c.getKey() / 32, c.getValue(), existingTs.get(c.getKey()));
                }
            }
            for (Map.Entry<Integer, byte[]> c : regionPlan.entrySet()) {
                int idx = c.getKey();
                if (c.getValue() == null) {
                    if (existing.containsKey(idx)) {
                        report.chunksRemoved++;
                    }
                    continue;
                }
                int ts = 0;
                if (snapshotTable != null) {
                    int i = idx * 4;
                    ts = ((snapshotTable[i] & 0xFF) << 24) | ((snapshotTable[i + 1] & 0xFF) << 16)
                            | ((snapshotTable[i + 2] & 0xFF) << 8) | (snapshotTable[i + 3] & 0xFF);
                }
                writer.addChunk(idx % 32, idx / 32, c.getValue(), ts);
                report.chunksRestored++;
            }
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            writer.write(tmp);
            changed.add(new Path[]{path, Files.exists(path) ? backupDir.resolve(key) : null});
            FileOps.replaceWithRetries(tmp, path);
            syncExternalChunks(parts, world, key, regionPlan, otherFiles, backupDir, report,
                    mccPlan.getOrDefault(key, java.util.Collections.emptyMap()), changed);
            report.regionsWritten.add(key);
        }
    }

    /**
     * Copies a file before the restore changes it, unless a copy is already there: that one
     * is the original, from a run of the same restore that was cut short (the mods run it
     * again at the next start), and the file now holds what that run wrote.
     */
    private static void keepCopy(Path file, Path copy) throws IOException {
        if (Files.exists(copy)) {
            return;
        }
        Files.createDirectories(copy.getParent());
        Path tmp = copy.resolveSibling(copy.getFileName() + ".tmp");
        Files.copy(file, tmp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        Files.move(tmp, copy, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * Puts each restored chunk's .mcc file in place (or removes a stale one, as Minecraft
     * does when it writes a chunk back into the region file). Existing files are backed up.
     * The contents come from the chunk itself, or failing that from the snapshot's copy of the
     * file.
     */
    private static void syncExternalChunks(Parts parts, Path world, String key, Map<Integer, byte[]> regionPlan,
                                           Map<String, Object> otherFiles, Path backupDir, Report report,
                                           Map<Integer, byte[]> mccData, List<Path[]> changed) throws IOException {
        for (Map.Entry<Integer, byte[]> c : regionPlan.entrySet()) {
            String mccKey = externalChunkKey(key, c.getKey() % 32, c.getKey() / 32);
            if (mccKey == null) {
                return;
            }
            Path mcc = world.resolve(mccKey);
            boolean external = isExternal(c.getValue());
            if (Files.exists(mcc)) {
                keepCopy(mcc, backupDir.resolve(mccKey));
                report.backupDir = backupDir;
                changed.add(new Path[]{mcc, backupDir.resolve(mccKey)});
                if (!external) {
                    Files.delete(mcc);
                }
            }
            if (external) {
                byte[] data = mccData.get(c.getKey());
                if (data == null) {
                    Manifests.Ref ref = Manifests.parseFileRef(otherFiles.get(mccKey));
                    data = Chains.fileData(parts.storeOf(mccKey), mccKey, ref.version);
                }
                Path tmp = mcc.resolveSibling(mcc.getFileName() + ".tmp");
                Files.write(tmp, data);
                if (!Files.exists(mcc)) {
                    changed.add(new Path[]{mcc, null});
                }
                FileOps.replaceWithRetries(tmp, mcc);
            }
        }
    }
}
