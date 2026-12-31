package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.snapshot.ChunkRestorer;
import io.github.dcc5480.dragonbackup.core.snapshot.CopyIndex;
import io.github.dcc5480.dragonbackup.core.snapshot.KeptFiles;
import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.Preserve;
import io.github.dcc5480.dragonbackup.core.snapshot.Restorer;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.snapshot.SnapshotCreator;
import io.github.dcc5480.dragonbackup.core.snapshot.SourceScan;
import io.github.dcc5480.dragonbackup.core.snapshot.Validator;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.PortableNames;
import io.github.dcc5480.dragonbackup.core.util.DiskFull;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;
import io.github.dcc5480.dragonbackup.core.util.Log;
import io.github.dcc5480.dragonbackup.core.util.SpaceGuard;

import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Commands the mods and the plugin run as a subprocess (Help.MOD_COMMANDS: mod-backup,
 * mod-backup-game-folder, mod-mirror, snapshot-counts, restore-preserve-ignored,
 * complete-restore-swap, prune, advance-tempcopy-queue, estimate-size), and restore and
 * restore-files, which people run too. Their arguments, exit codes and JSON outputs are
 * what the mods rely on (mod-interface.md).
 */
final class ModCommands {
    private final PrintStream out;
    private final PrintStream err;
    private final boolean quiet;
    private final int threads;

    ModCommands(PrintStream out, PrintStream err, boolean quiet, int threads) {
        this.out = out;
        this.err = err;
        this.quiet = quiet;
        this.threads = threads;
    }

    // ------------------------------------------------------------------------------
    // Shared helpers
    // ------------------------------------------------------------------------------

    static Path path(String s) {
        return s == null ? null : Paths.get(s).toAbsolutePath().normalize();
    }

    static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    private void verbose(boolean verbose, String message) {
        if (verbose) {
            err.println(message);
        }
    }

    private static void writeNotification(Path path, Map<String, Object> payload) {
        if (path == null) {
            return;
        }
        try {
            Files.createDirectories(path.toAbsolutePath().getParent());
            Files.write(path, Json.write(payload, true).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.exception("Failed to write notification " + path, e);
        }
    }

    private static Map<String, Object> runtimeMetadata(Main.ArgsView a) {
        Map<String, Object> m = new LinkedHashMap<>();
        String loader = a.one("--mod-loader");
        String version = a.one("--mod-version");
        String mc = a.one("--mod-minecraft-version");
        if (loader != null) {
            m.put("dragonbackup_mod_loader", loader);
        }
        if (version != null) {
            m.put("dragonbackup_mod_version", version);
        }
        if (mc != null) {
            m.put("dragonbackup_mod_minecraft_version", mc);
        }
        if (loader != null && version != null && mc != null) {
            m.put("dragonbackup_mod_runtime", "dragonbackup-" + version + "-mc." + mc + "-" + loader);
        }
        m.put("dragonbackup_engine", "java");
        m.putAll(requestMetadata(a));
        return m;
    }

    /**
     * Who asked for the backup and their note, from --initiated-by (player, console,
     * schedule, ...), --initiated-by-name, --initiated-by-uuid and --note: metadata
     * "initiated_by" and "note", which list --json and the mods' info command show.
     */
    static Map<String, Object> requestMetadata(Main.ArgsView a) {
        Map<String, Object> m = new LinkedHashMap<>();
        String kind = a.one("--initiated-by");
        if (kind != null) {
            Map<String, Object> by = new LinkedHashMap<>();
            by.put("kind", kind);
            if (a.one("--initiated-by-name") != null) {
                by.put("name", a.one("--initiated-by-name"));
            }
            if (a.one("--initiated-by-uuid") != null) {
                by.put("uuid", a.one("--initiated-by-uuid"));
            }
            m.put("initiated_by", by);
        }
        String note = a.one("--note");
        if (note != null && !note.trim().isEmpty()) {
            m.put("note", note.trim());
        }
        return m;
    }

    private static long snapshotTotalNewSize(Map<String, Object> manifest) {
        Object s = manifest.get("stats");
        if (!(s instanceof Map)) {
            return 0;
        }
        long total = 0;
        for (String k : new String[]{"added_chunks_size", "updated_chunks_size", "diff_chunks_size", "added_files_size",
                "updated_files_size", "new_files_size", "diff_files_size", "manifest_size"}) {
            Object v = ((Map<?, ?>) s).get(k);
            if (v instanceof Number) {
                total += ((Number) v).longValue();
            }
        }
        return total;
    }

    /** What a snapshot's private section added (0 if it has none). */
    private static long privateSectionNewSize(BackupStore store, Map<String, Object> manifest) throws IOException {
        Map<String, Object> privateManifest = Restorer.privateManifest(store, manifest);
        return privateManifest == null ? 0 : snapshotTotalNewSize(privateManifest);
    }

    private static long storeTotalSize(BackupStore store) throws IOException {
        store.flush();
        return io.github.dcc5480.dragonbackup.core.store.StoreSize.total(store);
    }

    private static long sourceSize(Path root, ScanPolicy policy) {
        try {
            SourceScan scan = SourceScan.scan(root, false, policy);
            long total = 0;
            for (Path p : scan.otherFiles) {
                try {
                    total += Files.size(p);
                } catch (IOException ignored) {
                    // file vanished
                }
            }
            return total;
        } catch (IOException e) {
            return 0;
        }
    }

    /** Low-space warnings before a backup. */
    private List<String> spaceWarnings(Path store, boolean firstBackup, long estimatedSize) {
        List<String> warnings = new ArrayList<>();
        long worldSize = estimatedSize;
        if (worldSize <= 0) {
            return warnings;
        }
        long storeRequired = firstBackup ? worldSize : 0;
        if (firstBackup) {
            warnings.add("First backup estimate: backup storage may grow by up to " + FileOps.formatBytes(storeRequired) + ".");
        }
        long free = existing(store).toFile().getUsableSpace();
        long headroom = 5L * 1024 * 1024 * 1024;
        if (storeRequired > 0 && free > 0 && (storeRequired >= free * 0.25 || free - storeRequired < headroom)) {
            warnings.add("Backup store may need up to " + FileOps.formatBytes(storeRequired) + " for this first snapshot; available space is "
                    + FileOps.formatBytes(free) + ".");
        } else if (!firstBackup && free > 0 && free < headroom) {
            warnings.add("Backup store filesystem has low free space remaining: " + FileOps.formatBytes(free) + ".");
        }
        return warnings;
    }

    private static Path existing(Path p) {
        Path c = p.toAbsolutePath().normalize();
        while (!Files.exists(c) && c.getParent() != null) {
            c = c.getParent();
        }
        return c;
    }

    private void emitWarnings(List<String> warnings, boolean verbose) {
        for (String w : warnings) {
            Log.warning(w);
            if (verbose) {
                err.println("Warning: " + w);
            }
        }
    }

    static boolean looksLikeWorldRoot(Path p) {
        return Files.isDirectory(p) && (Files.exists(p.resolve("level.dat")) || Files.exists(p.resolve("level.dat_old"))
                || Files.isDirectory(p.resolve("region"))
                || Files.isDirectory(p.resolve("DIM-1")) || Files.isDirectory(p.resolve("DIM1")));
    }

    static List<String> bundleChildNames(Path bundle) {
        List<String> names = new ArrayList<>();
        for (Path c : FileOps.children(bundle)) {
            if (Files.isDirectory(c)) {
                names.add(c.getFileName().toString());
            }
        }
        Collections.sort(names);
        return names;
    }

    static boolean isMultiRootBundle(Path bundle, String primaryRootName) {
        if (!Files.isDirectory(bundle) || looksLikeWorldRoot(bundle)) {
            return false;
        }
        List<String> names = bundleChildNames(bundle);
        if (names.isEmpty()) {
            return false;
        }
        return primaryRootName == null || names.contains(primaryRootName);
    }

    /** Normalizes world roots: must exist, deduplicated, unique directory names. */
    static List<Path> normalizeWorldRoots(List<Path> roots) throws IOException {
        List<Path> out = new ArrayList<>();
        Map<String, Path> names = new LinkedHashMap<>();
        Set<Path> seen = new HashSet<>();
        for (Path raw : roots) {
            // Where it is given, though a link: its name and its folder are the server's, and the
            // other worlds' names and places go by them.
            Path given = raw.toAbsolutePath().normalize();
            Path root = given.getParent() == null ? real(raw) : real(given.getParent()).resolve(given.getFileName());
            if (!Files.isDirectory(root)) {
                throw new IOException("World root does not exist or is not a directory: " + root);
            }
            if (!seen.add(real(root))) {
                continue;
            }
            String name = root.getFileName().toString().trim();
            Path previous = names.get(name);
            if (previous != null && !previous.equals(root)) {
                throw new IOException("Multi-root backups require unique directory names, but both " + previous + " and " + root + " use '" + name + "'.");
            }
            names.put(name, root);
            out.add(root);
        }
        return out;
    }

    /**
     * The private paths of a several-folder snapshot (<folder>/<path>): each folder's rules
     * decide for it, as they did which of its paths were copied. Null if none are private.
     */
    static java.util.function.Predicate<String> bundlePrivacy(Path bundle, List<String> names, Path store, Path policyFile)
            throws IOException {
        Map<String, ScanPolicy.Compiled> rules = new HashMap<>();
        for (String name : names) {
            Path root = bundle.resolve(name);
            ScanPolicy.Compiled compiled = ScanPolicy.build(root, ScanPolicy.DEFAULT_WORLD_PATTERNS, store, null, null, policyFile, null)
                    .compile(root);
            if (compiled.hasPrivate()) {
                rules.put(name, compiled);
            }
        }
        if (rules.isEmpty()) {
            return null;
        }
        return key -> {
            int slash = key.indexOf('/');
            ScanPolicy.Compiled compiled = slash < 0 ? null : rules.get(key.substring(0, slash));
            return compiled != null && compiled.isPrivate(key.substring(slash + 1));
        };
    }

    /** The rules of each folder of a several-folder world snapshot, by folder name (Manifests.POLICY_RULES_KEY). */
    static Map<String, Object> bundleRules(Path bundle, List<String> names, Path store, Path policyFile) throws IOException {
        Map<String, Object> rules = new LinkedHashMap<>();
        for (String name : names) {
            Path root = bundle.resolve(name);
            rules.put(name, new ArrayList<Object>(ScanPolicy.build(root, ScanPolicy.DEFAULT_WORLD_PATTERNS, store, null, null, policyFile, null)
                    .rules(root)));
        }
        return rules;
    }

    private Path stageMultiRootBundle(List<Path> roots, Path store, Path policyFile, boolean verbose) throws IOException {
        Path base = Orphans.sharedBackupRoot(store).resolve(".temp-multi-root");
        Files.createDirectories(base);
        Path bundle = Files.createTempDirectory(base, "dragonbackup_world_bundle_");
        try {
            for (Path root : roots) {
                Path staged = bundle.resolve(root.getFileName().toString());
                ScanPolicy policy = ScanPolicy.build(root, ScanPolicy.DEFAULT_WORLD_PATTERNS, store, null, null, policyFile, null);
                long[] stats = FileOps.copyFiltered(root, staged, policy, true);
                verbose(verbose, "[dragonbackup] Staged world root " + root + " -> " + staged + " (" + stats[0] + " files, " + FileOps.formatBytes(stats[1]) + ")");
            }
            return bundle;
        } catch (IOException | RuntimeException e) {
            FileOps.deleteWithRetries(bundle);
            throw e;
        }
    }

    // ------------------------------------------------------------------------------
    // mod-backup
    // ------------------------------------------------------------------------------

    int modBackup(Main.ArgsView a) throws IOException {
        boolean verbose = a.flag("-v") || a.flag("--verbose");
        boolean validate = !a.flag("--no-validate");
        boolean fullValidate = a.flag("--full-validate");
        boolean readAll = a.flag("--read-all");
        long startedAt = System.currentTimeMillis();
        // When the mod's temporary copy began: what the copy holds was read from the world then.
        Long copiedAt = a.one("--copied-at") != null ? Long.valueOf(a.one("--copied-at")) : null;
        // Files the mod's copy left out as unchanged (CopyIndex), taken from the previous snapshot.
        Path carriedPath = path(a.one("--carried"));
        Path worldPath = path(require(a, "--world-path"));
        Path storePath = path(require(a, "--store-path"));
        Path restorePath = path(a.one("--restore-path"));
        Path environmentPath = path(a.one("--game-folder-path"));
        Path environmentStoreArg = path(a.one("--game-folder-store-path"));
        Path progressFile = path(a.one("--progress-file"));
        Path notifyPath = path(a.one("--notify-failure-path"));
        Path policyFile = path(a.one("--policy-file"));
        Path environmentPolicyFile = path(a.one("--game-folder-policy-file"));
        String worldName = a.one("--world-name");
        String name = a.one("--name");
        String environmentName = a.one("--game-folder-name");
        double diffThreshold = a.one("--diff-threshold") != null ? Double.parseDouble(a.one("--diff-threshold")) : 0.5;
        Files.createDirectories(storePath);
        storePath = real(storePath);

        List<Path> rootArgs = new ArrayList<>();
        rootArgs.add(worldPath);
        for (String extra : a.all("--additional-world-path")) {
            rootArgs.add(path(extra));
        }
        List<Path> worldRoots;
        try {
            worldRoots = normalizeWorldRoots(rootArgs);
        } catch (IOException e) {
            Log.error(e.getMessage());
            verbose(verbose, "[mod-backup] ERROR: " + e.getMessage());
            return 1;
        }
        worldPath = worldRoots.get(0);

        Path stagedBundle = null;
        Path backupSource;
        List<String> existingBundleNames = new ArrayList<>();
        // A chunk range backup (--from, --to, --dimension): --restore-path holds copies of the
        // range's region files at their store paths, and nothing else is backed up.
        boolean chunkRange = a.one("--from") != null;
        if (chunkRange && (restorePath == null || environmentPath != null)) {
            String message = "A chunk range backup needs --restore-path (the copied chunks) and no game folder.";
            Log.error(message);
            verbose(verbose, "[mod-backup] ERROR: " + message);
            return 1;
        }
        if (chunkRange) {
            backupSource = restorePath;
        } else if (restorePath != null && isMultiRootBundle(restorePath, worldPath.getFileName().toString())) {
            backupSource = restorePath;
            existingBundleNames = bundleChildNames(restorePath);
        } else if (worldRoots.size() > 1) {
            if (restorePath != null) {
                String message = "Multi-root mod backups with --restore-path require the restore path to already contain the bundled world roots.";
                Log.error(message);
                verbose(verbose, "[mod-backup] ERROR: " + message);
                return 1;
            }
            stagedBundle = stageMultiRootBundle(worldRoots, storePath, policyFile, verbose);
            backupSource = stagedBundle;
        } else {
            backupSource = restorePath != null ? restorePath : worldPath;
        }
        List<String> rootNames = new ArrayList<>(existingBundleNames);
        if (rootNames.isEmpty()) {
            for (Path r : worldRoots) {
                rootNames.add(r.getFileName().toString());
            }
        }
        List<Path> environmentWorldRoots = worldRoots;
        if (existingBundleNames.size() > 1) {
            List<Path> siblings = new ArrayList<>();
            for (String n : existingBundleNames) {
                siblings.add(worldPath.getParent().resolve(n));
            }
            environmentWorldRoots = normalizeWorldRoots(siblings);
        }
        Path tempCopyRoot = null;
        if (restorePath != null) {
            Path parent = restorePath.getParent();
            if (parent != null && parent.getFileName().toString().startsWith("dragonbackup_") && parent.getParent() != null
                    && parent.getParent().getFileName().toString().equals(".temp-copies")) {
                tempCopyRoot = parent;
            } else {
                tempCopyRoot = restorePath;
            }
        }
        Path orphanManifest = Orphans.manifestPath(tempCopyRoot, storePath);
        Map<String, Object> runtime = runtimeMetadata(a);
        ProgressReporter progress = progressFile != null ? new ProgressReporter(progressFile) : null;
        String displayName = worldName != null ? worldName : worldPath.getFileName().toString();

        Log.setup(storePath, "mod-backup");
        // Written again once this backup is validated: one that fails leaves none, so the next
        // copy takes every file (CopyIndex). A chunk range backup keeps it, but for its range.
        CopyIndex.Index indexBefore = CopyIndex.read(storePath);
        CopyIndex.Index indexBeforeRange = chunkRange ? indexBefore : null;
        CopyIndex.delete(storePath);
        Map<String, Object> startArgs = new LinkedHashMap<>();
        startArgs.put("world_path", worldPath);
        startArgs.put("world_roots", rootNames);
        startArgs.put("backup_source", backupSource);
        startArgs.put("store", storePath);
        Log.commandStart("mod-backup", startArgs);

        ScanPolicy worldPolicy = (stagedBundle != null || !existingBundleNames.isEmpty()) ? null
                : ScanPolicy.build(backupSource, ScanPolicy.DEFAULT_WORLD_PATTERNS, storePath, null, null, policyFile, null);
        SourceScan worldScan = SourceScan.scan(backupSource, true, worldPolicy);

        if (orphanManifest != null && tempCopyRoot != null) {
            Set<Path> active = new HashSet<>();
            active.add(tempCopyRoot);
            Orphans.sweep(orphanManifest, tempCopyRoot.getParent(), Collections.singletonList(storePath), active);
            Orphans.updateTempCopy(orphanManifest, tempCopyRoot, "in-progress", "Backup started", displayName, storePath,
                    null, null, null, null);
        }

        CopyIndex.Carried worldCarried = carriedPath != null && !chunkRange && Files.isRegularFile(carriedPath)
                ? CopyIndex.readCarried(carriedPath) : null;
        BackupStore environmentStore = null;
        Path environmentStorePath = null;
        Integer environmentVersion = null;
        // What the backups did not read again, which validation then does not read either.
        SnapshotCreator environmentCreator = null;
        SnapshotCreator worldCreator = null;
        Path environmentBackupSource = null;
        Path environmentCleanupRoot = null;
        ScanPolicy environmentPolicy = null;
        Map<String, Object> environmentManifest = null;
        Long environmentSourceSize = null;
        CopyIndex.Carried environmentCarried = null;
        Map<String, IOException> environmentUnreadable = new TreeMap<>();
        try (BackupStore store = BackupStore.open(storePath)) {
            if (environmentPath != null) {
                environmentStorePath = environmentStoreArg != null ? environmentStoreArg
                        : PrivateData.gameFolders(storePath.getParent()).resolve(FileOps.sanitizeStoreName(
                        environmentName != null ? environmentName : environmentPath.getFileName().toString()));
                if (environmentStorePath.equals(storePath)) {
                    Log.error("Game folder store must be separate from world store");
                    return 1;
                }
                List<Path> excludes = new ArrayList<>(environmentWorldRoots);
                excludes.add(storePath);
                for (String e : a.all("--exclude-path")) {
                    excludes.add(real(path(e)));
                }
                environmentPolicy = ScanPolicy.build(environmentPath, ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS, environmentStorePath,
                        null, null, environmentPolicyFile, excludes);
                environmentBackupSource = environmentPath;
                Integer environmentRestoredFrom = restoredFrom(environmentStorePath);  // before its index is deleted
                if (orphanManifest != null) {
                    Set<Path> active = new HashSet<>();
                    if (tempCopyRoot != null) {
                        active.add(tempCopyRoot);
                    }
                    List<Path> stores = new ArrayList<>();
                    stores.add(storePath);
                    stores.add(environmentStorePath);
                    Orphans.sweep(orphanManifest, tempCopyRoot != null ? tempCopyRoot.getParent() : null, stores, active);
                }
                if (tempCopyRoot != null) {
                    Path staged = tempCopyRoot.resolve("__environment__").resolve(FileOps.sanitizeStoreName(
                            environmentName != null ? environmentName : environmentPath.getFileName().toString()));
                    if (Files.exists(staged)) {
                        FileOps.deleteWithRetries(staged);
                    }
                    verbose(verbose, "[mod-backup] Creating filtered game folder copy: " + environmentPath + " -> " + staged);
                    // What the last backup recorded and is still so stays out of the copy (CopyIndex).
                    CopyIndex.Skips skips = readAll ? null : CopyIndex.open(environmentStorePath, environmentPolicy.compile(environmentPath));
                    CopyIndex.delete(environmentStorePath);  // written again once this backup is validated
                    Path live = environmentPath;
                    environmentCleanupRoot = staged.getParent();
                    long[] copied;
                    try {
                        copied = FileOps.copyFiltered(environmentPath, staged, environmentPolicy, false,
                                skips == null ? null : rel -> skips.test(live, rel), environmentUnreadable, copyGuard(staged, a));
                    } catch (IOException | RuntimeException e) {
                        return environmentFailed(e, orphanManifest, tempCopyRoot, environmentCleanupRoot, environmentStorePath, storePath,
                                displayName, notifyPath, verbose);
                    }
                    environmentCarried = skips == null ? null : skips.carried();
                    Log.info("Prepared game folder copy with " + copied[0] + " files (" + FileOps.formatBytes(copied[1]) + ") at " + staged
                            + (skips != null ? "; " + skips.count() + " unchanged (" + FileOps.formatBytes(skips.bytes()) + ") left out" : ""));
                    environmentBackupSource = staged;
                    Orphans.updateTempCopy(orphanManifest, tempCopyRoot, "in-progress", null, displayName, storePath,
                            environmentStorePath, null, null, environmentCleanupRoot);
                }
                SourceScan environmentScan = SourceScan.scan(environmentBackupSource, true, environmentPolicy);
                addUnreadable(environmentScan, environmentBackupSource, environmentUnreadable);
                environmentStore = BackupStore.open(environmentStorePath);
                environmentSourceSize = sourceSize(environmentBackupSource, environmentPolicy) + carriedBytes(environmentCarried);
                emitWarnings(spaceWarnings(environmentStorePath, environmentStore.snapshotVersions().isEmpty(),
                        environmentSourceSize), verbose);
                if (progress != null) {
                    progress.setPhase(ENVIRONMENT_BACKUP);
                    addBackupTotals(progress, ENVIRONMENT_BACKUP, environmentScan, environmentCarried);
                    addBackupTotals(progress, BACKUP, worldScan, worldCarried);
                }
                try {
                    Map<String, Object> meta = new LinkedHashMap<>();
                    meta.put("environment_root", environmentPath.toString());
                    meta.put("environment_store", environmentStorePath.toString());
                    meta.put("linked_world_store", storePath.toString());
                    meta.put("linked_world_root", worldPath.toString());
                    meta.put("linked_environment_name", environmentName != null ? environmentName : environmentPath.getFileName().toString());
                    meta.put("policy_files", strings(environmentPolicy.policyFiles));
                    meta.put("policy_patterns", new ArrayList<Object>(environmentPolicy.patterns));
                    if (rootNames.size() > 1) {
                        meta.put("linked_world_roots", strings(environmentWorldRoots));
                        meta.put("world_root_names", new ArrayList<Object>(rootNames));
                        meta.put("primary_world_root_name", worldPath.getFileName().toString());
                    }
                    meta.putAll(runtime);
                    meta.put("source_size", environmentSourceSize);
                    SnapshotCreator.Options env = options(diffThreshold);
                    env.keepFree = Main.keepFree(a);
                    env.readAll = readAll;
                    env.keepCutOff = a.flag("--keep-cut-off");
                    env.readAt = startedAt;
                    env.snapshotKind = "environment";
                    env.name = name;
                    env.worldName = environmentName != null ? environmentName : environmentPath.getFileName().toString();
                    env.policy = environmentPolicy;
                    env.metadata = meta;
                    env.scan = environmentScan;
                    env.unreadable = environmentUnreadable;
                    env.carried = environmentCarried;
                    env.restoredFrom = environmentRestoredFrom;
                    if (progress != null) {
                        env.onRegionProcessed = bytes -> progress.advance(ENVIRONMENT_BACKUP, true, bytes);
                        env.onFileProcessed = bytes -> progress.advance(ENVIRONMENT_BACKUP, false, bytes);
                    }
                    SnapshotCreator envCreator = new SnapshotCreator(environmentStore, env);
                    environmentCreator = envCreator;
                    environmentVersion = envCreator.create(environmentBackupSource);
                    // Also in the log; the mod shows these to operators after the backup.
                    for (String warning : envCreator.alerts) {
                        err.println("Warning: game folder: " + warning);
                    }
                    environmentManifest = Manifests.load(environmentStore, environmentVersion);
                    if (progress != null && validate) {
                        addCheckTotals(progress, ENVIRONMENT_VALIDATION, environmentScan, environmentCarried);
                    }
                    verbose(verbose, "[mod-backup] Game folder snapshot version: " + environmentVersion);
                } catch (IOException | RuntimeException e) {
                    return environmentFailed(e, orphanManifest, tempCopyRoot, environmentCleanupRoot, environmentStorePath, storePath,
                            displayName, notifyPath, verbose);
                }
            } else if (progress != null) {
                addBackupTotals(progress, BACKUP, worldScan, worldCarried);
            }
            long worldSourceSize = (worldPolicy == null ? FileOps.treeSize(backupSource) : sourceSize(backupSource, worldPolicy))
                    + carriedBytes(worldCarried);
            emitWarnings(spaceWarnings(storePath, store.snapshotVersions().isEmpty(), worldSourceSize), verbose);

            int version;
            Map<String, Object> manifest;
            try {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("linked_environment_snapshot_version", environmentVersion == null ? null : (long) (int) environmentVersion);
                meta.put("linked_environment_store", environmentStorePath != null ? environmentStorePath.toString() : null);
                meta.put("linked_environment_root", environmentPath != null ? environmentPath.toString() : null);
                meta.put("linked_environment_name", environmentName != null ? environmentName
                        : (environmentPath != null ? environmentPath.getFileName().toString() : null));
                meta.put("policy_files", worldPolicy != null ? strings(worldPolicy.policyFiles) : new ArrayList<>());
                meta.put("policy_patterns", worldPolicy != null ? new ArrayList<Object>(worldPolicy.patterns) : new ArrayList<>());
                meta.put("world_root", worldPath.toString());
                if (rootNames.size() > 1) {
                    meta.put("world_root_names", new ArrayList<Object>(rootNames));
                    meta.put("primary_world_root_name", worldPath.getFileName().toString());
                }
                meta.putAll(runtime);
                meta.put("source_size", worldSourceSize);
                SnapshotCreator.Options opt = options(diffThreshold);
                opt.keepFree = Main.keepFree(a);
                opt.readAll = readAll;
                opt.keepCutOff = a.flag("--keep-cut-off");
                opt.readAt = copiedAt != null ? Math.min(copiedAt, startedAt) : startedAt;
                opt.name = name;
                opt.worldName = worldName;
                opt.metadata = meta;
                opt.policy = worldPolicy;
                opt.scan = worldScan;
                opt.minecraftInfoPath = worldPath;
                opt.range = Main.chunkRangeArgs(a, store, backupSource);
                opt.restoredFrom = restoredFrom(indexBefore, "world");
                if (worldCarried != null) {
                    opt.carried = worldCarried;
                    Log.info(worldCarried.files.size() + " unchanged file(s) left out of the world copy, taken from snapshot "
                            + worldCarried.version);
                }
                if (rootNames.size() > 1) {
                    opt.privately = bundlePrivacy(backupSource, rootNames, storePath, policyFile);
                    meta.put(Manifests.POLICY_RULES_KEY, bundleRules(backupSource, rootNames, storePath, policyFile));
                }
                if (progress != null) {
                    progress.setPhase(BACKUP);
                    opt.onRegionProcessed = bytes -> progress.advance(BACKUP, true, bytes);
                    opt.onFileProcessed = bytes -> progress.advance(BACKUP, false, bytes);
                }
                if (verbose) {
                    opt.log = err::println;
                }
                SnapshotCreator creator = new SnapshotCreator(store, opt);
                worldCreator = creator;
                version = creator.create(backupSource);
                // Already in the log; the mod shows these to operators after the backup.
                for (String warning : creator.alerts) {
                    err.println("Warning: world: " + warning);
                }
                manifest = Manifests.load(store, version);
                if (progress != null && validate) {
                    addCheckTotals(progress, VALIDATION, worldScan, worldCarried);
                }
                Orphans.updateTempCopy(orphanManifest, tempCopyRoot, "in-progress", null, displayName, storePath, environmentStorePath,
                        version, environmentVersion, environmentCleanupRoot);
                Log.info("Snapshot version " + version + " created successfully");
                verbose(verbose, "[mod-backup] Snapshot version " + version + " created");
                if (environmentStore != null && environmentVersion != null) {
                    Map<String, Object> updates = new LinkedHashMap<>();
                    updates.put("linked_world_snapshot_version", (long) version);
                    updates.put("linked_world_name", worldName);
                    if (rootNames.size() > 1) {
                        updates.put("world_root_names", new ArrayList<Object>(rootNames));
                        updates.put("primary_world_root_name", worldPath.getFileName().toString());
                    }
                    Main.updateMetadata(environmentStore, environmentVersion, updates);
                }
            } catch (IOException | RuntimeException e) {
                Log.exception("Backup failed: " + e.getMessage(), e);
                boolean freed = freedWhenFull(e, orphanManifest, tempCopyRoot, environmentCleanupRoot, storePath, environmentStorePath);
                if (!freed) {
                    Orphans.updateTempCopy(orphanManifest, tempCopyRoot, "orphaned", String.valueOf(e.getMessage()), displayName, storePath,
                            environmentStorePath, null, environmentVersion, environmentCleanupRoot);
                }
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("status", "backup_failed");
                n.put("timestamp", Orphans.now());
                n.put("reason", DiskFull.message(e, storePath, tempCopyRoot, environmentStorePath) + (freed ? TEMP_COPIES_FREED : ""));
                n.put("store_path", storePath.toString());
                n.put("environment_store_path", environmentStorePath != null ? environmentStorePath.toString() : null);
                writeNotification(notifyPath, n);
                verbose(verbose, "[mod-backup] ERROR: Backup failed: " + DiskFull.message(e, storePath, tempCopyRoot, environmentStorePath));
                return 1;
            }

            if (validate) {
                verbose(verbose, "[mod-backup] Running validation...");
                Validator.Result envResult = null;
                Validator.Result worldResult = null;
                List<String> errors = new ArrayList<>();
                if (environmentStore != null && environmentVersion != null && environmentBackupSource != null) {
                    try {
                        if (progress != null) {
                            progress.setPhase(ENVIRONMENT_VALIDATION);
                        }
                        envResult = validator(environmentStore, fullValidate, progress, ENVIRONMENT_VALIDATION, environmentCreator)
                                .validate(environmentVersion, environmentBackupSource, 100);
                        logValidation("Game folder", envResult);
                        if (!envResult.valid.get()) {
                            errors.add("game folder validation failed");
                            readAllNext(environmentStore);
                        }
                    } catch (IOException | RuntimeException e) {
                        errors.add("game folder validation error: " + e.getMessage());
                        Log.exception("Game folder validation error: " + e.getMessage(), e);
                    }
                }
                try {
                    if (progress != null) {
                        progress.setPhase(VALIDATION);
                    }
                    Validator worldValidator = validator(store, fullValidate, progress, VALIDATION, worldCreator);
                    worldValidator.onlyChunkRange = chunkRange;
                    worldResult = worldValidator.validate(version, backupSource, 100);
                    logValidation("World", worldResult);
                    if (!worldResult.valid.get()) {
                        errors.add("world validation failed");
                        readAllNext(store);
                    }
                } catch (IOException | RuntimeException e) {
                    errors.add("world validation error: " + e.getMessage());
                    Log.exception("Validation error: " + e.getMessage(), e);
                }
                if (!errors.isEmpty()) {
                    Log.error("Validation failed for snapshot " + version);
                    Orphans.updateTempCopy(orphanManifest, tempCopyRoot, "orphaned", String.join("; ", errors), displayName, storePath,
                            environmentStorePath, version, environmentVersion, environmentCleanupRoot);
                    if (notifyPath != null) {
                        Map<String, Object> n = new LinkedHashMap<>();
                        n.put("status", "validation_failed");
                        n.put("timestamp", Orphans.now());
                        n.put("reason", String.join("; ", errors));
                        n.put("chunks_valid", worldResult != null ? worldResult.chunksValid.get() : 0L);
                        n.put("chunks_total", worldResult != null ? worldResult.chunksTotal.get() : 0L);
                        n.put("chunks_removed", worldResult != null ? worldResult.chunksRemoved.get() : 0L);
                        n.put("chunks_invalid", worldResult != null ? worldResult.chunksInvalid.get() : 0L);
                        n.put("files_valid", worldResult != null ? worldResult.filesValid.get() : 0L);
                        n.put("files_total", worldResult != null ? worldResult.filesTotal.get() : 0L);
                        n.put("environment_files_valid", envResult != null ? envResult.filesValid.get() : null);
                        n.put("environment_files_total", envResult != null ? envResult.filesTotal.get() : null);
                        n.put("store_path", storePath.toString());
                        n.put("environment_store_path", environmentStorePath != null ? environmentStorePath.toString() : null);
                        n.put("latest_snapshot_version", (long) version);
                        n.put("latest_environment_snapshot_version", environmentVersion == null ? null : (long) (int) environmentVersion);
                        n.put("temp_copy_path", tempCopyRoot != null ? tempCopyRoot.toString() : null);
                        n.put("temp_environment_copy_path", environmentCleanupRoot != null ? environmentCleanupRoot.toString() : null);
                        n.put("keep_for_troubleshooting", true);
                        n.put("next_steps", "Administrator should investigate the backup copy and compare against live world data.");
                        writeNotification(notifyPath, n);
                    }
                    return 2;
                }
                verbose(verbose, "[mod-backup] Validation PASSED");
            }
            if (chunkRange) {
                try {
                    CopyIndex.writePastRange(storePath, version, worldCreator == null ? null : indexBeforeRange,
                        worldCreator == null ? null : worldCreator.previousVersion, worldCreator == null ? java.util.Collections.<String>emptySet() : worldCreator.rangeRegions);
                } catch (IOException e) {
                    CopyIndex.delete(storePath);
                    Log.warning("Could not write the copy index (the next backup copies every file): " + e.getMessage());
                }
            } else {
                writeCopyIndex(storePath, version, worldCreator);
            }
            if (environmentStorePath != null && environmentVersion != null) {
                writeCopyIndex(environmentStorePath, environmentVersion, environmentCreator);
            }
            if (progress != null) {
                progress.flush(true);
            }

            long srcSize = worldSourceSize;
            long added = snapshotTotalNewSize(manifest) + privateSectionNewSize(store, manifest);
            long storeTotal = storeTotalSize(store);
            Long envSourceSize = environmentSourceSize;
            Long envAdded = environmentManifest != null
                    ? snapshotTotalNewSize(environmentManifest) + privateSectionNewSize(environmentStore, environmentManifest) : null;
            Long envStoreTotal = environmentStore != null ? storeTotalSize(environmentStore) : null;

            Path cleanup = tempCopyRoot != null ? tempCopyRoot : restorePath;
            if (cleanup != null && Files.exists(cleanup)) {
                try {
                    verbose(verbose, "[mod-backup] Cleaning up temp world copy: " + cleanup);
                    FileOps.deleteWithRetries(cleanup);
                    Log.info("Cleaned up temp world copy: " + cleanup);
                    Orphans.remove(orphanManifest, Orphans.TEMPCOPY, cleanup);
                } catch (IOException e) {
                    Log.warning("Failed to clean up temp copy " + cleanup + ": " + e.getMessage());
                    Orphans.updateTempCopy(orphanManifest, cleanup, "orphaned", "cleanup failed: " + e.getMessage(), displayName,
                            storePath, environmentStorePath, version, environmentVersion, environmentCleanupRoot);
                }
            }
            Map<String, Object> endStats = new LinkedHashMap<>();
            endStats.put("version", version);
            Log.commandEnd("mod-backup", true, endStats);

            Map<String, Object> n = new LinkedHashMap<>();
            n.put("status", "success");
            n.put("timestamp", Orphans.now());
            n.put("latest_snapshot_version", (long) version);
            n.put("latest_environment_snapshot_version", environmentVersion == null ? null : (long) (int) environmentVersion);
            n.put("world_name", displayName);
            n.put("source_path", backupSource.toString());
            n.put("source_size", srcSize);
            n.put("snapshot_added_size", added);
            n.put("store_path", storePath.toString());
            n.put("store_total_size", storeTotal);
            n.put("environment_store_path", environmentStorePath != null ? environmentStorePath.toString() : null);
            n.put("environment_source_size", envSourceSize);
            n.put("environment_snapshot_added_size", envAdded);
            n.put("environment_store_total_size", envStoreTotal);
            writeNotification(notifyPath, n);
            verbose(verbose, "[mod-backup] Backup and validation completed successfully");
            if (progress != null) {
                progress.flush(true);
            }
            return 0;
        } finally {
            if (environmentStore != null) {
                environmentStore.close();
            }
            if (stagedBundle != null) {
                try {
                    FileOps.deleteWithRetries(stagedBundle);
                } catch (IOException ignored) {
                    // left for the orphan sweep
                }
            }
        }
    }

    /** After a failed validation, the next backup reads every file (a file changed with the same size and time is then read). */
    private static void readAllNext(BackupStore store) {
        try {
            store.setMeta(SnapshotCreator.READ_ALL_NEXT, "1");
            store.flush();
            CopyIndex.delete(store.root);
        } catch (RuntimeException e) {
            Log.warning("Could not ask the next backup to read every file: " + e.getMessage());
        }
    }

    /** The length of the files a copy left out as unchanged (they count toward what is backed up). */
    /** The snapshot a folder was restored from since its store's newest one, which its next backup goes on from; else null. */
    private static Integer restoredFrom(CopyIndex.Index index, String what) {
        if (index == null || index.version == index.newest) {
            return null;
        }
        Log.info("The " + what + " was restored from snapshot " + index.version + ": this backup goes on from it");
        return index.version;
    }

    /** As above for a game folder, before its index is deleted. */
    private static Integer restoredFrom(Path gameFolderStore) {
        return restoredFrom(CopyIndex.read(gameFolderStore), "game folder");
    }

    private static long carriedBytes(CopyIndex.Carried carried) {
        long total = 0;
        if (carried != null) {
            for (CopyIndex.Entry e : carried.files.values()) {
                total += e.size;
            }
        }
        return total;
    }

    /**
     * The store's copy index for its next backup (CopyIndex), from the snapshot this backup
     * took; none for a chunk range backup (creator null), whose copy is of chunks only.
     */
    private static void writeCopyIndex(Path store, int version, SnapshotCreator creator) {
        if (creator == null || creator.nextSkipBefore <= 0) {
            CopyIndex.delete(store);
            return;
        }
        try {
            Map<String, CopyIndex.Entry> entries = new HashMap<>(creator.privateCopyIndex);
            entries.putAll(creator.copyIndex);
            CopyIndex.write(store, version, creator.nextSkipBefore, creator.fullReadDue, entries);
        } catch (IOException e) {
            CopyIndex.delete(store);
            Log.warning("Could not write the copy index (the next backup copies every file): " + e.getMessage());
        }
    }

    private Validator validator(BackupStore store, boolean full, ProgressReporter progress, String phase, SnapshotCreator backup) {
        Validator v = new Validator(store, threads, full);
        if (backup != null) {
            v.notReadAgain = backup.notReadAgain;
            v.privateNotReadAgain = backup.privateNotReadAgain;
            v.copySkipped = backup.carriedKeys();
        }
        if (progress != null) {
            v.onRegionProcessed = bytes -> progress.advance(phase, true, bytes);
            v.onFileProcessed = bytes -> progress.advance(phase, false, bytes);
        }
        return v;
    }

    /** The progress file's phases (ProgressReporter): the world's, and the game folder's apart, as their speeds differ. */
    static final String BACKUP = "backup";
    static final String VALIDATION = "validation";
    static final String ENVIRONMENT_BACKUP = "environment_backup";
    static final String ENVIRONMENT_VALIDATION = "environment_validation";

    /**
     * Adds a backup's files to a phase's progress totals before it starts: those in the copy
     * (scan) by their lengths, and those the copy left out as unchanged (carried, not read:
     * taken from the snapshot before) as files only, as SnapshotCreator counts them done.
     */
    private static void addBackupTotals(ProgressReporter progress, String phase, SourceScan scan, CopyIndex.Carried carried) {
        long files = scan.otherFiles.size();
        long regions = scan.regionFiles.size();
        long bytes = scan.bytes();
        if (carried != null) {
            for (CopyIndex.Entry e : carried.files.values()) {
                if (e.region) {
                    regions++;
                } else {
                    files++;
                }
            }
        }
        progress.addTotals(phase, files, regions, ProgressReporter.work(files + regions, bytes));
    }

    /**
     * Adds a check's files to its phase's totals, from the backup's scan (which now lists the
     * files the copy left out too, at their recorded lengths): those left out count as files
     * only, as the check finds nothing to read for them.
     */
    private static void addCheckTotals(ProgressReporter progress, String phase, SourceScan scan, CopyIndex.Carried carried) {
        long items = scan.otherFiles.size() + scan.regionFiles.size();
        progress.addTotals(phase, scan.otherFiles.size(), scan.regionFiles.size(),
                ProgressReporter.work(items, Math.max(0, scan.bytes() - carriedBytes(carried))));
    }

    private void logValidation(String label, Validator.Result r) {
        for (String e : r.chunkErrors) {
            Log.error(label + " chunk error: " + e);
        }
        for (String e : r.fileErrors) {
            Log.error(label + " file error: " + e);
        }
        for (String e : r.regionErrors) {
            Log.error(label + " region error: " + e);
        }
        // What it read says where its time went: files not read again are not read here either.
        Log.info(label + " validation " + (r.valid.get() ? "PASSED" : "FAILED") + ": chunks " + r.chunksValid.get() + "/" + r.chunksTotal.get()
                + ", files " + r.filesValid.get() + "/" + r.filesTotal.get() + "; read " + r.sourcesRead.get() + " file(s), "
                + FileOps.formatBytes(r.bytesRead.get()));
        if (!quiet) {
            err.println(label + " validation " + (r.valid.get() ? "PASSED" : "FAILED") + ": chunks " + r.chunksValid.get() + "/"
                    + r.chunksTotal.get() + ", files " + r.filesValid.get() + "/" + r.filesTotal.get());
        }
    }

    private SnapshotCreator.Options options(double threshold) {
        SnapshotCreator.Options o = new SnapshotCreator.Options();
        o.diffThreshold = threshold;
        o.threads = threads;
        o.log = Log::info;
        return o;
    }

    private static List<Object> strings(List<Path> paths) {
        List<Object> out = new ArrayList<>();
        for (Path p : paths) {
            out.add(p.toString());
        }
        return out;
    }

    private static String require(Main.ArgsView a, String name) {
        String v = a.one(name);
        if (v == null) {
            throw new Main.UsageException(name + " is required");
        }
        return v;
    }

    // ------------------------------------------------------------------------------
    // mod-mirror
    // ------------------------------------------------------------------------------

    /**
     * mod-mirror --store-path STORE [--game-folder-store-path STORE] --mirror DIR... [--check-every N] [--check-store-every N] [--keep-free SIZE]
     * [--notify-failure-path FILE]: brings the mirrors of a world's stores (or a game folder
     * store's alone, without --store-path) up to date, after a backup and apart from it (the
     * mods run it in the background, at low priority), then checks an Nth of each (MirrorCheck:
     * all of it once every N syncs). With --check-store-every N, an Nth of each store's own
     * data is checked too, with or without mirrors (StoreCheck; all of it if a mirror's sync
     * found damage in the store), and "stores": [{store, checked,
     * damaged?, example?, repaired? (from the mirrors), left?}] says what was found. Writes {"status": "success", "mirrors": [{path, ok,
     * message, checked?, verified?, damaged?}]} to the notification file; exits 0 even if a
     * mirror fails (each says why).
     */
    int modMirror(Main.ArgsView a) throws IOException {
        Path store = path(a.one("--store-path"));
        Path environmentStore = path(a.one("--game-folder-store-path"));
        Path notifyPath = path(a.one("--notify-failure-path"));
        Path logStore = store != null ? store : environmentStore;
        if (logStore == null) {
            throw new Main.UsageException("mod-mirror needs --store-path or --game-folder-store-path");
        }
        Log.setup(logStore, "mod-mirror");
        int checkEvery = a.one("--check-every") != null ? Integer.parseInt(a.one("--check-every")) : 0;
        int checkStoreEvery = a.one("--check-store-every") != null ? Integer.parseInt(a.one("--check-store-every")) : 0;
        List<Map<String, Object>> mirrors = Main.syncMirrors(a.all("--mirror"), store, environmentStore, checkEvery, threads,
                Main.keepFree(a), a.one("--keep-free") == null);
        boolean damaged = false;
        for (Map<String, Object> m : mirrors) {
            damaged |= m.containsKey("storeDamaged");
        }
        List<Map<String, Object>> stores = checkStoreEvery > 0 ? StoreCheck.stores(store, environmentStore, a.all("--mirror"), checkStoreEvery, threads, damaged)
                : Collections.<Map<String, Object>>emptyList();
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("status", "success");
        n.put("timestamp", Orphans.now());
        n.put("mirrors", new ArrayList<Object>(mirrors));
        n.put("stores", new ArrayList<Object>(stores));
        writeNotification(notifyPath, n);
        for (Map<String, Object> s : stores) {
            verbose(!quiet, "[mod-mirror] " + s.get("store") + ": checked " + s.get("checked")
                    + (s.containsKey("damaged") ? "; " + s.get("damaged") + " damaged version(s): " + s.get("example") : "")
                    + (s.containsKey("repaired") ? "; " + s.get("repaired") + " repaired from a mirror, " + s.get("left") + " left" : ""));
        }
        for (Map<String, Object> m : mirrors) {
            verbose(!quiet, "[mod-mirror] " + m.get("path") + ": " + (Boolean.TRUE.equals(m.get("ok")) ? "" : "not updated: ") + m.get("message")
                    + (m.containsKey("damaged") ? "; damaged: " + m.get("damaged") : m.containsKey("verified") ? "; verified" : "")
                    + (m.containsKey("storeDamaged") ? "; " + m.get("storeDamaged") : ""));
        }
        return 0;
    }

    /** What mod-backup does once the game folder's copy or backup failed, before the world's began: returns the exit status. */
    private int environmentFailed(Exception e, Path orphanManifest, Path tempCopyRoot, Path environmentCleanupRoot, Path environmentStorePath,
                                  Path storePath, String displayName, Path notifyPath, boolean verbose) throws IOException {
        Log.exception("Game folder backup failed: " + e.getMessage(), e);
        boolean freed = freedWhenFull(e, orphanManifest, tempCopyRoot, environmentCleanupRoot, environmentStorePath, storePath);
        if (!freed) {
            Orphans.updateTempCopy(orphanManifest, tempCopyRoot, "orphaned", "game folder backup failed: " + e.getMessage(),
                    displayName, storePath, environmentStorePath, null, null, environmentCleanupRoot);
        }
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("status", "backup_failed");
        n.put("timestamp", Orphans.now());
        n.put("reason", "game folder backup failed: " + DiskFull.message(e, environmentStorePath, tempCopyRoot, storePath)
                + (freed ? TEMP_COPIES_FREED : ""));
        n.put("store_path", storePath.toString());
        n.put("environment_store_path", environmentStorePath.toString());
        n.put("temp_copy_path", tempCopyRoot != null ? tempCopyRoot.toString() : null);
        n.put("temp_environment_copy_path", environmentCleanupRoot != null ? environmentCleanupRoot.toString() : null);
        writeNotification(notifyPath, n);
        verbose(verbose, "[mod-backup] ERROR: Game folder backup failed: " + e.getMessage());
        return 1;
    }

    /** A temp copy's guard: --keep-free, or by default 1 GB, as how much is copied is not known yet. */
    private static SpaceGuard copyGuard(Path copy, Main.ArgsView a) {
        Long keepFree = Main.keepFree(a);
        return keepFree == null ? null : new SpaceGuard(copy, keepFree == SnapshotCreator.AUTO_KEEP_FREE ? SpaceGuard.MIN_RESERVE : keepFree,
                keepFree == SnapshotCreator.AUTO_KEEP_FREE);
    }

    /** The files the copy could not read, for the backup to list as such (SnapshotCreator.Options.unreadable). */
    private static void addUnreadable(SourceScan scan, Path copy, Map<String, IOException> unreadable) {
        for (String key : unreadable.keySet()) {
            scan.otherFiles.add(copy.resolve(key));
        }
    }

    // ------------------------------------------------------------------------------
    // mod-backup-game-folder
    // ------------------------------------------------------------------------------

    int modBackupEnvironment(Main.ArgsView a) throws IOException {
        boolean verbose = a.flag("-v") || a.flag("--verbose");
        boolean validate = !a.flag("--no-validate");
        Path environmentPath = path(require(a, "--game-folder-path"));
        Path storePath = path(require(a, "--store-path"));
        Path notifyPath = path(a.one("--notify-failure-path"));
        Path policyFile = path(a.one("--game-folder-policy-file"));
        String environmentName = a.one("--game-folder-name") != null ? a.one("--game-folder-name") : environmentPath.getFileName().toString();
        double threshold = a.one("--diff-threshold") != null ? Double.parseDouble(a.one("--diff-threshold")) : 0.5;
        Path progressFile = path(a.one("--progress-file"));
        ProgressReporter progress = progressFile != null ? new ProgressReporter(progressFile) : null;
        Files.createDirectories(storePath);
        storePath = real(storePath);
        Path source = environmentPath;
        Path cleanupRoot = null;
        CopyIndex.Carried carried = null;
        Log.setup(storePath, "mod-backup-game-folder");
        Map<String, Object> startArgs = new LinkedHashMap<>();
        startArgs.put("environment_path", environmentPath);
        startArgs.put("backup_source", source);
        startArgs.put("store", storePath);
        Log.commandStart("mod-backup-game-folder", startArgs);
        try (BackupStore store = BackupStore.open(storePath)) {
            List<Path> excludes = new ArrayList<>();
            excludes.add(storePath);
            for (String e : a.all("--exclude-path")) {
                excludes.add(real(path(e)));
            }
            ScanPolicy policy = ScanPolicy.build(environmentPath, ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS, storePath, null, null, policyFile, excludes);
            Path tempParent = storePath.resolve(".temp-gamefolder-copies").resolve("dragonbackup_env_" + (System.currentTimeMillis() / 1000) + "_" + pid());
            sweepEnvironmentCopies(tempParent.getParent());
            cleanupRoot = tempParent;
            Files.createDirectories(tempParent);
            Path staged = tempParent.resolve("__environment__").resolve(FileOps.sanitizeStoreName(environmentName));
            verbose(verbose, "[mod-backup] Creating filtered game folder copy: " + environmentPath + " -> " + staged);
            Integer restoredFrom = restoredFrom(storePath);
            CopyIndex.Skips skips = a.flag("--read-all") ? null : CopyIndex.open(storePath, policy.compile(environmentPath));
            CopyIndex.delete(storePath);  // written again once this backup is validated
            Path live = environmentPath;
            Map<String, IOException> unreadable = new TreeMap<>();
            long startedAt = System.currentTimeMillis();  // what the copy holds is read from here on
            long[] copied = FileOps.copyFiltered(environmentPath, staged, policy, false, skips == null ? null : rel -> skips.test(live, rel),
                    unreadable, copyGuard(staged, a));
            carried = skips == null ? null : skips.carried();
            Log.info("Prepared game folder copy with " + copied[0] + " files (" + FileOps.formatBytes(copied[1]) + ") at " + staged
                    + (skips != null ? "; " + skips.count() + " unchanged (" + FileOps.formatBytes(skips.bytes()) + ") left out" : ""));
            source = staged;
            long environmentSize = sourceSize(source, policy) + carriedBytes(carried);
            emitWarnings(spaceWarnings(storePath, store.snapshotVersions().isEmpty(), environmentSize), verbose);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("environment_root", environmentPath.toString());
            meta.put("environment_store", storePath.toString());
            meta.put("linked_environment_name", environmentName);
            meta.put("policy_files", strings(policy.policyFiles));
            meta.put("policy_patterns", new ArrayList<Object>(policy.patterns));
            meta.putAll(runtimeMetadata(a));
            meta.put("source_size", environmentSize);
            SnapshotCreator.Options opt = options(threshold);
            opt.keepFree = Main.keepFree(a);
            opt.snapshotKind = "environment";
            opt.readAll = a.flag("--read-all");
            opt.keepCutOff = a.flag("--keep-cut-off");
            opt.name = a.one("--name");
            opt.worldName = environmentName;
            opt.policy = policy;
            opt.metadata = meta;
            opt.carried = carried;
            opt.restoredFrom = restoredFrom;
            opt.readAt = startedAt;
            opt.unreadable = unreadable;
            SourceScan scan = opt.scan = SourceScan.scan(source, true, policy);
            addUnreadable(scan, source, unreadable);
            if (progress != null) {
                progress.setPhase(ENVIRONMENT_BACKUP);
                addBackupTotals(progress, ENVIRONMENT_BACKUP, scan, carried);
                opt.onRegionProcessed = bytes -> progress.advance(ENVIRONMENT_BACKUP, true, bytes);
                opt.onFileProcessed = bytes -> progress.advance(ENVIRONMENT_BACKUP, false, bytes);
            }
            SnapshotCreator creator = new SnapshotCreator(store, opt);
            int version = creator.create(source);
            for (String warning : creator.alerts) {  // also in the log; the mod shows these to operators
                err.println("Warning: game folder: " + warning);
            }
            Map<String, Object> manifest = Manifests.load(store, version);
            if (validate) {
                if (progress != null) {
                    addCheckTotals(progress, ENVIRONMENT_VALIDATION, scan, carried);
                    progress.setPhase(ENVIRONMENT_VALIDATION);
                }
                Validator.Result r = validator(store, a.flag("--full-validate"), progress, ENVIRONMENT_VALIDATION, creator)
                        .validate(version, source, 100);
                logValidation("Game folder", r);
                if (!r.valid.get()) {
                    readAllNext(store);
                    Map<String, Object> n = new LinkedHashMap<>();
                    n.put("status", "validation_failed");
                    n.put("timestamp", Orphans.now());
                    n.put("reason", "game folder validation failed");
                    n.put("environment_files_valid", r.filesValid.get());
                    n.put("environment_files_total", r.filesTotal.get());
                    n.put("environment_store_path", storePath.toString());
                    n.put("latest_environment_snapshot_version", (long) version);
                    n.put("keep_for_troubleshooting", true);
                    writeNotification(notifyPath, n);
                    return 2;
                }
            }
            writeCopyIndex(storePath, version, creator);
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("status", "success");
            n.put("timestamp", Orphans.now());
            n.put("latest_environment_snapshot_version", (long) version);
            n.put("environment_name", environmentName);
            n.put("environment_source_path", source.toString());
            n.put("environment_source_size", environmentSize);
            n.put("environment_snapshot_added_size", snapshotTotalNewSize(manifest));
            n.put("environment_store_path", storePath.toString());
            n.put("environment_store_total_size", storeTotalSize(store));
            writeNotification(notifyPath, n);
            Map<String, Object> endStats = new LinkedHashMap<>();
            endStats.put("version", version);
            Log.commandEnd("mod-backup-game-folder", true, endStats);
            if (progress != null) {
                progress.flush(true);
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            Log.exception("Game folder backup failed: " + e.getMessage(), e);
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("status", "backup_failed");
            n.put("timestamp", Orphans.now());
            n.put("reason", DiskFull.message(e, storePath));
            n.put("environment_store_path", storePath.toString());
            writeNotification(notifyPath, n);
            return 1;
        } finally {
            if (cleanupRoot != null && Files.exists(cleanupRoot)) {
                try {
                    FileOps.deleteWithRetries(cleanupRoot);
                    Files.delete(cleanupRoot.getParent());  // unless another copy is in it
                } catch (IOException ignored) {
                    // best effort: the next one sweeps it
                }
            }
        }
    }

    /** Deletes what copies of the game folder a day old or more an engine that was killed left in a store. */
    private static void sweepEnvironmentCopies(Path folder) {
        if (!Files.isDirectory(folder)) {
            return;
        }
        long before = System.currentTimeMillis() - 24 * 3600_000L;
        try {
            for (Path copy : FileOps.children(folder)) {
                if (copy.getFileName().toString().startsWith("dragonbackup_env_") && Files.getLastModifiedTime(copy).toMillis() < before) {
                    FileOps.deleteWithRetries(copy);
                    Log.info("Deleted " + copy + ", left by a backup that was stopped");
                }
            }
        } catch (IOException e) {
            Log.warning("Could not delete an old copy of the game folder in " + folder + ": " + e.getMessage());
        }
    }

    static long pid() {
        String name = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        try {
            return Long.parseLong(name.substring(0, name.indexOf('@')));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------------------
    // restore (mod options), snapshot-counts, list --json, restore-files
    // ------------------------------------------------------------------------------

    /** What a full-disk failure's reason adds once freedWhenFull deleted the temp copies. */
    static final String TEMP_COPIES_FREED = " The backup's temp copy of the world was deleted at once, so the game has room to save.";

    /**
     * A backup that failed because a disk is full deletes its temp copies at once instead of
     * keeping them for a later look: the game needs that space to save the world. (They are
     * copies of the world as it is, which stays where it was.)
     */
    private static boolean freedWhenFull(Throwable e, Path orphanManifest, Path tempCopyRoot, Path environmentCopyRoot,
                                         Path... stores) {
        java.util.List<Path> places = new ArrayList<>(Arrays.asList(stores));
        places.add(tempCopyRoot);
        if (!DiskFull.means(e, places.toArray(new Path[0]))) {
            return false;
        }
        boolean freed = true;
        for (Path copy : new Path[] {tempCopyRoot, environmentCopyRoot}) {
            if (copy == null || !Files.exists(copy)) {
                continue;
            }
            try {
                FileOps.deleteWithRetries(copy);
                Orphans.remove(orphanManifest, Orphans.TEMPCOPY, copy);
                Log.info("Deleted the temp copy " + copy + " at once: the disk is full");
            } catch (IOException | RuntimeException failed) {
                Log.warning("Failed to delete the temp copy " + copy + ": " + failed.getMessage());
                freed = false;
            }
        }
        return freed;
    }

    static final String ENVIRONMENT_RESTORE_WARNING = String.join(System.lineSeparator(),
            "This restores a game folder snapshot: the game folder's mods, configs and scripts as they were backed up.",
            "Mods and scripts are programs: they run with your account's rights when a game starts from the restored",
            "folder. Restore a game folder only from your own backups, or from a source you would trust with a modpack;",
            "a store from someone else deserves the same care as any modpack or world download.",
            "Nothing was restored. Run the same command again with --confirm to restore it.");

    /** Why a partial snapshot (Manifests.PARTIAL_KEY) is not restored, and how to anyway (the mods never do). */
    static String partialRefusal(int version, Map<String, Object> manifest) {
        Object partial = ((Map<?, ?>) manifest.get("metadata")).get(Manifests.PARTIAL_KEY);
        Object archive = partial instanceof Map ? ((Map<?, ?>) partial).get("archive") : null;
        if (partial instanceof Map && Manifests.PARTIAL_INCREMENTAL.equals(((Map<?, ?>) partial).get("reason"))) {
            return "Snapshot " + version + " is partial: it was imported from " + archive + ", which holds only the files that changed"
                    + " since an earlier backup. It lists the others as the snapshot before it had them, also any deleted in between."
                    + " Nothing was restored. To restore it anyway, use the command line with --allow-partial;"
                    + " restore-files restores its files one by one.";
        }
        return "Snapshot " + version + " is partial: " + (archive != null ? "it was imported from " + archive + ", which" : "its backup")
                + " was cut off before its end, and it lists what it lost as the snapshot before it had it."
                + " Nothing was restored. To restore it anyway, use the command line with --allow-partial;"
                + " restore-files restores its files one by one.";
    }

    /** How to restore anyway, after a restore refused for space (the mods name their own way). */
    static final String RESTORE_ANYWAY = "(--keep-free 0 restores anyway, if you accept that the disk may fill up.)";

    int restore(Main.ArgsView a, Path storePath) throws IOException {
        if (a.positional().size() < 2) {
            throw new Main.UsageException("restore needs SNAPSHOT and OUTPUT");
        }
        int version = snapshotNumber(a.positional().get(0), storePath);
        Path output = path(a.positional().get(1));
        if (a.one("--swap-into") != null) {
            // The mods restore into a folder of their own, and swap it in once the world is closed.
            return restoreInto(a, storePath, version, output, false);
        }
        Path gameFolder = path(a.one("--game-folder-output"));
        Path open = a.flag("--restore-game-folder") && gameFolder != null ? OpenWorld.in(gameFolder) : null;
        if (open != null) {
            throw new IOException(OpenWorld.refusal(open));  // before the world is restored too
        }
        try (java.io.Closeable held = OpenWorld.hold(output)) {
            return restoreInto(a, storePath, version, output, true);
        }
    }

    @SuppressWarnings("unchecked")
    private int restoreInto(Main.ArgsView a, Path storePath, int version, Path output, boolean commandLine) throws IOException {
        // From the command line, a restore that fails sets aside what it wrote into a new folder (the mods,
        // with --swap-into, clean up after their own); writing: the folder being written, while it is new.
        Path writing = commandLine && emptyOrMissing(output) ? output : null;
        Path progressFile = path(a.one("--progress-file"));
        boolean restoreEnvironment = a.flag("--restore-game-folder");
        ProgressReporter progress = progressFile != null ? new ProgressReporter(progressFile) : null;
        Long keepFree = Main.keepFree(a);
        Log.setupIfPresent(storePath, "restore");
        Map<String, Object> startArgs = new LinkedHashMap<>();
        startArgs.put("snapshot", version);
        startArgs.put("output", output);
        startArgs.put("store", storePath);
        Log.commandStart("restore", startArgs);
        TerminalProgress meter = TerminalProgress.start(err, quiet, "Restoring");
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            Map<String, Object> manifest = Manifests.loadMain(store, version);
            if (Manifests.isPartial(manifest) && !a.flag("--allow-partial")) {
                if (meter != null) {
                    meter.finish();
                }
                err.println(partialRefusal(version, manifest));
                return 1;
            }
            Map<String, Object> linked = linkedEnvironment(manifest);
            Object kind = manifest.getOrDefault("snapshot_kind", "world");
            if (("environment".equals(kind) || (restoreEnvironment && "world".equals(kind))) && !a.flag("--confirm")) {
                if (meter != null) {
                    meter.finish();
                }
                // As in game, where /dragonbackup restore confirm follows the warning (the mods pass --confirm then).
                err.println(ENVIRONMENT_RESTORE_WARNING);
                return 1;
            }
            SpaceGuard guard = null;
            Path keptRecord = path(a.one("--keep-unchanged"));
            if (progress != null || meter != null || keepFree != null) {
                long[] size = Restorer.restoreSize(store, Manifests.load(store, version));
                if (restoreEnvironment && "world".equals(manifest.getOrDefault("snapshot_kind", "world")) && linked != null) {
                    try (BackupStore env = BackupStore.openReadOnly((Path) linked.get("store_path"))) {
                        long[] envSize = Restorer.restoreSize(env, Manifests.load(env, (Integer) linked.get("version")));
                        for (int i = 0; i < size.length; i++) {
                            size[i] += envSize[i];
                        }
                    }
                }
                if (progress != null) {
                    progress.setPhase("restore");
                    progress.ensureRestoreTotals(size[1], size[0], ProgressReporter.work(size[0] + size[1], size[2]));
                }
                if (meter != null) {
                    meter.addTotal(size[0] + size[1], size[2]);
                }
                if (keepFree != null) {
                    // Counted whole, though the swap may keep some of it as it is.
                    boolean auto = keepFree == SnapshotCreator.AUTO_KEEP_FREE;
                    guard = SpaceGuard.forRestore(output, auto ? SpaceGuard.reserveFor(size[2]) : keepFree, auto);
                    if (keptRecord == null) {
                        guard.checkRoomFor(size[2]);
                    }  // else most of it may stay where it is; the guard looks before each file
                }
            }
            Restorer restorer = new Restorer(store, threads, quiet ? null : err::println);
            if (keptRecord != null && a.one("--swap-into") != null) {
                restorer.keep = KeptFiles.open(store, version, real(path(a.one("--swap-into"))), output, "world".equals(kind));
            }
            restorer.compare = commandLine && writing == null;
            restorer.spaceGuard = guard;
            restorer.onRegionProcessed = restoreProgress(progress, meter, true);
            restorer.onFileProcessed = restoreProgress(progress, meter, false);
            restorer.leaveOut = replacedOnSwap(a, Manifests.load(store, version));
            try {
                restorer.outsideLinks = Restorer.OutsideLinks.parse(a.one("--outside-links"));
            } catch (IllegalArgumentException e) {
                throw new Main.UsageException("--outside-links: " + e.getMessage());
            }
            Restorer.Result r = restorer.restore(version, output, null);
            if (meter != null) {
                meter.finish();
            }
            reportProblems("Restore error", r.errors);
            reportWarnings(r.warnings);
            Map<String, Object> endStats = new LinkedHashMap<>();
            endStats.put("version", version);
            endStats.put("output", output);
            Log.commandEnd("restore", r.ok(), endStats);
            if (!quiet) {
                err.println("Restored snapshot " + version + ": " + r.chunksRestored.get() + " chunks, " + r.filesRestored.get() + " files; "
                        + r.chunksFailed.get() + " chunks and " + r.filesFailed.get() + " files failed"
                        + alreadyThere(r)
                        + (r.leftOut.get() > 0 ? "; " + r.leftOut.get() + " region(s) and file(s) left for the swap to keep as they are" : ""));
            }
            if (!r.ok()) {
                setAsideIncomplete(writing);
                return 1;
            }
            writing = null;  // complete
            if (restorer.keep != null) {
                restorer.keep.save(keptRecord, output);
                Log.info("Left as they are, for the swap to move: " + restorer.keep.count() + " file(s), " + restorer.keep.keptBytes.get()
                        + " bytes; chunks taken from the files there: " + restorer.keep.chunksReused.get());
            }
            if (a.one("--swap-into") != null) {
                // Restored for a swap (the mods restore while the game goes on): on the disk for
                // good before the swap renames it into place, so that after a power cut the world
                // is whole, either as restored or as it was (docs/java-engine.md, Power cuts).
                FileOps.forceTree(output);
            }
            if (restoreEnvironment && "world".equals(manifest.getOrDefault("snapshot_kind", "world"))) {
                if (linked == null) {
                    if (!quiet) {
                        err.println("No linked game folder snapshot found for this world snapshot.");
                    }
                    return 1;
                }
                Path envOutput = path(a.one("--game-folder-output"));
                if (envOutput == null) {
                    String envName = (String) linked.get("environment_name");
                    if (envName == null || envName.isEmpty()) {
                        Path root = (Path) linked.get("environment_root");
                        envName = root != null ? root.getFileName().toString() : "gamefolder";
                    }
                    envOutput = output.getParent().resolve(FileOps.sanitizeStoreName(envName));
                }
                try (java.io.Closeable held = commandLine ? OpenWorld.hold(envOutput) : null;
                     BackupStore env = BackupStore.openReadOnly((Path) linked.get("store_path"))) {
                    writing = commandLine && emptyOrMissing(envOutput) ? envOutput : null;
                    Restorer envRestorer = new Restorer(env, threads, quiet ? null : err::println);
                    envRestorer.onRegionProcessed = restoreProgress(progress, meter, true);
                    envRestorer.onFileProcessed = restoreProgress(progress, meter, false);
                    envRestorer.outsideLinks = restorer.outsideLinks;
                    envRestorer.spaceGuard = guard;
                    envRestorer.compare = commandLine && writing == null;
                    Restorer.Result er = envRestorer.restore((Integer) linked.get("version"), envOutput, null);
                    if (meter != null) {
                        meter.finish();
                    }
                    if (!er.ok()) {
                        setAsideIncomplete(writing);
                        return 1;
                    }
                    writing = null;
                }
            }
            if (progress != null) {
                progress.setPhase("complete");
                progress.flush(true);
            }
            return 0;
        } catch (SpaceGuard.LowSpace e) {
            Log.error("Restore refused: " + e.getMessage());
            if (meter != null) {
                meter.finish();
            }
            err.println("Error: " + e.getMessage() + " " + RESTORE_ANYWAY);
            setAsideIncomplete(writing);  // the disk filled up while it wrote (before: nothing written)
            return 1;
        } catch (IOException | RuntimeException e) {
            Log.exception("Restore failed: " + e.getMessage(), e);
            if (meter != null) {
                meter.finish();
            }
            // Errors are shown even with -q, which only silences progress.
            err.println("Error: " + DiskFull.message(e, output, storePath));
            setAsideIncomplete(writing);
            return 1;
        }
    }

    /** What a restore into a folder with files in it found there as the snapshot has it (Restorer.compare), for its summary. */
    private static String alreadyThere(Restorer.Result r) {
        return r.alreadyThere.get() == 0 ? "" : "; " + r.alreadyThere.get() + " file(s) already as in the snapshot were left as they were";
    }

    /** A restore's progress callback: into the progress file, the terminal meter, both or neither (null). */
    private static java.util.function.LongConsumer restoreProgress(ProgressReporter progress, TerminalProgress meter, boolean region) {
        if (progress == null && meter == null) {
            return null;
        }
        return bytes -> {
            if (progress != null) {
                progress.advance("restore", region, bytes);
            }
            if (meter != null) {
                meter.advance(bytes);
            }
        };
    }

    /**
     * With --swap-into LIVE (the folder the restore will replace, with --snapshot-kind and the
     * rule files and --exclude-path the swap uses): what the swap will replace with live's
     * copy or remove, so the restore leaves it out; else null. A world snapshot of several
     * world folders (Bukkit's <level>, <level>_nether, ...; no level.dat at its top) is
     * swapped folder by folder, each beside live: each path goes by its own folder's rules.
     */
    @SuppressWarnings("unchecked")
    private java.util.function.Predicate<String> replacedOnSwap(Main.ArgsView a, Map<String, Object> manifest) throws IOException {
        Path live = path(a.one("--swap-into"));
        if (live == null || !Files.isDirectory(live)) {
            return null;
        }
        Path liveRoot = real(live);
        String kind = a.one("--snapshot-kind") != null ? a.one("--snapshot-kind") : "world";
        Path backupRules = path(a.one("--backup-policy-file"));
        Path restoreRules = path(a.one("--restore-policy-file"));
        Object files = manifest.get("other_files");
        if (kind.equals("world") && !(files instanceof Map && ((Map<String, Object>) files).containsKey("level.dat"))) {
            Map<String, java.util.function.Predicate<String>> folders = new java.util.HashMap<>();
            Set<String> names = new java.util.TreeSet<>();
            for (Object entries : new Object[]{manifest.get("regions"), files}) {
                for (String key : entries instanceof Map ? ((Map<String, Object>) entries).keySet() : Collections.<String>emptySet()) {
                    if (key.indexOf('/') > 0) {
                        names.add(key.substring(0, key.indexOf('/')));
                    }
                }
            }
            for (String name : names) {
                Path folder = liveRoot.resolveSibling(name);
                if (!name.equals("..") && !name.equals(".") && Files.isDirectory(folder)) {
                    folders.put(name, Preserve.replacedOnSwap(folder,
                            Preserve.backupPolicy(folder, kind, backupRules, null), Preserve.restorePolicy(folder, kind, restoreRules),
                            Collections.<String>emptyList(), Collections.<String>emptyList()));
                }
            }
            return key -> {
                int slash = key.indexOf('/');
                java.util.function.Predicate<String> folder = slash > 0 ? folders.get(key.substring(0, slash)) : null;
                return folder != null && folder.test(key.substring(slash + 1));
            };
        }
        List<Path> excludes = new ArrayList<>();
        List<String> keep = new ArrayList<>();
        for (String e : a.all("--exclude-path")) {
            Path p = real(liveRoot.resolve(e).normalize());
            if (p.startsWith(liveRoot) && !p.equals(liveRoot)) {
                excludes.add(p);
                keep.add(SourceScan.relative(liveRoot, p));
            }
        }
        return Preserve.replacedOnSwap(liveRoot, Preserve.backupPolicy(liveRoot, kind, backupRules, excludes),
                Preserve.restorePolicy(liveRoot, kind, restoreRules), keep, Collections.<String>emptyList());
    }

    /** A snapshot number, or "latest" for the store's newest snapshot. */
    static int snapshotNumber(String text, Path storePath) throws IOException {
        if (text.equals("latest")) {
            try (BackupStore store = BackupStore.openReadOnly(storePath)) {
                List<Integer> versions = store.snapshotVersions();
                if (versions.isEmpty()) {
                    throw new Main.UsageException("the store has no snapshots");
                }
                return versions.get(versions.size() - 1);
            }
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new Main.UsageException("invalid snapshot " + text + " (a snapshot number or \"latest\")");
        }
    }

    static Map<String, Object> linkedEnvironment(Map<String, Object> manifest) {
        Object meta = manifest.get("metadata");
        if (!(meta instanceof Map)) {
            return null;
        }
        Map<?, ?> m = (Map<?, ?>) meta;
        Object version = m.get("linked_environment_snapshot_version");
        Object store = m.get("linked_environment_store");
        if (version == null || !(store instanceof String) || ((String) store).isEmpty()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", ((Number) version).intValue());
        out.put("store_path", Paths.get((String) store));
        Path root = m.get("linked_environment_root") instanceof String ? Paths.get((String) m.get("linked_environment_root")) : null;
        out.put("environment_root", root);
        out.put("environment_name", m.get("linked_environment_name") instanceof String ? m.get("linked_environment_name") : null);
        return out;
    }

    int snapshotCounts(Main.ArgsView a, Path storePath) throws IOException {
        int version;
        try {
            version = Integer.parseInt(a.positional().get(0));
        } catch (RuntimeException e) {
            err.println("Error: Requires integer version number");
            return 1;
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            Map<String, Object> manifest = Manifests.load(store, version);
            // What a restore of it writes, its private section's files included.
            long[] c = Restorer.restoreSize(store, manifest);
            counts.put("snapshot_kind", String.valueOf(manifest.getOrDefault("snapshot_kind", "world")));
            counts.put("region_file_count", c[0]);
            counts.put("other_file_count", c[1]);
            counts.put("total_bytes", c[2]);
            counts.put("work", ProgressReporter.work(c[0] + c[1], c[2]));
        }
        if (a.flag("--json")) {
            out.println(Json.write(counts, true));
        } else {
            out.println("Snapshot counts: " + counts.get("region_file_count") + " region files, " + counts.get("other_file_count")
                    + " other files (" + counts.get("snapshot_kind") + ")");
        }
        return 0;
    }

    /** Metadata that list --json shows for each snapshot (the mods' info command reads it). */
    static final String[] LISTED_METADATA = {"note", "initiated_by", "source_size", "linked_environment_snapshot_version",
            "linked_world_snapshot_version", Manifests.PARTIAL_KEY};

    static List<Object> listSnapshots(BackupStore store, java.util.Collection<Integer> versions) {
        // The game folder stores the snapshots are linked to (nearly always one), each opened once.
        Map<String, BackupStore> environments = new HashMap<>();
        try {
            return listSnapshots(store, versions, environments);
        } finally {
            for (BackupStore env : environments.values()) {
                if (env != null) {
                    env.close();
                }
            }
        }
    }

    /** The store at a path, opened read-only the first time, or null if it cannot be. */
    private static BackupStore openOnce(Map<String, BackupStore> opened, String path) {
        if (!opened.containsKey(path)) {
            BackupStore store = null;
            try {
                if (Files.exists(Paths.get(path).resolve(BackupStore.DB_FILENAME))) {
                    store = BackupStore.openReadOnly(Paths.get(path));
                }
            } catch (IOException | RuntimeException ignored) {
                // unavailable
            }
            opened.put(path, store);
        }
        return opened.get(path);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> listSnapshots(BackupStore store, java.util.Collection<Integer> versions,
                                              Map<String, BackupStore> environments) {
        List<Object> out = new ArrayList<>();
        for (int version : versions) {
            try {
                Map<String, Object> m = Manifests.loadMain(store, version);
                Map<String, Object> s = m.get("stats") instanceof Map ? (Map<String, Object>) m.get("stats") : new LinkedHashMap<>();
                long newChunks = num(s, "added_chunks_size") + num(s, "updated_chunks_size");
                long diffChunks = num(s, "diff_chunks_size");
                long newFiles = num(s, "added_files_size") + num(s, "updated_files_size") + num(s, "new_files_size");
                long diffFiles = num(s, "diff_files_size");
                long manifestSize = num(s, "manifest_size");
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("version", (long) version);
                info.put("name", m.get("name"));
                info.put("snapshot_kind", m.getOrDefault("snapshot_kind", "world"));
                info.put("world_name", m.get("world_name"));
                info.put("created_at", m.get("created_at"));
                info.put("minecraft_version", m.get("minecraft_version"));
                info.put("enable_diffs", m.getOrDefault("enable_diffs", false));
                info.put("chunks", num(s, "total_chunks"));
                info.put("added_chunks", num(s, "added_chunks"));
                info.put("updated_chunks", num(s, "updated_chunks"));
                info.put("diff_chunks", num(s, "diff_chunks"));
                info.put("unchanged_chunks", num(s, "unchanged_chunks"));
                info.put("resaved_chunks", num(s, "resaved_chunks"));
                info.put("files", num(s, "total_files"));
                info.put("added_files", s.containsKey("added_files") ? num(s, "added_files") : num(s, "new_files"));
                info.put("updated_files", num(s, "updated_files"));
                info.put("diff_files", num(s, "diff_files"));
                info.put("unchanged_files", num(s, "unchanged_files"));
                info.put("new_chunks_size", newChunks);
                info.put("diff_chunks_size", diffChunks);
                info.put("new_files_size", newFiles);
                info.put("diff_files_size", diffFiles);
                info.put("manifest_size", manifestSize);
                info.put("total_new_size", newChunks + diffChunks + newFiles + diffFiles + manifestSize);
                info.put("store_total_size", s.get(io.github.dcc5480.dragonbackup.core.store.StoreSize.KEY));
                info.put("environment_files", null);
                info.put("environment_total_new_size", null);
                info.put("environment_store_total_size", null);
                Object meta = m.get("metadata");
                Map<?, ?> md = meta instanceof Map ? (Map<?, ?>) meta : Collections.emptyMap();
                for (String key : LISTED_METADATA) {
                    info.put(key, md.get(key));
                }
                info.put("chunk_range", m.get("chunk_range"));
                if ("world".equals(m.getOrDefault("snapshot_kind", "world")) && meta instanceof Map) {
                    Object envStore = ((Map<?, ?>) meta).get("linked_environment_store");
                    Object envVersion = ((Map<?, ?>) meta).get("linked_environment_snapshot_version");
                    BackupStore env = envStore instanceof String && !((String) envStore).isEmpty() && envVersion instanceof Number
                            ? openOnce(environments, (String) envStore) : null;
                    if (env != null) {
                        try {
                            Map<String, Object> em = Manifests.loadMain(env, ((Number) envVersion).intValue());
                            Map<String, Object> es = em.get("stats") instanceof Map ? (Map<String, Object>) em.get("stats") : new LinkedHashMap<>();
                            info.put("environment_files", num(es, "total_files"));
                            info.put("environment_total_new_size", num(es, "added_files_size") + num(es, "updated_files_size")
                                    + num(es, "diff_files_size") + num(es, "manifest_size"));
                            info.put("environment_store_total_size", es.get(io.github.dcc5480.dragonbackup.core.store.StoreSize.KEY));
                        } catch (IOException | RuntimeException ignored) {
                            // game folder store unavailable
                        }
                    }
                }
                out.add(info);
            } catch (IOException | RuntimeException e) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("version", (long) version);
                info.put("error", String.valueOf(e.getMessage()));
                out.add(info);
            }
        }
        return out;
    }

    private static long num(Map<String, Object> s, String key) {
        Object v = s.get(key);
        return v instanceof Number ? ((Number) v).longValue() : 0;
    }

    int restoreFiles(Main.ArgsView a, Path storePath) throws IOException {
        if (a.positional().size() < 2) {
            throw new Main.UsageException("restore-files needs SNAPSHOT and OUTPUT");
        }
        int version = snapshotNumber(a.positional().get(0), storePath);
        Path output = path(a.positional().get(1));
        try (java.io.Closeable held = OpenWorld.hold(output)) {
            return restoreFilesInto(a, storePath, version, output);
        }
    }

    @SuppressWarnings("unchecked")
    private int restoreFilesInto(Main.ArgsView a, Path storePath, int version, Path output) throws IOException {
        Path writing = emptyOrMissing(output) ? output : null;  // set aside if the restore fails (restore)
        List<String> patterns = a.all("--path");
        if (patterns.isEmpty()) {
            throw new Main.UsageException("--path is required");
        }
        for (String p : patterns) {
            String problem = ScanPolicy.commandPatternProblem("--path", p);
            if (problem != null) {
                throw new Main.UsageException(problem);
            }
        }
        Long keepFree = Main.keepFree(a);
        List<String> regions;
        List<String> files;
        long bytes = 0;  // what they restore to (the private section's other files not counted)
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            Map<String, Object> manifest = Manifests.load(store, version);
            regions = matchingKeys((Map<String, Object>) manifest.get("regions"), patterns);
            files = matchingKeys((Map<String, Object>) manifest.get("other_files"), patterns);
            bytes += selectedBytes(store, (Map<String, Object>) manifest.get("regions"), regions, true)
                    + selectedBytes(store, (Map<String, Object>) manifest.get("other_files"), files, false);
            Map<String, Object> privateManifest = Restorer.privateManifest(store, manifest);
            if (privateManifest != null) {
                List<String> privateRegions = matchingKeys((Map<String, Object>) privateManifest.get("regions"), patterns);
                bytes += selectedBytes(null, (Map<String, Object>) privateManifest.get("regions"), privateRegions, true);
                regions.addAll(privateRegions);
                files.addAll(matchingKeys((Map<String, Object>) privateManifest.get("other_files"), patterns));
            }
        }
        if (regions.isEmpty() && files.isEmpty()) {
            if (!quiet) {
                err.println("No files matched the requested restore patterns.");
            }
            return 1;
        }
        // Region files (chunk-level storage) are rebuilt whole, like any other matched file.
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            Restorer restorer = new Restorer(store, threads, null);
            if (keepFree != null) {
                boolean auto = keepFree == SnapshotCreator.AUTO_KEEP_FREE;
                restorer.spaceGuard = SpaceGuard.forRestore(output, auto ? SpaceGuard.reserveFor(bytes) : keepFree, auto);
                restorer.spaceGuard.checkRoomFor(bytes);
            }
            restorer.compare = writing == null;
            Restorer.Result r = restorer.restoreSelected(version, output, regions, files);
            reportProblems("Restore error", r.errors);
            reportWarnings(r.warnings);
            long failed = r.filesFailed.get() + (r.chunksFailed.get() > 0 ? 1 : 0);
            if (!quiet) {
                err.println("Restored selected files: " + (regions.size() + files.size() - failed - r.alreadyThere.get()) + " restored, " + failed + " failed"
                        + alreadyThere(r));
            }
            if (!r.ok()) {
                setAsideIncomplete(writing);
                return 1;
            }
            return 0;
        } catch (SpaceGuard.LowSpace e) {
            err.println("Error: " + e.getMessage() + " " + RESTORE_ANYWAY);
            setAsideIncomplete(writing);
            return 1;
        } catch (IOException | RuntimeException e) {
            setAsideIncomplete(writing);
            throw e;
        }
    }

    /** Whether a restore's output folder is new: missing, or an empty folder. */
    private static boolean emptyOrMissing(Path dir) {
        if (dir == null || !Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        if (!Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (java.util.stream.Stream<Path> entries = Files.list(dir)) {
            return !entries.findAny().isPresent();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * A command-line restore into a new folder failed: what it wrote is only part of the
     * snapshot, so the folder is renamed {@code <name>.incomplete} (then -2, -3, ...), and
     * nobody takes it for the restored world. A folder that held files before is left as it
     * is (they and the restore's are mixed). Null, or nothing written: nothing to do.
     */
    private void setAsideIncomplete(Path dir) {
        if (dir == null || emptyOrMissing(dir)) {
            return;
        }
        Path target = dir.resolveSibling(dir.getFileName() + ".incomplete");
        for (int i = 2; Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS); i++) {
            target = dir.resolveSibling(dir.getFileName() + ".incomplete-" + i);
        }
        try {
            Files.move(dir, target);
            Log.warning("The failed restore's output was moved to " + target);
            err.println("The restore is incomplete: what it could restore was moved to " + target
                    + " (only part of the snapshot: not for use as it is; delete it when you no longer need it).");
        } catch (IOException | RuntimeException e) {
            err.println("The restore is incomplete: " + dir + " holds only part of the snapshot, not for use as it is"
                    + " (it could not be renamed: " + e.getMessage() + ").");
        }
    }

    /** What the keys of a manifest section restore to (Restorer.entryBytes; store null: other files count 0). */
    private static long selectedBytes(BackupStore store, Map<String, Object> section, List<String> keys, boolean region) {
        long total = 0;
        for (String key : keys) {
            total += Restorer.entryBytes(store, key, section.get(key), region);
        }
        return total;
    }

    /**
     * Keys of a manifest section the patterns select, without error entries: the same
     * patterns as remove and the moves (rule-file syntax, a folder taking all inside it).
     */
    private static List<String> matchingKeys(Map<String, Object> section, List<String> patterns) {
        ScanPolicy.Compiled compiled = ScanPolicy.compilePatterns(patterns);
        // A partial snapshot's start of the file its zip was cut in: only for a pattern naming its folder.
        boolean partialNamed = false;
        for (String p : patterns) {
            partialNamed |= p.replaceFirst("^/", "").startsWith(Manifests.PARTIAL_FOLDER.substring(0, Manifests.PARTIAL_FOLDER.length() - 1));
        }
        List<String> matched = new ArrayList<>();
        for (Map.Entry<String, Object> e : new TreeMap<>(section).entrySet()) {
            if (e.getValue() instanceof Map && ((Map<?, ?>) e.getValue()).containsKey(Manifests.ERROR_KEY)) {
                continue;
            }
            if (!partialNamed && e.getKey().startsWith(Manifests.PARTIAL_FOLDER)) {
                continue;
            }
            if (compiled.excludes(BackupStore.normalizeKey(e.getKey()))) {
                matched.add(e.getKey());
            }
        }
        return matched;
    }

    // ------------------------------------------------------------------------------
    // restore-preserve-ignored / complete-restore-swap
    // ------------------------------------------------------------------------------

    int restorePreserveIgnored(Main.ArgsView a) {
        try {
            Path source = real(path(require(a, "--source-path")));
            Path dest = real(path(require(a, "--dest-path")));
            String kind = a.one("--snapshot-kind") != null ? a.one("--snapshot-kind") : "world";
            List<Path> excludes = new ArrayList<>();
            for (String e : a.all("--exclude-path")) {
                excludes.add(path(e));
            }
            ScanPolicy backup = Preserve.backupPolicy(source, kind, path(a.one("--backup-policy-file")), excludes);
            ScanPolicy restore = Preserve.restorePolicy(source, kind, path(a.one("--restore-policy-file")));
            Map<String, Object> result = Preserve.movePreserved(source, dest, backup, restore);
            if (a.flag("--json")) {
                out.println(Json.write(result, true));
            } else if (!quiet) {
                out.println("Moved " + result.get("paths_moved") + " ignored paths into restored tree (" + result.get("files_moved") + " files, "
                        + result.get("directories_moved") + " directories, " + result.get("bytes_moved") + " bytes; "
                        + result.get("conflicts_skipped") + " conflicts skipped).");
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("Error: " + e.getMessage());
            return 1;
        }
    }

    private void helperDiagnostic(String message) {
        err.println("[restore-helper] " + message);
        err.flush();
        Log.info(message);
    }

    private static Path requireStatePath(Map<String, Object> state, String key) throws IOException {
        Object v = state.get(key);
        if (!(v instanceof String) || ((String) v).isEmpty()) {
            throw new IOException("Restore state is missing required path: " + key);
        }
        return real(Paths.get((String) v));
    }

    /** Writes a restore state whole: on disk (flushed) before it replaces the old one, as swaps go by it. */
    private static void writeState(Path stateFile, Map<String, Object> state) throws IOException {
        Files.createDirectories(stateFile.toAbsolutePath().getParent());
        Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
        Map<String, Object> sorted = new TreeMap<>(state);
        byte[] bytes = (Json.write(sorted, true) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(tmp, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                ch.write(buffer);
            }
            ch.force(true);
        }
        FileOps.replaceWithRetries(tmp, stateFile);
    }

    /**
     * Waits for the game to exit, or, with orWhenTold, for a line on standard input: the server
     * is done with its files and stays only until the swap is (BackupProcess.letHelperSwap).
     * True if it was told.
     *
     * <p>gameLock is the file the game keeps locked until its process ends, however it ends
     * (BackupProcess.holdGameLock). Looking a process up can fail or never answer in a
     * launcher's sandbox (tasklist needs WMI, which a sandbox may refuse), so a lock seen held
     * goes before that. It is returned locked in held[0]: a game started now sees the swap has begun.
     */
    private boolean waitForGameExit(long pid, Path gameLock, boolean orWhenTold, FileChannel[] held) {
        boolean seenHeld = false;
        boolean free = false;
        long freeSince = 0L;
        while (pid > 0 || gameLock != null) {
            if (gameLock != null && !free) {
                try {
                    if (held[0] == null) {
                        held[0] = FileChannel.open(gameLock, java.nio.file.StandardOpenOption.WRITE);
                    }
                    free = held[0].tryLock() != null;
                    freeSince = System.nanoTime();
                    seenHeld |= !free;
                } catch (IOException | RuntimeException e) {
                    helperDiagnostic("No game lock to go by (" + e + "): waiting for the process");
                    gameLock = null;  // deleted, or a drive without locks
                }
            }
            if (free || gameLock == null) {
                Boolean alive = pid > 0 ? processAlive(pid) : Boolean.FALSE;
                // A lock never seen held may be on a drive where locks mean nothing: the
                // process decides. One seen held was let go as the process ended, which then
                // has a moment to be gone altogether.
                if (Boolean.FALSE.equals(alive) || free && (alive == null
                        || seenHeld && System.nanoTime() - freeSince > 10_000_000_000L)) {
                    return false;
                }
            }
            try {
                if (orWhenTold && System.in.available() > 0) {
                    return true;
                }
            } catch (IOException e) {
                orWhenTold = false;  // the game is exiting without a word: its exit is waited for
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** The names directly in the game folder a restore replaces; null for a world's restore, or if they cannot be listed. */
    private static Set<String> gameFolderEntries(Map<String, Object> state) {
        Object env = state.get("live_environment_path");
        if (!(env instanceof String) || ((String) env).isEmpty()) {
            return null;
        }
        try {
            Set<String> names = new java.util.TreeSet<>();
            for (Path child : FileOps.children(Paths.get((String) env))) {
                names.add(child.getFileName().toString());
            }
            return names;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * What was in the game folder while the game ran and went as it closed: a launcher's, set
     * up for each start and removed after it. Dawn's Auto Sync does so with a profile's mods/,
     * resourcepacks/, shaderpacks/, options.txt and optionsshaders.txt, and starts no game
     * while a restored one is in their place. Waits until the folder has stayed the same for
     * 2 s (10 s at most), as the launcher may still be at it. Never the entry that holds the
     * world restored; nothing if the folder cannot be listed, or is empty (a drive gone).
     */
    private static List<String> removedOnClose(Map<String, Object> state, Set<String> whileRunning) {
        List<String> removed = new ArrayList<>();
        if (whileRunning == null) {
            return removed;
        }
        // Gone at two looks in a row counts, even if there again after (a launcher that starts the
        // game again meanwhile puts its own back); once may be a program replacing its file.
        Set<String> gone = new java.util.TreeSet<>();
        Set<String> now = null;
        for (int same = 0, tries = 0; same < 4 && tries <= 20; tries++) {
            if (tries > 0) {
                sleep(500);
            }
            Set<String> next = gameFolderEntries(state);
            if (next == null || next.isEmpty()) {
                return removed;
            }
            for (String name : whileRunning) {
                if (now != null && !now.contains(name) && !next.contains(name)) {
                    gone.add(name);
                }
            }
            same = next.equals(now) ? same + 1 : 0;
            now = next;
        }
        Path world = state.get("live_world_path") instanceof String ? Paths.get((String) state.get("live_world_path")) : null;
        Path env = Paths.get((String) state.get("live_environment_path"));
        for (String name : gone) {
            if (world == null || !world.startsWith(env.resolve(name))) {
                removed.add(name);
            }
        }
        return removed;
    }

    /**
     * Whether a process exists, or null if that cannot be told (/proc, else Java 9's
     * ProcessHandle, else ps / tasklist; this runs on Java 8). Small container images have no
     * ps, or one that knows no -p, and a sandbox may refuse either, which must not read as
     * "it has exited": the swap would move the files of a running game.
     */
    static Boolean processAlive(long pid) {
        if (Files.isDirectory(Paths.get("/proc/self"))) {
            return Files.isDirectory(Paths.get("/proc", Long.toString(pid)));
        }
        if (handleAlive(pid)) {
            return true;
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        return windows
                ? listed(new ProcessBuilder("tasklist", "/FI", "PID eq " + pid, "/NH", "/FO", "CSV"), "\"" + pid + "\"", 0)
                : listed(new ProcessBuilder("ps", "-p", Long.toString(pid), "-o", "pid="), Long.toString(pid), 1);
    }

    /** Java 9 and later: whether the system shows this process (false also when it refuses to). */
    private static boolean handleAlive(long pid) {
        try {
            Class<?> type = Class.forName("java.lang.ProcessHandle");
            Object handle = ((java.util.Optional<?>) type.getMethod("of", long.class).invoke(null, pid)).orElse(null);
            return handle != null && Boolean.TRUE.equals(type.getMethod("isAlive").invoke(handle));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether a tool that lists processes names this one: null if it could not be run, gave no
     * answer in 10 s, or ended otherwise than it does for a process that is gone.
     */
    static Boolean listed(ProcessBuilder tool, String name, int exitWhenGone) {
        Process p = null;
        try {
            p = tool.redirectErrorStream(true).start();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                return null;
            }
            if (new String(readAll(p.getInputStream()), java.nio.charset.StandardCharsets.UTF_8).contains(name)) {
                return true;
            }
            return p.exitValue() == exitWhenGone ? Boolean.FALSE : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (p != null) {
                p.destroyForcibly();
            }
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = in.read(b)) > 0) {
            buf.write(b, 0, n);
        }
        return buf.toByteArray();
    }

    /** Whether the world's session.lock can be locked (no running game holds it). */
    static boolean sessionLockFree(Path lock) {
        if (!Files.exists(lock)) {
            return true;
        }
        try (RandomAccessFile raf = new RandomAccessFile(lock.toFile(), "rw"); FileChannel ch = raf.getChannel()) {
            FileLock l = ch.tryLock(0, 1, false);
            if (l == null) {
                return false;
            }
            l.release();
            return true;
        } catch (IOException | java.nio.channels.OverlappingFileLockException e) {
            return false;
        }
    }

    private static void waitForWorldUnlock(Path worldRoot, double timeoutSeconds) throws IOException {
        Path lock = worldRoot.resolve("session.lock");
        long deadline = System.nanoTime() + (long) (Math.max(1.0, timeoutSeconds) * 1e9);
        while (true) {
            if (sessionLockFree(lock)) {
                sleep(500);
                if (sessionLockFree(lock)) {
                    return;
                }
            }
            if (System.nanoTime() >= deadline) {
                throw new IOException("Timed out waiting for world session lock to release: " + worldRoot);
            }
            sleep(250);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String describe(Path p) {
        try {
            if (!Files.exists(p)) {
                return p + " [missing]";
            }
            StringBuilder sb = new StringBuilder(p.toString()).append(" [").append(Files.isDirectory(p) ? "dir" : "file");
            sb.append(" mtime=").append(Files.getLastModifiedTime(p).toMillis() / 1000);
            if (Files.isDirectory(p)) {
                sb.append(" children=").append(FileOps.children(p).size());
            } else {
                sb.append(" size=").append(Files.size(p));
            }
            return sb.append(']').toString();
        } catch (IOException e) {
            return p + " [error=" + e.getMessage() + "]";
        }
    }

    private static Map<String, Object> zeroPreserve() {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : new String[]{"paths_selected", "paths_moved", "files_moved", "directories_moved", "bytes_moved", "conflicts_skipped"}) {
            m.put(k, 0L);
        }
        return m;
    }

    private static void addStats(Map<String, Object> total, Map<String, Object> add) {
        for (Map.Entry<String, Object> e : add.entrySet()) {
            total.put(e.getKey(), ((Number) total.getOrDefault(e.getKey(), 0L)).longValue() + ((Number) e.getValue()).longValue());
        }
    }

    /** Most problems listed in a log or on screen. */
    static final int MAX_LOGGED_PROBLEMS = 10000;
    static final int MAX_PRINTED_PROBLEMS = 20;

    /**
     * Logs every problem (up to {@link #MAX_LOGGED_PROBLEMS}) and prints the first few, so
     * damaged chunks can be found from the log.
     */
    private void reportWarnings(List<String> warnings) {
        for (String w : new ArrayList<>(warnings)) {
            Log.warning(w);
            err.println("Warning: " + w);
        }
    }

    static void reportProblems(String label, List<String> problems) {
        List<String> all;
        synchronized (problems) {
            all = new ArrayList<>(problems);
        }
        for (int i = 0; i < all.size() && i < MAX_LOGGED_PROBLEMS; i++) {
            Log.error(label + ": " + all.get(i));
        }
        if (all.size() > MAX_LOGGED_PROBLEMS) {
            Log.error((all.size() - MAX_LOGGED_PROBLEMS) + " more not listed");
        }
        for (int i = 0; i < all.size() && i < MAX_PRINTED_PROBLEMS; i++) {
            System.err.println(label + ": " + all.get(i));
        }
        if (all.size() > MAX_PRINTED_PROBLEMS) {
            Path log = Log.file();
            System.err.println("... " + (all.size() - MAX_PRINTED_PROBLEMS) + " more" + (log != null ? ", all listed in " + log : ""));
        }
    }

    private static Path existingOrNull(Object raw) {
        if (!(raw instanceof String) || ((String) raw).isEmpty()) {
            return null;
        }
        Path p = real(Paths.get((String) raw));
        return Files.exists(p) ? p : null;
    }

    private static Path ifExists(Path p) {
        return p != null && Files.exists(p) ? p : null;
    }

    /** A rule file currentRuleFile names, where it is before the game folder's entries move (or null). */
    private static Path beforeMoves(Path p, Path liveEnv, Path rollbackEnv) {
        return ifExists(p != null && p.startsWith(rollbackEnv) ? liveEnv.resolve(rollbackEnv.relativize(p).toString()) : p);
    }

    /** ... and after (its folder may have stayed in place), or null. */
    private static Path afterMoves(Path p, Path liveEnv, Path rollbackEnv) {
        Path moved = ifExists(p);
        return moved != null ? moved : beforeMoves(p, liveEnv, rollbackEnv);
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object raw) {
        if (!(raw instanceof List)) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (Object o : (List<Object>) raw) {
            out.add(String.valueOf(o));
        }
        return out;
    }

    /**
     * A rule file named in a game folder restore's state, moved along with the current game
     * folder (liveEnv) to rollbackEnv when it is inside it. States from before the mod named
     * them: config/dragonbackup/{fallbackName} of the current game folder.
     */
    private static Path currentRuleFile(Map<String, Object> state, String key, String fallbackName, Path liveEnv, Path rollbackEnv) {
        Object raw = state.get(key);
        Path p = raw instanceof String && !((String) raw).isEmpty() ? real(Paths.get((String) raw))
                : liveEnv.resolve("config").resolve("dragonbackup").resolve("rules").resolve(fallbackName);
        return p.startsWith(liveEnv) ? rollbackEnv.resolve(liveEnv.relativize(p).toString()) : p;
    }

    /** A path the state gives relative to the game folder that stays inside it (no "..", not absolute). */
    private static boolean insideRelpath(Object r) {
        if (!(r instanceof String) || ((String) r).isEmpty()) {
            return false;
        }
        String s = ((String) r).replace('\\', '/');
        if (s.startsWith("/") || (s.length() > 1 && s.charAt(1) == ':')) {
            return false;
        }
        for (String part : s.split("/")) {
            if (part.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private static Path move(Path from, Path to) throws IOException {
        Path moved = FileOps.moveWithRetries(from, to);
        // The rename on the disk for good before the state file records the next step.
        FileOps.force(to.toAbsolutePath().getParent());
        FileOps.force(from.toAbsolutePath().getParent());
        return moved;
    }

    /**
     * A swap's progress, in its state file: before each step the state says "swapping", which
     * folder (swap_entry) and which step (swap_step), so a swap cut short by the game or the
     * computer stopping is undone or finished from there by the next complete-restore-swap
     * (the mods run one at startup, before any world opens; see undoable). Steps, in order,
     * for each folder swapped:
     * delete a rollback copy left from before, move the live folder to the rollback place,
     * move the restored folder into place, then carry over what persists, in two halves
     * (preserve, preserve_moves; see Preserve.movePreserved), for each folder carried over
     * from (a game folder swap carries over into its worlds too: preserve_world_N...).
     */
    static final class SwapJournal {
        static final List<String> MOVES = Collections.unmodifiableList(java.util.Arrays.asList(
                "clear_rollback", "move_live", "move_restored"));
        private List<String> steps = new ArrayList<>(MOVES);
        private final Path stateFile;
        private final Map<String, Object> state;
        /** Where a swap that was cut short got to (-1 and null for a new swap). */
        private final int entry;
        private final String step;

        SwapJournal(Path stateFile, Map<String, Object> state) {
            this.stateFile = stateFile;
            this.state = state;
            boolean resuming = "swapping".equals(state.get("status"));
            this.entry = resuming && state.get("swap_entry") instanceof Number ? ((Number) state.get("swap_entry")).intValue() : -1;
            this.step = resuming ? String.valueOf(state.get("swap_step")) : null;
        }

        boolean resumed() {
            return step != null;
        }

        /** The steps for each folder, in order: MOVES, then the preserve steps of this kind of swap. */
        void steps(String... preserves) {
            steps = new ArrayList<>(MOVES);
            steps.addAll(java.util.Arrays.asList(preserves));
        }

        /** Whether this step of this folder was done before the swap was cut short. */
        boolean done(int i, String s) {
            return step != null && (i < entry || (i == entry && steps.indexOf(s) < steps.indexOf(step)));
        }

        /** Whether the swap was cut short during this step of this folder. */
        boolean cutShort(int i, String s) {
            return step != null && i == entry && s.equals(step);
        }

        /** Whether some step of this folder was begun before. */
        boolean begun(int i) {
            return step != null && i <= entry;
        }

        /** Records the step about to be taken (and the folders, at the first). */
        void begin(int i, String s, List<Path[]> entries) throws IOException {
            if (!"swapping".equals(state.get("status"))) {
                state.put("swap_of", state.get("status"));
                state.put("swap_started_at", Orphans.now());
                state.put("status", "swapping");
                List<Object> list = new ArrayList<>();
                for (Path[] e : entries) {
                    List<Object> paths = new ArrayList<>();
                    for (Path p : e) {
                        paths.add(p.toString());
                    }
                    list.add(paths);
                }
                state.put("swap_entries", list);
            }
            state.put("swap_entry", (long) i);
            state.put("swap_step", s);
            writeState(stateFile, state);
        }

        /** Writes the state as it is now (before the first step: what was prepared for it). */
        void record() throws IOException {
            writeState(stateFile, state);
        }

        /** The folders a swap that was cut short recorded (a world's parts move out of their bundle), or null. */
        @SuppressWarnings("unchecked")
        List<Path[]> recordedEntries() {
            Object raw = state.get("swap_entries");
            if (step == null || !(raw instanceof List)) {
                return null;
            }
            List<Path[]> out = new ArrayList<>();
            for (Object e : (List<Object>) raw) {
                List<Object> paths = (List<Object>) e;
                Path[] p = new Path[paths.size()];
                for (int k = 0; k < p.length; k++) {
                    p[k] = Paths.get(String.valueOf(paths.get(k)));
                }
                out.add(p);
            }
            return out;
        }
    }

    private static final String EVERYTHING_PUT_BACK = "; everything was put back as it was before the restore";

    /** Which sides of a game folder swap's entry existed (swap_entry_sides; a world's are all BOTH). */
    private static final String BOTH = "both";
    private static final String LIVE_ONLY = "live";
    private static final String RESTORED_ONLY = "restored";

    /** A world folder that is a link, swapped only with swap_through_link: never waited out as a world in use. */
    static final class LinkedWorld extends IOException {
        LinkedWorld(String message) {
            super(message);
        }
    }

    /**
     * One move of a swap. Cut short, it is finished: FileOps.moveWithRetries renames (all or
     * nothing) or, across drives, copies beside the target, renames the copy into place once
     * complete and only then deletes the source, so a target that exists is complete and a
     * source still beside it is what was left to delete.
     */
    private static void swapMove(Path from, Path to, boolean cutShort) throws IOException {
        if (cutShort) {
            FileOps.deleteWithRetries(to.resolveSibling(to.getFileName() + ".dragonbackup-moving"));
            if (Files.exists(to, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                FileOps.deleteWithRetries(from);
                return;
            }
        }
        move(from, to);
    }

    private Map<String, Object> applyWorldSwap(Map<String, Object> state, SwapJournal journal) throws IOException {
        journal.steps(KEEP, "preserve", "preserve_moves");
        Path live = requireStatePath(state, "live_world_path");
        Path restored = requireStatePath(state, "restored_world_path");
        Path rollback = requireStatePath(state, "rollback_world_path");
        Path backupPolicyFile = existingOrNull(state.get("world_backup_policy_file"));
        Path restorePolicyFile = existingOrNull(state.get("world_restore_policy_file"));
        Map<String, Object> total = zeroPreserve();
        List<Path[]> entries = journal.recordedEntries();
        if (entries == null) {
            if (!Files.exists(restored)) {
                throw new IOException("Prepared restored world is missing: " + restored);
            }
            if (!Files.exists(live)) {
                throw new IOException("Live world path is missing before deferred swap: " + live);
            }
            entries = new ArrayList<>();
            if (isMultiRootBundle(restored, live.getFileName().toString())) {
                for (String name : bundleChildNames(restored)) {
                    Path child = restored.resolve(name);
                    Path rollbackChild = name.equals(live.getFileName().toString()) ? rollback : rollback.getParent().resolve(name);
                    entries.add(new Path[]{live.getParent().resolve(name), child, rollbackChild});
                }
            }
            if (entries.isEmpty()) {
                entries.add(new Path[]{live, restored, rollback});
            }
            // A world folder that is a link (or junction) to a folder elsewhere, on another
            // drive say: swapping it would move aside, and in time delete, a folder outside the
            // game folder, which a link someone else made could choose. Only with
            // swap_through_link (the mods' linkedWorlds "on") is the folder it leads to
            // swapped, and the link stays; otherwise nothing is moved (docs/java-engine.md).
            // The live path as recorded, as requireStatePath gives where it leads.
            Path recordedLive = path(String.valueOf(state.get("live_world_path")));
            for (Path[] e : entries) {
                Path asRecorded = e[0].equals(live) ? recordedLive : e[0];
                if (Files.exists(asRecorded) && !FileOps.isRealDirectory(asRecorded)) {
                    if (!Boolean.TRUE.equals(state.get("swap_through_link"))) {
                        throw new LinkedWorld("the world folder " + asRecorded + " is a link to " + asRecorded.toRealPath()
                                + ", which a restore replaces only when allowed (linkedWorlds \"on\")");
                    }
                    e[0] = asRecorded.toRealPath();
                }
            }
            Path restoredWorld = restored;  // a bundle's (Bukkit's several folders) is one of its folders
            for (Path[] e : entries) {
                if (e[0].equals(live)) {
                    restoredWorld = e[1];
                }
            }
            entries.addAll(throughLinks(journal, state, live, restoredWorld, backupPolicyFile));
        }
        // What links lead to, restored through them (throughLinks): last, and nothing carried over into them.
        int worldEntries = entries.size() - throughLinkCount(state);
        // Every folder is moved before anything is carried over, so a swap cut short while it
        // moves folders can be undone by moving them back (undoCutShortSwap). Swaps journaled
        // before 2026-11 carried each folder over right after moving it.
        boolean movesFirst = !journal.resumed() || MOVES_FIRST.equals(state.get("swap_order"));
        state.put("swap_order", movesFirst ? MOVES_FIRST : "folder_by_folder");
        KeptFiles.Swap kept = keptFiles(state, entries.subList(0, worldEntries));
        if (!journal.resumed()) {
            settle(kept, "world", Collections.<Path>emptyList());
        }
        for (int i = 0; i < entries.size(); i++) {
            Path liveRoot = entries.get(i)[0];
            Path restoredRoot = entries.get(i)[1];
            Path rollbackRoot = entries.get(i)[2];
            if (!journal.begun(i)) {
                if (!Files.exists(restoredRoot)) {
                    throw new IOException("Prepared restored world is missing: " + restoredRoot);
                }
                if (!Files.exists(liveRoot)) {
                    throw new IOException("Live world path is missing before deferred swap: " + liveRoot);
                }
            }
            helperDiagnostic("World swap " + (journal.begun(i) ? "resuming" : "starting") + ": live=" + describe(liveRoot) + "; restored="
                    + describe(restoredRoot) + "; rollback=" + describe(rollbackRoot));
            moveIntoPlace(journal, i, entries, liveRoot, restoredRoot, rollbackRoot);
            helperDiagnostic("World swap moved into place: live=" + describe(liveRoot) + "; rollback=" + describe(rollbackRoot));
            if (!movesFirst && i < worldEntries) {
                addStats(total, worldPreserveStep(journal, i, i, entries, backupPolicyFile, restorePolicyFile, kept));
            }
        }
        if (kept != null && !journal.done(entries.size(), KEEP)) {
            journal.begin(entries.size(), KEEP, entries);
            kept.moveIn();
        }
        for (int i = 0; movesFirst && i < worldEntries; i++) {
            addStats(total, worldPreserveStep(journal, entries.size() + i, i, entries, backupPolicyFile, restorePolicyFile, kept));
        }
        if (kept != null) {
            kept.writeIndex();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("world_preserve", total);
        return out;
    }

    private static final String MOVES_FIRST = "moves_first";
    /** The swap's step that moves what the restore left in the old world into the restored one (KeptFiles). */
    private static final String KEEP = "keep";

    /** The restore's record of the files it left where they are, or null: it wrote everything. */
    private static KeptFiles.Swap keptFiles(Map<String, Object> state, List<Path[]> worldFolders) throws IOException {
        Object record = state.get("kept_files");
        return record == null ? null : new KeptFiles.Swap(Paths.get(String.valueOf(record)), output -> {
            List<KeptFiles.Folder> folders = new ArrayList<>();
            for (Path[] f : worldFolders) {
                folders.add(new KeptFiles.Folder(f[0], f[1], f[2], f[1].equals(output) ? "" : SourceScan.relative(output, f[1]) + "/"));
            }
            return folders;
        });
    }

    /** As above for a game folder's restore (kept_environment_files). */
    private static KeptFiles.Swap keptGameFolderFiles(Map<String, Object> state) throws IOException {
        Object record = state.get("kept_environment_files");
        if (record == null) {
            return null;
        }
        KeptFiles.Folder folder = new KeptFiles.Folder(requireStatePath(state, "live_environment_path"),
                requireStatePath(state, "restored_environment_path"), requireStatePath(state, "rollback_environment_path"), "");
        return new KeptFiles.Swap(Paths.get(String.valueOf(record)), output -> Collections.singletonList(folder));
    }

    /**
     * ... and for the worlds restored with it (worlds, as restoredWorlds gives them). A snapshot of
     * several world folders was restored as a folder of them, which the mods then put beside each other.
     */
    private static KeptFiles.Swap keptWorldFiles(Map<String, Object> state, List<Path[]> worlds) throws IOException {
        Object record = state.get("kept_files");
        if (record == null || worlds.isEmpty()) {
            return null;
        }
        return new KeptFiles.Swap(Paths.get(String.valueOf(record)), output -> {
            List<KeptFiles.Folder> folders = new ArrayList<>();
            boolean several = state.get("restored_world_relpaths") instanceof List && !((List<?>) state.get("restored_world_relpaths")).isEmpty();
            for (Path[] w : worlds) {
                folders.add(new KeptFiles.Folder(w[0], w[2], w[1], several ? w[2].getFileName() + "/" : ""));
            }
            return folders;
        });
    }

    /** Before a swap moves anything: see KeptFiles.Swap.settle. */
    private void settle(KeptFiles.Swap kept, String what, List<Path> whole) throws IOException {
        if (kept != null) {
            int changed = kept.settle(threads, whole);
            helperDiagnostic("Files of the " + what + " kept as they are: " + kept.count()
                    + (changed > 0 ? "; restored after all, as they changed: " + changed : ""));
        }
    }

    /**
     * The folders of the worlds restored together with the game folder: {live, old, restored} of each
     * (none if the game folder alone is restored).
     */
    @SuppressWarnings("unchecked")
    private static List<Path[]> restoredWorlds(Map<String, Object> state) throws IOException {
        List<Path[]> worlds = new ArrayList<>();
        if (Boolean.TRUE.equals(state.get("environment_only_restore"))) {
            return worlds;
        }
        Path liveEnv = requireStatePath(state, "live_environment_path");
        Path restoredEnv = requireStatePath(state, "restored_environment_path");
        Path rollbackEnv = requireStatePath(state, "rollback_environment_path");
        Path liveWorld = requireStatePath(state, "live_world_path");
        Path restoredWorld = state.get("restored_world_path") == null ? null : requireStatePath(state, "restored_world_path");
        worlds.add(new Path[]{liveWorld, requireStatePath(state, "rollback_world_path"), restoredWorld});
        // The other folders the world restore wrote (Bukkit's <level>_nether and the
        // like), as the mod lists them.
        Object others = state.get("restored_world_relpaths");
        if (others instanceof List) {
            for (Object r : (List<Object>) others) {
                Path live = insideRelpath(r) ? liveEnv.resolve((String) r).normalize() : null;
                if (live != null && !live.equals(liveWorld.normalize())) {
                    worlds.add(new Path[]{live, rollbackEnv.resolve((String) r).normalize(), restoredEnv.resolve((String) r).normalize()});
                }
            }
        }
        return worlds;
    }

    /** Whether folder is in the game folder itself, not where a link in it leads: only the links would move. */
    private static boolean inside(Path gameFolder, Path folder) {
        for (Path p = folder; p != null; p = p.getParent()) {
            if (p.equals(gameFolder)) {
                return true;
            }
            if (!FileOps.isRealDirectory(p)) {
                return false;
            }
        }
        return false;
    }

    /** Where a game folder restore is prepared, in it, and others beside a folder (the mods' WORLD_SIDE_SESSIONS). */
    private static final String SIDE_SESSIONS = ".dragonbackup-restore-sessions";

    @SuppressWarnings("unchecked")
    private static int throughLinkCount(Map<String, Object> state) {
        Object raw = state.get("through_links");
        return raw instanceof List ? ((List<Object>) raw).size() : 0;
    }

    /**
     * restoreThroughLinks (the mods' setting; restore_through_links in the state): a link
     * (or junction) that a ">" rule in the shared rule file names and that leads out of the
     * folder restored is restored through, as it was backed up: what it leads to is swapped
     * like the folder itself, and the link stays. Rules in the folder's own rule files never
     * count, as a world or game folder from someone else could name any link in them. The
     * restored part is first moved beside what the link leads to, into a session folder there
     * (a rename on the same drive, a copy across drives), and a link like the live one put in
     * its place in the restored folder, so the swap itself only renames. Recorded in the state
     * (through_links: path, what it leads to, the restored part, its rollback place and the
     * session folder) before anything moves, so a swap run again finds them. Returns the
     * swap's entries for them.
     */
    @SuppressWarnings("unchecked")
    private List<Path[]> throughLinks(SwapJournal journal, Map<String, Object> state, Path live, Path restored, Path sharedRules)
            throws IOException {
        List<Path[]> entries = new ArrayList<>();
        if (!(state.get("through_links") instanceof List)) {
            if (!Boolean.TRUE.equals(state.get("restore_through_links")) || sharedRules == null) {
                return entries;
            }
            java.util.function.Predicate<String> follows = ScanPolicy.followsByFile(live, sharedRules);
            String id = "dragonbackup_through_links_" + System.currentTimeMillis();  // the deletion queue deletes only such names
            List<Object> recorded = new ArrayList<>();
            findThroughLinks(live.toRealPath(), "", restored, follows, id, new ArrayList<Path>(Collections.singletonList(live.toRealPath())),
                    recorded);
            if (recorded.isEmpty()) {
                return entries;
            }
            state.put("through_links", recorded);
            journal.record();
        }
        List<Object> recorded = (List<Object>) state.get("through_links");
        List<String> staged = stringList(state.get("through_links_staged"));
        if (staged == null) {
            staged = new ArrayList<>();
        }
        // Innermost first (they were found outer first): a link named inside a folder restored
        // through is prepared while that folder's restored part is still in the restored copy.
        for (int i = recorded.size() - 1; i >= 0; i--) {
            List<Object> e = (List<Object>) recorded.get(i);
            String rel = String.valueOf(e.get(0));
            if (staged.contains(rel)) {
                continue;
            }
            Path target = Paths.get(String.valueOf(e.get(1)));
            Path stagedPart = Paths.get(String.valueOf(e.get(2)));
            Path part = restored.resolve(rel);
            Files.createDirectories(stagedPart.getParent());
            swapMove(part, stagedPart, true);  // run again, it finishes or redoes a move cut short
            if (Files.exists(part, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                FileOps.deleteWithRetries(part);  // the link made before it was cut short (deletes never follow links)
            }
            Path liveLink = live.resolve(rel);
            if (Files.isSymbolicLink(liveLink)) {
                Files.createSymbolicLink(part, Files.readSymbolicLink(liveLink));
            } else {
                makeJunction(part, target);
            }
            staged.add(rel);
            state.put("through_links_staged", new ArrayList<Object>(staged));
            journal.record();
            helperDiagnostic("Restoring through the link " + rel + ": prepared beside " + describe(target));
        }
        for (Object o : recorded) {
            List<Object> e = (List<Object>) o;
            Path rollback = Paths.get(String.valueOf(e.get(3)));
            Files.createDirectories(rollback.getParent());
            entries.add(new Path[]{Paths.get(String.valueOf(e.get(1))), Paths.get(String.valueOf(e.get(2))), rollback});
        }
        return entries;
    }

    /**
     * The links in dir (the folder restored, or what a link restored through leads to, prefix
     * being its path in the folder restored) that a shared ">" rule names, that lead outside
     * every folder already taken (taken: the folder restored and what those links lead to,
     * so none is swapped twice and no loop is walked) and for which the restored copy holds a
     * folder or file: added to recorded, then the links named inside what each leads to.
     */
    private static void findThroughLinks(Path dir, String prefix, Path restored, java.util.function.Predicate<String> follows, String id,
                                         List<Path> taken, List<Object> recorded) throws IOException {
        for (Path link : links(dir, restored.resolve(prefix))) {
            String rel = prefix + SourceScan.relative(dir, link);
            Path part = restored.resolve(rel);
            Path target;
            try {
                target = link.toRealPath();
            } catch (IOException e) {
                continue;  // leads nowhere
            }
            boolean inside = false;
            for (Path t : taken) {
                inside |= target.startsWith(t) || t.startsWith(target);
            }
            boolean folder = Files.isDirectory(target);
            if (!follows.test(rel) || inside || target.getParent() == null
                    || !(folder ? FileOps.isRealDirectory(part) : Files.isRegularFile(part, java.nio.file.LinkOption.NOFOLLOW_LINKS))) {
                continue;  // not named, inside (or holding) one taken, or the snapshot holds no folder (or file) for it
            }
            taken.add(target);
            Path session = target.getParent().resolve(SIDE_SESSIONS).resolve(id);
            recorded.add(new ArrayList<Object>(Arrays.asList(rel, target.toString(),
                    session.resolve("restored").resolve(target.getFileName().toString()).toString(),
                    session.resolve("replaced").resolve(target.getFileName().toString()).toString(), session.toString())));
            if (folder) {
                findThroughLinks(target, rel + "/", restored, follows, id, taken, recorded);
            }
        }
    }

    /** The links (and junctions) in a folder, not gone through, in the folders a restore of it holds too. */
    private static List<Path> links(Path root, Path restored) throws IOException {
        List<Path> out = new ArrayList<>();
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override
            public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                if (dir.equals(root)) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                if (FileOps.redirects(dir, attrs)) {
                    out.add(dir);
                    return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                }
                // Nothing in a folder the restore does not hold is restored through (the stores, worlds).
                return Files.isDirectory(restored.resolve(SourceScan.relative(root, dir)), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        ? java.nio.file.FileVisitResult.CONTINUE : java.nio.file.FileVisitResult.SKIP_SUBTREE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                if (attrs.isSymbolicLink()) {
                    out.add(file);
                }
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException e) {
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        return out;
    }

    /** A Windows junction (which mklink /J makes without special rights) at link, to target. */
    private static void makeJunction(Path link, Path target) throws IOException {
        try {
            Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = p.getInputStream().read(buffer)) > 0; ) {
                bytes.write(buffer, 0, n);
            }
            String output = new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).trim();
            if (p.waitFor() != 0 || !Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("could not make a junction at " + link + " to " + target + ": " + output);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted making a junction at " + link, e);
        }
    }

    /** What persists of folder i's rollback copy carried over into it, journaled as entry at. */
    private Map<String, Object> worldPreserveStep(SwapJournal journal, int at, int i, List<Path[]> entries, Path backupPolicyFile,
                                                  Path restorePolicyFile, KeptFiles.Swap kept) throws IOException {
        Path liveRoot = entries.get(i)[0];
        Path rollbackRoot = entries.get(i)[2];
        Map<String, Object> stats = preserveStep(journal, at, entries, "preserve", rollbackRoot, liveRoot,
                Preserve.backupPolicy(rollbackRoot, "world", backupPolicyFile, null),
                Preserve.restorePolicy(rollbackRoot, "world", restorePolicyFile),
                Collections.<String>emptyList(), Collections.<String>emptyList(),
                kept == null ? Collections.<String>emptyNavigableSet() : kept.keptIn(i));
        helperDiagnostic("World preserve complete for " + liveRoot.getFileName() + ": " + stats);
        return stats;
    }

    /**
     * Whether a swap cut short (state "swapping") is undone rather than finished: while it
     * moved folders, nothing was carried over yet, so moving them back gives the world (or
     * game folder) as it was, and the restore can simply be run again. Cut short later, while
     * carrying over what persists, it is finished: every folder is in place, and the restored
     * copy was forced to disk before the swap began. Chunk restores are run again (each
     * region file is replaced whole).
     */
    private static boolean undoable(Map<String, Object> state, Object kind) {
        if (!SwapJournal.MOVES.contains(String.valueOf(state.get("swap_step")))) {
            return false;
        }
        if ("prepared".equals(kind)) {
            // Journaled folder by folder (before 2026-11), the folders before this one were carried over already.
            return MOVES_FIRST.equals(state.get("swap_order"))
                    || (state.get("swap_entry") instanceof Number && ((Number) state.get("swap_entry")).intValue() == 0);
        }
        return "prepared_external_swap".equals(kind) || "prepared_environment_swap".equals(kind);
    }

    /** Undoes a swap cut short while it moved folders; returns what to add to the reason (as putBack). */
    private String undoCutShortSwap(Map<String, Object> state, SwapJournal journal) {
        List<Path[]> entries = journal.recordedEntries();
        int i = ((Number) state.get("swap_entry")).intValue();
        String step = String.valueOf(state.get("swap_step"));
        List<String> sides = stringList(state.get("swap_entry_sides"));
        String side = sides == null || i >= sides.size() ? BOTH : sides.get(i);
        try {
            Path live = entries.get(i)[0];
            Path restored = entries.get(i)[1];
            Path rollback = entries.get(i)[2];
            if (step.equals("clear_rollback") && Files.exists(rollback, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                FileOps.deleteWithRetries(rollback);  // left from before this restore
            } else if (step.equals("move_live") && !RESTORED_ONLY.equals(side)) {
                settleMove(live, rollback);
            } else if (step.equals("move_restored") && !LIVE_ONLY.equals(side)) {
                settleMove(restored, live);
            }
        } catch (IOException | RuntimeException e) {
            return "; putting things back failed too (" + e.getMessage() + "): the world as it was is in the rollback folder";
        }
        return putBack(state);
    }

    /**
     * A move cut short, brought to where it can be undone (see swapMove): a copy across drives
     * not yet renamed into place is dropped, its source being whole; one in place has the
     * deletion of its source finished.
     */
    private static void settleMove(Path from, Path to) throws IOException {
        Path partial = to.resolveSibling(to.getFileName() + ".dragonbackup-moving");
        if (Files.exists(partial, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            FileOps.deleteWithRetries(partial);
        }
        if (Files.exists(to, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.exists(from, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            FileOps.deleteWithRetries(from);
        }
    }

    /**
     * After a swap failed before every folder was in place: each folder swapped already goes
     * back to the restored place and its rollback copy back into place, and a live folder
     * moved away but not replaced comes back, so the world (or game folder) is as it was.
     * Returns what to add to the failure's reason.
     */
    @SuppressWarnings("unchecked")
    private String putBack(Map<String, Object> state) {
        Object raw = state.get("swap_entries");
        int failed = state.get("swap_entry") instanceof Number ? ((Number) state.get("swap_entry")).intValue() : 0;
        if (!(raw instanceof List)) {
            return "";
        }
        List<Object> entries = (List<Object>) raw;
        Object rawSides = state.get("swap_entry_sides");
        try {
            if (KEEP.equals(state.get("swap_step"))) {
                List<KeptFiles.Swap> all = new ArrayList<>();
                if (state.get("live_environment_path") != null) {
                    all.add(keptWorldFiles(state, restoredWorlds(state)));
                    all.add(keptGameFolderFiles(state));
                } else {
                    List<Path[]> folders = new ArrayList<>();
                    for (Object e : entries.subList(0, entries.size() - throughLinkCount(state))) {
                        List<Object> p = (List<Object>) e;
                        folders.add(new Path[]{Paths.get(String.valueOf(p.get(0))), Paths.get(String.valueOf(p.get(1))), Paths.get(String.valueOf(p.get(2)))});
                    }
                    all.add(keptFiles(state, folders));
                }
                for (KeptFiles.Swap kept : all) {
                    if (kept != null) {
                        kept.moveBack();
                    }
                }
            }
            for (int i = Math.min(failed, entries.size() - 1); i >= 0; i--) {
                List<Object> e = (List<Object>) entries.get(i);
                Path live = Paths.get(String.valueOf(e.get(0)));
                Path restored = Paths.get(String.valueOf(e.get(1)));
                Path rollback = Paths.get(String.valueOf(e.get(2)));
                String side = rawSides instanceof List && i < ((List<Object>) rawSides).size()
                        ? String.valueOf(((List<Object>) rawSides).get(i)) : BOTH;
                boolean hadLive = !RESTORED_ONLY.equals(side);
                boolean liveThere = Files.exists(live, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                boolean rollbackThere = Files.exists(rollback, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if (!LIVE_ONLY.equals(side) && liveThere && (rollbackThere || !hadLive)
                        && !Files.exists(restored, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    move(live, restored);  // the restored copy, swapped in: back where it was prepared
                    liveThere = false;
                }
                if (hadLive && !liveThere && rollbackThere) {
                    move(rollback, live);
                }
                if (Files.exists(live, java.nio.file.LinkOption.NOFOLLOW_LINKS) != hadLive
                        || Files.exists(rollback, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    return "; it could not all be put back: the world as it was is in " + rollback;
                }
            }
            return EVERYTHING_PUT_BACK;
        } catch (IOException | RuntimeException e) {
            return "; putting things back failed too (" + e.getMessage() + "): the world as it was is in the rollback folder";
        }
    }

    /**
     * One movePreserved of a swap, as two journal steps (step, then step + "_moves"): done
     * before the swap was cut short, it is skipped; cut short in its second half, only that
     * half runs again.
     */
    private static Map<String, Object> preserveStep(SwapJournal journal, int i, List<Path[]> entries, String step, Path source, Path dest,
                                                    ScanPolicy backup, ScanPolicy restore, List<String> keep, List<String> skip)
            throws IOException {
        return preserveStep(journal, i, entries, step, source, dest, backup, restore, keep, skip, Collections.<String>emptyNavigableSet());
    }

    /** kept: what of the folder the swap moved into place already (KeptFiles). */
    private static Map<String, Object> preserveStep(SwapJournal journal, int i, List<Path[]> entries, String step, Path source, Path dest,
                                                    ScanPolicy backup, ScanPolicy restore, List<String> keep, List<String> skip,
                                                    java.util.NavigableSet<String> kept) throws IOException {
        if (journal.done(i, step + "_moves")) {
            return zeroPreserve();
        }
        boolean movesBegun = journal.cutShort(i, step + "_moves");
        if (!movesBegun) {
            journal.begin(i, step, entries);
        }
        return Preserve.movePreserved(source, dest, backup, restore, keep, skip, movesBegun, () -> journal.begin(i, step + "_moves", entries),
                kept);
    }

    /** The journal's first three steps for one folder: the rollback place cleared, live there, restored in place. */
    private static void moveIntoPlace(SwapJournal journal, int i, List<Path[]> entries, Path live, Path restored, Path rollback)
            throws IOException {
        moveIntoPlace(journal, i, entries, live, restored, rollback, BOTH);
    }

    /** side: which of live and restored there are (a game folder's entry may be in one only). */
    private static void moveIntoPlace(SwapJournal journal, int i, List<Path[]> entries, Path live, Path restored, Path rollback,
                                      String side) throws IOException {
        if (!journal.done(i, "clear_rollback")) {
            journal.begin(i, "clear_rollback", entries);
            if (Files.exists(rollback, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                FileOps.deleteWithRetries(rollback);
            }
        }
        if (!journal.done(i, "move_live")) {
            boolean cutShort = journal.cutShort(i, "move_live");
            journal.begin(i, "move_live", entries);
            if (!RESTORED_ONLY.equals(side)) {
                swapMove(live, rollback, cutShort);
            }
        }
        if (!journal.done(i, "move_restored")) {
            boolean cutShort = journal.cutShort(i, "move_restored");
            journal.begin(i, "move_restored", entries);
            if (!LIVE_ONLY.equals(side)) {
                swapMove(restored, live, cutShort);
            }
        }
    }

    /**
     * A chunk restore prepared by the mods ("prepared_chunks"): once the world is closed, the
     * snapshot's chunks are put into the live world's region files, so everything outside the
     * range keeps what was saved up to the shutdown. The original region files are copied to
     * rollback_world_path first.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> applyChunkRestore(Map<String, Object> state, SwapJournal journal) throws IOException {
        // Cut short, it is simply run again: each region file is replaced whole, and the
        // copies of the originals already made are kept (ChunkRestorer.keepCopy).
        journal.steps("preserve");
        journal.begin(0, "preserve", Collections.<Path[]>emptyList());
        Path target = requireStatePath(state, "chunk_restore_target");
        Path store = requireStatePath(state, "store_path");
        Path rollback = requireStatePath(state, "rollback_world_path");
        int version = ((Number) state.get("snapshot_version")).intValue();
        List<Object> from = (List<Object>) state.get("chunks_from");
        List<Object> to = (List<Object>) state.get("chunks_to");
        try (BackupStore s = BackupStore.openReadOnly(store)) {
            Map<String, Object> regions = ChunkRestorer.allRegions(s, Manifests.load(s, version));
            String regionDir = ChunkRestorer.resolveRegionDir(regions, target, String.valueOf(state.get("dimension")));
            ChunkRestorer.Report report = ChunkRestorer.restore(s, version, target, ((Number) from.get(0)).intValue(),
                    ((Number) from.get(1)).intValue(), ((Number) to.get(0)).intValue(), ((Number) to.get(1)).intValue(), regionDir,
                    true, Boolean.TRUE.equals(state.get("force")), false, rollback);
            helperDiagnostic("Chunk restore: " + report.chunksRestored + " restored, " + report.chunksRemoved + " removed, regions "
                    + report.regionsWritten);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("chunks_restored", (long) report.chunksRestored);
            out.put("chunks_removed", (long) report.chunksRemoved);
            out.put("regions_written", new ArrayList<Object>(report.regionsWritten));
            out.put("warnings", new ArrayList<Object>(report.warnings));
            return out;
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> applyEnvironmentSwap(Map<String, Object> state, SwapJournal journal) throws IOException {
        Path liveEnv = requireStatePath(state, "live_environment_path");
        Path restoredEnv = requireStatePath(state, "restored_environment_path");
        Path rollbackEnv = requireStatePath(state, "rollback_environment_path");
        if (!journal.resumed()) {
            if (!Files.exists(restoredEnv)) {
                throw new IOException("Prepared restored game folder is missing: " + restoredEnv);
            }
            if (!Files.exists(liveEnv)) {
                throw new IOException("Live game folder path is missing before deferred swap: " + liveEnv);
            }
        }
        // The current rule files (the mod names them), where they are once the current game
        // folder has become rollbackEnv.
        Path worldRules = currentRuleFile(state, "world_backup_policy_file", "world-backup.txt", liveEnv, rollbackEnv);
        Path worldRestoreRules = currentRuleFile(state, "world_restore_policy_file", "world-restore.txt", liveEnv, rollbackEnv);
        Path envRules = currentRuleFile(state, "environment_backup_policy_file", "gamefolder-backup.txt", liveEnv, rollbackEnv);
        Path envRestoreRules = currentRuleFile(state, "environment_restore_policy_file", "gamefolder-restore.txt", liveEnv,
                rollbackEnv);
        // Worlds restored together with the game folder: their own restore handled them, so
        // the game folder's must not carry the old world's files into them.
        List<Path[]> worlds = restoredWorlds(state);
        KeptFiles.Swap keptOfWorlds = keptWorldFiles(state, worlds);
        KeptFiles.Swap keptOfFolder = keptGameFolderFiles(state);
        if (!journal.resumed()) {
            List<Path> linked = new ArrayList<>();
            for (Path[] w : worlds) {
                if (!inside(liveEnv, w[0])) {
                    linked.add(w[0]);
                }
            }
            settle(keptOfWorlds, "world", linked);
            settle(keptOfFolder, "game folder", Collections.<Path>emptyList());
        }
        List<String> preserveSteps = new ArrayList<>();
        preserveSteps.add(KEEP);
        for (int w = 0; w < worlds.size(); w++) {
            preserveSteps.add("preserve_world_" + w);
            preserveSteps.add("preserve_world_" + w + "_moves");
        }
        preserveSteps.add("preserve_env");
        preserveSteps.add("preserve_env_moves");
        journal.steps(preserveSteps.toArray(new String[0]));
        // What game folder backups left out (world folders the server named, the stores):
        // kept as it is.
        List<String> kept = new ArrayList<>();
        Object rels = state.get("environment_preserve_exclude_relpaths");
        if (rels instanceof List) {
            for (Object r : (List<Object>) rels) {
                if (insideRelpath(r)) {
                    kept.add(SourceScan.relative(liveEnv, liveEnv.resolve((String) r).normalize()));
                }
            }
        }
        // The game folder's entries move one by one, never the folder itself: Windows cannot
        // rename a folder that is a program's working folder or holds an open file (a console
        // or Explorer window on it, this helper's log in the store). An entry the snapshot does
        // not hold and the restore would carry over whole (the stores, worlds the server named)
        // stays where it is.
        List<Path[]> swapped = journal.recordedEntries();
        List<String> sides;
        List<String> inPlace;
        if (swapped != null) {
            sides = stringList(state.get("swap_entry_sides"));  // null: the whole folder, as before 2026-11
            inPlace = sides == null ? Collections.<String>emptyList() : stringList(state.get("swap_kept_in_place"));
        } else {
            swapped = new ArrayList<>();
            sides = new ArrayList<>();
            inPlace = new ArrayList<>();
            List<Path> liveExcludes = new ArrayList<>();
            for (String k : kept) {
                liveExcludes.add(real(liveEnv.resolve(k)));
            }
            java.util.function.Predicate<String> carried = Preserve.replacedOnSwap(liveEnv,
                    Preserve.backupPolicy(liveEnv, "environment", beforeMoves(envRules, liveEnv, rollbackEnv), liveExcludes),
                    Preserve.restorePolicy(liveEnv, "environment", beforeMoves(envRestoreRules, liveEnv, rollbackEnv)), kept,
                    Collections.<String>emptyList());
            // By name, the live entry's and the restored one's: the same name but for its case on a
            // disk where that is the same file (Windows, macOS), or one would be moved over the other.
            boolean byCase = PortableNames.caseSensitive(liveEnv);
            java.util.TreeMap<String, String[]> names = new java.util.TreeMap<>();
            for (int side = 0; side < 2; side++) {
                for (Path child : FileOps.children(side == 0 ? liveEnv : restoredEnv)) {
                    String name = child.getFileName().toString();
                    names.computeIfAbsent(byCase ? name : PortableNames.folded(name), k -> new String[2])[side] = name;
                }
            }
            names.remove(byCase ? SIDE_SESSIONS : PortableNames.folded(SIDE_SESSIONS));  // this restore's own files, whatever the rules say (or an old snapshot holds)
            if (Files.exists(liveEnv.resolve(SIDE_SESSIONS), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                inPlace.add(SIDE_SESSIONS);
            }
            // A launcher's own files for a running game stay as it has them now (removedOnClose).
            List<String> launchers = state.get("removed_on_close") == null ? Collections.<String>emptyList() : stringList(state.get("removed_on_close"));
            for (String name : launchers) {
                String[] sidesOf = names.remove(byCase ? name : PortableNames.folded(name));
                if (sidesOf != null && sidesOf[0] != null) {
                    inPlace.add(sidesOf[0]);
                }
            }
            for (String[] name : names.values()) {
                boolean inLive = name[0] != null;
                boolean inRestored = name[1] != null;
                // The live path under the restored name: both name the live entry (above).
                Path live = liveEnv.resolve(inRestored ? name[1] : name[0]);
                // A link to a folder is carried as the folder would be (saves/ on another drive).
                if (!inRestored && (carried.test(FileOps.isRealDirectory(live) ? name[0] + "/" : name[0])
                        || Files.isDirectory(live) && carried.test(name[0] + "/"))) {
                    inPlace.add(name[0]);
                    continue;
                }
                swapped.add(new Path[]{live, restoredEnv.resolve(inRestored ? name[1] : name[0]), rollbackEnv.resolve(inLive ? name[0] : name[1])});
                sides.add(inLive ? (inRestored ? BOTH : LIVE_ONLY) : RESTORED_ONLY);
            }
            for (Path[] e : throughLinks(journal, state, liveEnv, restoredEnv, beforeMoves(envRules, liveEnv, rollbackEnv))) {
                swapped.add(e);
                sides.add(BOTH);
            }
            if (keptOfFolder != null) {
                keptOfFolder.leave(inPlace, byCase ? name -> name : PortableNames::folded);
            }
            state.put("swap_entry_sides", new ArrayList<Object>(sides));
            state.put("swap_kept_in_place", new ArrayList<Object>(inPlace));
            if (Files.exists(rollbackEnv, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                FileOps.deleteWithRetries(rollbackEnv);
            }
        }
        if (sides != null) {
            Files.createDirectories(rollbackEnv);
        }
        for (int i = 0; i < swapped.size(); i++) {
            Path[] e = swapped.get(i);
            moveIntoPlace(journal, i, swapped, e[0], e[1], e[2], sides == null ? BOTH : sides.get(i));
        }
        int at = sides == null ? 0 : swapped.size();  // where the preserve steps are journaled
        if ((keptOfWorlds != null || keptOfFolder != null) && !journal.done(at, KEEP)) {
            journal.begin(at, KEEP, swapped);
            for (KeptFiles.Swap k : new KeptFiles.Swap[]{keptOfWorlds, keptOfFolder}) {
                if (k != null) {
                    k.moveIn();
                }
            }
        }
        worldRules = afterMoves(worldRules, liveEnv, rollbackEnv);
        worldRestoreRules = afterMoves(worldRestoreRules, liveEnv, rollbackEnv);
        envRules = afterMoves(envRules, liveEnv, rollbackEnv);
        envRestoreRules = afterMoves(envRestoreRules, liveEnv, rollbackEnv);
        Map<String, Object> worldPreserve = zeroPreserve();
        List<String> restoredWorlds = new ArrayList<>();
        for (int w = 0; w < worlds.size(); w++) {
            Path[] e = worlds.get(w);
            restoredWorlds.add(SourceScan.relative(liveEnv.toAbsolutePath().normalize(), e[0].toAbsolutePath().normalize()));
            if (!Files.isDirectory(e[1]) || !Files.isDirectory(e[0])) {
                continue;
            }
            addStats(worldPreserve, preserveStep(journal, at, swapped, "preserve_world_" + w, e[1], e[0],
                    Preserve.backupPolicy(e[1], "world", worldRules, null), Preserve.restorePolicy(e[1], "world", worldRestoreRules),
                    Collections.<String>emptyList(), Collections.<String>emptyList(),
                    keptOfWorlds == null ? Collections.<String>emptyNavigableSet() : keptOfWorlds.keptIn(w)));
        }
        List<Path> envExcludes = new ArrayList<>();
        for (String k : kept) {
            envExcludes.add(real(rollbackEnv.resolve(k)));
        }
        // What stayed in place is neither carried over nor removed.
        List<String> untouched = new ArrayList<>(restoredWorlds);
        untouched.addAll(inPlace);
        Map<String, Object> envPreserve = preserveStep(journal, at, swapped, "preserve_env", rollbackEnv, liveEnv,
                Preserve.backupPolicy(rollbackEnv, "environment", envRules, envExcludes),
                Preserve.restorePolicy(rollbackEnv, "environment", envRestoreRules), kept, untouched,
                keptOfFolder == null ? Collections.<String>emptyNavigableSet() : keptOfFolder.keptIn(0));
        for (KeptFiles.Swap k : new KeptFiles.Swap[]{keptOfWorlds, keptOfFolder}) {
            if (k != null) {
                k.writeIndex();
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("world_preserve", worldPreserve);
        out.put("environment_preserve", envPreserve);
        return out;
    }

    /** The lock a restore helper holds while it swaps (the mods wait for it before opening a world). */
    static Path helperLock(Path stateFile) {
        return stateFile.resolveSibling(stateFile.getFileName() + ".lock");
    }

    int completeRestoreSwap(Main.ArgsView a) {
        Path stateFile = path(require(a, "--state-file"));
        Path lockFile = helperLock(stateFile);
        // Held until this process ends (the system releases it if the helper dies): a server
        // started again at once by a script waits for it before opening its world.
        try (FileChannel lock = FileChannel.open(lockFile, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            if (lock.tryLock() == null) {
                err.println("Error: another restore helper is running for " + stateFile);
                return 1;
            }
            FileChannel[] game = new FileChannel[1];
            int code;
            try {
                code = completeRestoreSwapLocked(a, stateFile, game);
            } finally {
                if (game[0] != null) {
                    game[0].close();
                }
            }
            try {
                Files.deleteIfExists(lockFile);
            } catch (IOException ignored) {
                // Windows: deleted by the next one
            }
            return code;
        } catch (IOException e) {
            err.println("Error: could not lock " + lockFile + ": " + e.getMessage());
            return 1;
        }
    }

    /** Whether a restore's state leaves a helper something to do. */
    private static boolean waitsForSwap(Map<String, Object> state) {
        String status = String.valueOf(state.get("status"));
        return status.startsWith("prepared") || status.startsWith("swapp");  // swapping: cut short; swapped: said below
    }

    private int completeRestoreSwapLocked(Main.ArgsView a, Path stateFile, FileChannel[] game) {
        Long waitPid = a.one("--wait-pid") != null ? Long.parseLong(a.one("--wait-pid")) : null;
        try {
            Map<String, Object> state = FileOps.readJsonObject(stateFile);
            for (String key : new String[]{"store_path", "environment_store_path"}) {
                Object v = state.get(key);
                if (v instanceof String && !((String) v).isEmpty()) {
                    Log.setup(real(Paths.get((String) v)), "world-restore-helper");
                    break;
                }
            }
            helperDiagnostic("Helper starting for state " + stateFile + " with status=" + state.get("status") + " wait_pid=" + waitPid);
            boolean told = false;
            if (waitPid != null) {
                helperDiagnostic("Waiting for process exit: pid=" + waitPid);
                Set<String> whileRunning = gameFolderEntries(state);
                told = waitForGameExit(waitPid, path(a.one("--wait-lock")), a.flag("--or-when-told"), game);
                helperDiagnostic((told ? "The server is done with its files and waits for the swap: pid=" : "Observed process exit: pid=") + waitPid);
                // A game started meanwhile may have cancelled the restore (BackupProcess.giveUpOnHelper).
                state = Files.exists(stateFile) ? FileOps.readJsonObject(stateFile) : Collections.<String, Object>emptyMap();
                if (!waitsForSwap(state)) {
                    helperDiagnostic("Nothing to do: the restore is no longer prepared (" + state.get("status") + ")");
                    return 0;
                }
                if (!told && String.valueOf(state.get("status")).startsWith("prepared")) {
                    List<String> removed = removedOnClose(state, whileRunning);
                    if (!removed.isEmpty()) {
                        state.put("removed_on_close", new ArrayList<Object>(removed));
                        writeState(stateFile, state);  // also for a start that has to do the swap instead
                        helperDiagnostic("Removed as the game closed, so not put back by the restore: " + String.join(", ", removed));
                    }
                }
            }
            Object status = state.get("status");
            if ("swapped".equals(status) || "swapped_preserve_failed".equals(status)) {
                // Already completed (for example in-game, before a shutdown hook ran this again).
                helperDiagnostic("Nothing to do: restore state is already " + status);
                if (!quiet) {
                    out.println("The restore swap was already completed.");
                }
                return 0;
            }
            if (a.flag("--defer-if-busy") && testBusy(stateFile)) {
                throw new IOException("The process cannot access the file because it is being used by another process (test)");
            }
            SwapJournal journal = new SwapJournal(stateFile, state);
            Object kind = journal.resumed() ? state.get("swap_of") : status;
            if (journal.resumed() && undoable(state, kind)) {
                helperDiagnostic("Undoing a swap cut short at " + state.get("swap_step") + " of folder " + state.get("swap_entry"));
                String putBack = undoCutShortSwap(state, journal);
                if (!EVERYTHING_PUT_BACK.equals(putBack)) {
                    // Still "swapping", journal and all, so it is tried again (each step looks
                    // before it moves): by the mods' helper once the game has closed, on Windows
                    // where the game's own files cannot be moved, or at the next start.
                    state.put("swap_undo_failure", putBack.replaceFirst("^; ", ""));
                    writeState(stateFile, state);
                    helperDiagnostic("Undo not finished" + putBack);
                    if (!quiet) {
                        out.println("The restore swap was cut short while it moved folders" + putBack + "; it is tried again.");
                    }
                    return 1;
                }
                state.remove("swap_undo_failure");
                state.put("status", "swap_failed");
                state.put("swap_failed_at", Orphans.now());
                state.put("swap_interrupted", Boolean.TRUE);  // the mods ask for the restore to be run again
                state.put("swap_failure_reason", "it was cut short while it moved folders (the game or the computer stopped)" + putBack);
                writeState(stateFile, state);
                helperDiagnostic("Swap undone" + putBack);
                if (!quiet) {
                    out.println("The restore swap was cut short while it moved folders" + putBack + ".");
                }
                return EVERYTHING_PUT_BACK.equals(putBack) ? 0 : 1;
            }
            if (journal.resumed()) {
                helperDiagnostic("Resuming a swap cut short at " + state.get("swap_step") + " of folder " + state.get("swap_entry"));
            }
            Map<String, Object> preserveStats;
            if ("prepared".equals(kind)) {
                Path liveWorld = requireStatePath(state, "live_world_path");
                if (!journal.resumed()) {
                    helperDiagnostic("Waiting for session lock release: " + describe(liveWorld));
                    waitForWorldUnlock(liveWorld, 120);
                    helperDiagnostic("Session lock released: " + describe(liveWorld));
                }
                preserveStats = applyWorldSwap(state, journal);
            } else if ("prepared_chunks".equals(kind)) {
                Path liveWorld = requireStatePath(state, "live_world_path");
                if (!journal.resumed()) {
                    helperDiagnostic("Waiting for session lock release: " + describe(liveWorld));
                    waitForWorldUnlock(liveWorld, 120);
                }
                preserveStats = applyChunkRestore(state, journal);
            } else if ("prepared_external_swap".equals(kind) || "prepared_environment_swap".equals(kind)) {
                if (told && !journal.resumed()) {
                    waitForWorldUnlock(requireStatePath(state, "live_world_path"), 120);
                }
                preserveStats = applyEnvironmentSwap(state, journal);
            } else {
                throw new IOException("Restore state is not ready for external completion: " + status);
            }
            if (journal.resumed()) {
                state.put("swap_resumed_at", Orphans.now());  // the mods tell the operators
            }
            state.put("status", "swapped");
            state.put("swapped_at", Orphans.now());
            state.put("preserve_stats", preserveStats);
            writeState(stateFile, state);
            helperDiagnostic("Helper completed swap with preserve_stats=" + preserveStats);
            if (a.flag("--json")) {
                Map<String, Object> j = new LinkedHashMap<>();
                j.put("status", "swapped");
                j.put("preserve_stats", preserveStats);
                out.println(Json.write(j, true));
            } else if (!quiet) {
                out.println("prepared".equals(status) ? "Completed deferred world restore swap."
                        : "prepared_chunks".equals(status) ? "Completed deferred chunk restore." : "Completed deferred game folder restore swap.");
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            if (!(e instanceof LinkedWorld) && a.flag("--defer-if-busy") && deferred(stateFile)) {
                helperDiagnostic("Swap deferred (nothing moved): " + e.getMessage());
                if (!quiet) {
                    out.println("The world is still in use (" + e.getMessage() + "): nothing was moved, and the restore is still prepared.");
                }
                return 3;
            }
            try {
                Map<String, Object> state = FileOps.readJsonObject(stateFile);
                Object status = state.get("status");
                boolean moving = "swapping".equals(status) && !String.valueOf(state.get("swap_step")).startsWith("preserve");
                if (String.valueOf(status).startsWith("prepared") || moving
                        || "swapping".equals(status) && "prepared_chunks".equals(state.get("swap_of"))) {
                    String putBack = moving ? putBack(state) : "";
                    state.put("status", "swap_failed");
                    state.put("swap_failed_at", Orphans.now());
                    state.put("swap_failure_reason", String.valueOf(e.getMessage()) + putBack);
                } else {
                    state.put("status", "swapped_preserve_failed");
                    state.put("swapped_at", Orphans.now());
                    state.put("ignored_preserve_error", String.valueOf(e.getMessage()));
                }
                writeState(stateFile, state);
            } catch (IOException | RuntimeException ignored) {
                // nothing more to record
            }
            helperDiagnostic("Helper failed: " + e.getMessage());
            err.println("Error: " + e.getMessage());
            return 1;
        }
    }

    /**
     * --defer-if-busy, on Windows: a world swap that failed before its preserve steps (Windows
     * refuses to move a folder something holds a file in: NeoForge and Forge 1.16+ watch the
     * world's serverconfig/ until after the server-stopped event) is put back and the restore
     * left prepared, so the mod can swap it once the game lets go. True if it was.
     */
    private boolean deferred(Path stateFile) {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win") && !testBusy(stateFile)) {
            return false;
        }
        try {
            Map<String, Object> state = FileOps.readJsonObject(stateFile);
            Object status = state.get("status");
            if ("swapping".equals(status)) {
                if (!"prepared".equals(state.get("swap_of")) || String.valueOf(state.get("swap_step")).startsWith("preserve")
                        || !putBack(state).equals(EVERYTHING_PUT_BACK)) {
                    return false;
                }
                state.put("status", "prepared");
                for (String key : new String[]{"swap_of", "swap_started_at", "swap_entries", "swap_entry", "swap_step", "swap_order"}) {
                    state.remove(key);
                }
                writeState(stateFile, state);
                return true;
            }
            return "prepared".equals(status);  // stopped before the first move (waiting for the session lock)
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Tests only: while a file named like the state file plus ".test-busy" exists, an in-game
     * swap (--defer-if-busy) finds the world in use as Windows does, on any system; the swap
     * after the game exits (no --defer-if-busy) is not affected.
     */
    private static boolean testBusy(Path stateFile) {
        return Files.exists(stateFile.resolveSibling(stateFile.getFileName() + ".test-busy"));
    }

    int estimateSize(Main.ArgsView a) {
        Path source = real(path(require(a, "--source-path")));
        String kind = require(a, "--snapshot-kind");
        List<Path> excludes = new ArrayList<>();
        for (String e : a.all("--exclude-path")) {
            excludes.add(path(e));
        }
        ScanPolicy policy = ScanPolicy.build(source, kind.equals("world") ? ScanPolicy.DEFAULT_WORLD_PATTERNS : ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS,
                path(a.one("--store-path")), null, null, path(a.one("--policy-file")), excludes);
        out.println(sourceSize(source, policy));
        return 0;
    }

    // ------------------------------------------------------------------------------
    // prune / advance-tempcopy-queue
    // ------------------------------------------------------------------------------

    int prune(Main.ArgsView a, Path storePath) throws IOException {
        List<String> pos = a.positional();
        if (pos.size() < 2 || !pos.get(0).equals("orphaned") || !(pos.get(1).equals("tempcopies") || pos.get(1).equals("all"))) {
            throw new Main.UsageException("usage: prune orphaned tempcopies|all [--temp-base DIR]");
        }
        Path tempBase = path(a.one("--temp-base") != null ? a.one("--temp-base") : ".temp-copies");
        Path manifest = Orphans.manifestPath(null, storePath);
        Orphans.sweep(manifest, tempBase, Collections.singletonList(storePath), new HashSet<>());
        Set<String> categories = new HashSet<>();
        categories.add(Orphans.TEMPCOPY);
        if (pos.get(1).equals("all")) {
            categories.add(Orphans.SNAPSHOT_TEMP);
            categories.add(Orphans.PRE_RESTORE);
            categories.add(Orphans.MOVED_STORE);
        }
        long[] r = Orphans.prune(manifest, categories);
        if (!quiet) {
            out.println("Pruned orphaned artifacts: removed " + r[0] + ", failed " + r[1] + ", reclaimed about " + FileOps.formatBytes(r[2]));
            out.println("Orphan manifest: " + manifest);
        }
        return r[1] == 0 ? 0 : 1;
    }

    int advanceTempcopyQueue(Main.ArgsView a, Path storePath) {
        try {
            Path tempBase = path(a.one("--temp-base") != null ? a.one("--temp-base") : ".temp-copies");
            Map<String, Object> summary = Orphans.advanceQueue(tempBase, Orphans.manifestPath(null, storePath));
            if (a.flag("--json")) {
                out.println(Json.write(summary, true));
            } else if (!quiet) {
                out.println("Advanced temp copy queue: deleted " + summary.get("deleted_world") + " world / " + summary.get("deleted_environment")
                        + " game folder / " + summary.get("deleted_pre_restore") + " pre-restore / " + summary.get("deleted_moved_store")
                        + " moved store; queued " + summary.get("queued_world") + " world / " + summary.get("queued_environment")
                        + " game folder / " + summary.get("queued_pre_restore") + " pre-restore / " + summary.get("queued_moved_store")
                        + " moved store.");
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("Error: " + e.getMessage());
            return 1;
        }
    }
}
