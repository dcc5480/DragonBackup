package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.snapshot.SnapshotCreator;
import io.github.dcc5480.dragonbackup.core.snapshot.Validator;
import io.github.dcc5480.dragonbackup.core.snapshot.Verifier;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.util.Json;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * {@code import SOURCE...}: turns existing world copies (directories, archives, or URLs of
 * archives), oldest first, into snapshots of one store. Each snapshot is validated against
 * its source before the next one starts, and the import stops at the first failure.
 * Sources given as files or directories are only read; downloads and extracted copies are
 * deleted once their snapshot is validated. Rerunning the same command resumes.
 */
final class ImportCommand {
    private static final DateTimeFormatter SHOWN_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);

    private final PrintStream out;
    private final PrintStream err;
    private final boolean quiet;
    private final int threads;
    private final List<String> warnings = new ArrayList<>();
    /** The environment store (opened with the first environment), its path and name. */
    private BackupStore envStore;
    private Path envStorePath;
    private String envName;

    ImportCommand(PrintStream out, PrintStream err, boolean quiet, int threads) {
        this.out = out;
        this.err = err;
        this.quiet = quiet;
        this.threads = threads;
    }

    /** One source as given and what the store already holds for it. */
    private static final class Source {
        final String text;
        final String key;
        String label;
        Integer version;
        boolean validated;
        /** LastPlayed, then the newest chunk and file times (read only to break ties). */
        long sortTime;
        long[] contentTimes;
        /** For a source saved at the same time as the one before it: what decided their order. */
        String tieBreak;

        Source(String text) {
            this.text = text;
            this.key = ImportSources.isUrl(text) ? text : Paths.get(text).toAbsolutePath().normalize().toString();
        }

        /** Directories and .zip files can be read in place, so they can be ordered by save time. */
        boolean readableInPlace() {
            return !isUrl() && (Files.isDirectory(Paths.get(key)) || ".zip".equals(ImportSources.archiveSuffix(Paths.get(key).getFileName().toString())));
        }

        boolean isUrl() {
            return ImportSources.isUrl(text);
        }
    }

    /** A validation or comparison failure: the import stops with exit code 1. */
    static final class Failed extends IOException {
        private static final long serialVersionUID = 1L;

        Failed(String message) {
            super(message);
        }
    }

    int run(Main.ArgsView a, Path storePath) throws IOException {
        List<String> texts = new ArrayList<>(a.positional());
        for (String file : a.all("--sources-file")) {
            for (String line : Files.readAllLines(Paths.get(file), StandardCharsets.UTF_8)) {
                String s = line.trim();
                if (!s.isEmpty() && !s.startsWith("#")) {
                    texts.add(s);
                }
            }
        }
        if (texts.isEmpty()) {
            throw new Main.UsageException("import needs sources (files, directories or URLs) or --sources-file");
        }
        List<Source> sources = new ArrayList<>();
        for (String t : texts) {
            Source s = new Source(t);
            if (!s.isUrl() && !Files.exists(Paths.get(s.key))) {
                throw new Main.UsageException("source not found: " + t);
            }
            sources.add(s);
        }
        List<String> labels = ImportSources.labels(texts);
        for (int i = 0; i < sources.size(); i++) {
            sources.get(i).label = labels.get(i);
        }
        String worldPath = a.one("--world");
        String sort = a.one("--sort") == null ? "auto" : a.one("--sort");
        boolean allReadable = true;
        for (Source s : sources) {
            allReadable &= s.readableInPlace();
        }
        if (sort.equals("auto")) {
            sort = allReadable ? "saved" : "given";
        } else if (sort.equals("last-played")) {
            sort = "saved";
        }
        if (sort.equals("saved")) {
            if (!allReadable) {
                throw new Main.UsageException("--sort saved reads directories and .zip files in place;"
                        + " list other sources (URLs, other archives) oldest first with --sort given");
            }
            orderBySaveTime(sources, worldPath);
        } else if (!sort.equals("given")) {
            throw new Main.UsageException("--sort must be auto, saved (alias last-played) or given");
        }
        boolean restoreCheck = a.flag("--restore-check");
        Path report = a.one("--report") == null ? null : Paths.get(a.one("--report")).toAbsolutePath();

        Files.createDirectories(storePath);
        Path store = storePath.toRealPath();
        Path temp = a.one("--temp-base") != null ? Paths.get(a.one("--temp-base")).toAbsolutePath().normalize()
                : store.resolveSibling("." + store.getFileName() + "-import");
        Log.setup(store, "import");
        Map<String, Object> logArgs = new LinkedHashMap<>();
        logArgs.put("store", store);
        logArgs.put("sources", sources.size());
        logArgs.put("restore_check", restoreCheck);
        Log.commandStart("import", logArgs);

        long began = System.nanoTime();
        long worldBytesTotal = 0;
        int imported = 0;
        ExecutorService downloader = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "dragonbackup-download");
            t.setDaemon(true);
            return t;
        });
        Map<Integer, Future<Path>> downloads = new HashMap<>();
        try (BackupStore backupStore = BackupStore.open(store)) {
            String worldName = a.one("--world-name");
            Long previousSavedAt = null;
            int done = 0;
            for (int v : backupStore.snapshotVersions()) {
                Map<String, Object> m = Manifests.loadMain(backupStore, v);
                Object meta = m.get("metadata");
                Object key = meta instanceof Map ? ((Map<?, ?>) meta).get("import_source") : null;
                if (worldName == null && m.get("world_name") instanceof String) {
                    worldName = (String) m.get("world_name");
                }
                for (Source s : sources) {
                    if (s.key.equals(key)) {
                        s.version = v;
                        s.validated = Boolean.TRUE.equals(((Map<?, ?>) meta).get("import_validated"));
                        Object saved = ((Map<?, ?>) meta).get("source_saved_at");
                        previousSavedAt = saved instanceof Number ? ((Number) saved).longValue() : previousSavedAt;
                    }
                }
            }
            for (Source s : sources) {
                if (s.validated) {
                    done++;
                }
            }
            say(String.format("Importing %d sources into %s, %s%s", sources.size(), store,
                    sort.equals("saved") ? "ordered by save time" : "in the order given",
                    done > 0 ? " (" + done + " already imported)" : ""));
            for (int i = 0; i < sources.size(); i++) {
                Source s = sources.get(i);
                if (s.validated) {
                    continue;
                }
                prefetch(downloader, downloads, sources, i, temp);
                long t0 = System.nanoTime();
                Path fetched = s.isUrl() ? waitFor(downloads.remove(i)) : Paths.get(s.key);
                double fetchSeconds = seconds(t0);
                Path extracted = null;
                Path root = fetched;
                try {
                    if (ImportSources.isArchive(fetched)) {
                        extracted = temp.resolve("extracted");
                        ImportSources.deleteTree(extracted);
                        ImportSources.extract(fetched, extracted);
                        root = extracted;
                    }
                    double extractSeconds = seconds(t0) - fetchSeconds;
                    Path world = ImportSources.findWorld(root, worldPath);
                    if (worldName == null) {
                        worldName = world.getFileName().toString();
                    }
                    ScanPolicy policy = ScanPolicy.build(world, ScanPolicy.DEFAULT_WORLD_PATTERNS, store,
                            a.all("--exclude"), a.all("--include"),
                            a.one("--policy-file") == null ? null : Paths.get(a.one("--policy-file")), null);
                    List<String> ignored = ImportSources.ignored(world, policy.compile(world));
                    long savedAt = ImportSources.savedAt(world);
                    String prefix = String.format("[%" + String.valueOf(sources.size()).length() + "d/%d] %s", i + 1, sources.size(), s.label);
                    if (!ignored.isEmpty()) {
                        warn(prefix + ": " + ignored.size() + " path(s) left out by the ignore rules: " + preview(ignored), ignored);
                    }
                    if (previousSavedAt != null && savedAt < previousSavedAt) {
                        warn(prefix + ": saved " + SHOWN_TIME.format(Instant.ofEpochMilli(savedAt))
                                + ", before the previous source (" + SHOWN_TIME.format(Instant.ofEpochMilli(previousSavedAt))
                                + "); are the sources oldest first?", null);
                    }
                    long worldBytes = size(world);

                    Env env = null;
                    String envOption = a.one("--environment");
                    if (envOption != null) {
                        Path envDir = world.resolve(envOption).normalize();
                        if (Files.isDirectory(envDir) && !envDir.equals(world) && !envDir.startsWith(world)) {
                            env = environment(a, s, prefix, world, envDir, store, temp, savedAt, restoreCheck);
                        } else {
                            warn(prefix + ": no environment folder " + envOption + " from the world (" + envDir
                                    + "); imported without an environment", null);
                        }
                    }

                    double backupSeconds = 0;
                    boolean unchanged = false;
                    long t1 = System.nanoTime();
                    if (s.version == null) {
                        SnapshotCreator.Options opt = new SnapshotCreator.Options();
                        opt.name = s.label;
                        opt.worldName = worldName;
                        opt.policy = policy;
                        opt.minecraftInfoPath = world;
                        opt.threads = threads;
                        opt.createdAt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(savedAt), ZoneOffset.UTC);
                        opt.log = Log::info;
                        Map<String, Object> meta = new LinkedHashMap<>();
                        meta.put("import_source", s.key);
                        meta.put("source_saved_at", savedAt);
                        meta.put("imported_at", ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                        meta.put("policy_patterns", new ArrayList<Object>(policy.patterns));
                        if (env != null) {
                            // No linked_environment_root: a restore must not write into the source.
                            meta.put("linked_environment_snapshot_version", (long) env.version);
                            meta.put("linked_environment_store", envStorePath.toString());
                            meta.put("linked_environment_name", envName);
                        }
                        opt.metadata = meta;
                        SnapshotCreator creator = new SnapshotCreator(backupStore, opt);
                        s.version = creator.create(world);
                        backupSeconds = seconds(t1);
                        unchanged = creator.unchanged;
                        if (s.tieBreak != null && !unchanged) {
                            String tie = prefix + ": saved at the same time as the previous source (same LastPlayed) but different;"
                                    + " ordered by " + s.tieBreak;
                            if (s.tieBreak.equals("the order given")) {
                                warn(tie + ", since nothing inside tells which is newer", null);
                            } else {
                                Log.info(tie);
                            }
                        }
                        for (String warning : creator.warnings) {  // already in the log
                            warnings.add(prefix + ": " + warning);
                            err.println("Warning: " + prefix + ": " + warning);
                        }
                    } else {
                        Log.info(prefix + ": snapshot " + s.version + " exists but was not validated; validating it");
                    }
                    Map<String, Object> manifest = Manifests.loadMain(backupStore, s.version);
                    Map<?, ?> stats = manifest.get("stats") instanceof Map ? (Map<?, ?>) manifest.get("stats") : Collections.emptyMap();
                    long added = 0;
                    for (String k : new String[]{"added_chunks_size", "updated_chunks_size", "diff_chunks_size",
                            "added_files_size", "updated_files_size", "diff_files_size", "manifest_size"}) {
                        added += stats.get(k) instanceof Number ? ((Number) stats.get(k)).longValue() : 0;
                    }

                    long t2 = System.nanoTime();
                    Validator.Result r = new Validator(backupStore, threads, false).validate(s.version, world, 20);
                    double validateSeconds = seconds(t2);
                    if (!r.valid.get()) {
                        List<String> errors = new ArrayList<>(r.regionErrors);
                        errors.addAll(r.chunkErrors);
                        errors.addAll(r.fileErrors);
                        throw failure(prefix, "snapshot " + s.version + " does not match its source", errors, fetched, s);
                    }
                    double restoreSeconds = 0;
                    if (restoreCheck) {
                        long t3 = System.nanoTime();
                        List<String> problems = ImportSources.restoreCheck(backupStore, threads, s.version,
                                restoreChecked(backupStore, s.version - 1), world, policy, true, 20);
                        restoreSeconds = seconds(t3);
                        if (!problems.isEmpty()) {
                            throw failure(prefix, "snapshot " + s.version + " does not restore exactly", problems, fetched, s);
                        }
                    }
                    Map<String, Object> mark = new LinkedHashMap<>();
                    mark.put("import_validated", Boolean.TRUE);
                    if (restoreCheck) {
                        mark.put("import_restore_checked", Boolean.TRUE);
                    }
                    Main.updateMetadata(backupStore, s.version, mark);
                    if (env != null) {
                        Main.updateMetadata(envStore, env.version, Collections.singletonMap("linked_world_snapshot_version", (Object) (long) s.version));
                    }
                    s.validated = true;
                    previousSavedAt = savedAt;
                    imported++;
                    worldBytesTotal += worldBytes;

                    String version = manifest.get("minecraft_version") instanceof String ? (String) manifest.get("minecraft_version")
                            : ImportSources.forgeVersion(world) != null ? ImportSources.forgeVersion(world) : "pre-1.9";
                    say(String.format("%s  saved %s  %s  %s%s%s  backup %.1f s  %s  validate %.1f s%s  OK", prefix,
                            SHOWN_TIME.format(Instant.ofEpochMilli(savedAt)), version,
                            Main.human(worldBytes), s.isUrl() ? String.format("  download %.1f s", fetchSeconds) : "",
                            extracted != null ? String.format("  extract %.1f s", extractSeconds) : "",
                            backupSeconds, unchanged ? "unchanged" : "+" + Main.human(added), validateSeconds,
                            restoreCheck ? String.format("  restore check %.1f s", restoreSeconds) : "")
                            + (env == null ? "" : String.format("  environment %s", env.unchanged ? "unchanged" : "+" + Main.human(env.added))));
                    if (report != null) {
                        Map<String, Object> rec = new LinkedHashMap<>();
                        rec.put("index", (long) i);
                        rec.put("source", s.text);
                        rec.put("snapshot", (long) s.version);
                        rec.put("saved_at", savedAt);
                        rec.put("minecraft_version", manifest.get("minecraft_version"));
                        rec.put("world_bytes", worldBytes);
                        rec.put("added_bytes", added);
                        rec.put("unchanged", unchanged);
                        rec.put("download_s", s.isUrl() ? round(fetchSeconds) : null);
                        rec.put("extract_s", round(extractSeconds));
                        rec.put("backup_s", round(backupSeconds));
                        rec.put("validate_s", round(validateSeconds));
                        rec.put("restore_check_s", restoreCheck ? round(restoreSeconds) : null);
                        rec.put("ignored", new ArrayList<Object>(ignored));
                        if (env != null) {
                            Map<String, Object> e = new LinkedHashMap<>();
                            e.put("snapshot", (long) env.version);
                            e.put("added_bytes", env.added);
                            e.put("unchanged", env.unchanged);
                            e.put("backup_s", round(env.backupSeconds));
                            e.put("validate_s", round(env.validateSeconds));
                            e.put("restore_check_s", restoreCheck ? round(env.restoreSeconds) : null);
                            e.put("ignored", new ArrayList<Object>(env.ignored));
                            rec.put("environment", e);
                        }
                        rec.put("stats", stats);
                        try (Writer w = Files.newBufferedWriter(report, StandardCharsets.UTF_8,
                                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                            w.write(Json.write(rec, false) + "\n");
                        }
                    }
                } finally {
                    if (extracted != null) {
                        ImportSources.deleteTree(extracted);
                    }
                }
                if (s.isUrl() && s.validated) {
                    ImportSources.deleteTree(fetched.getParent());
                }
            }

            long t4 = System.nanoTime();
            List<String> problems = verifyAll(backupStore, "snapshot ");
            if (envStore != null) {
                problems.addAll(verifyAll(envStore, "environment snapshot "));
            }
            if (!problems.isEmpty()) {
                throw failure("verify all --deep", "the store does not verify", problems, null, null);
            }
            say(String.format("verify all --deep: OK (%.1f s)", seconds(t4)));
            long storeBytes = size(store);
            say(String.format("Done: %d snapshot(s) imported (%s of worlds), store now %s, %.0f s%s", imported,
                    Main.human(worldBytesTotal), Main.human(storeBytes), seconds(began),
                    warnings.isEmpty() ? "" : "; " + warnings.size() + " warning(s), listed in " + Log.file()));
            Map<String, Object> end = new LinkedHashMap<>();
            end.put("imported", imported);
            end.put("warnings", warnings.size());
            Log.commandEnd("import", true, end);
            ImportSources.deleteTree(temp);
            return 0;
        } catch (Failed e) {
            Log.commandEnd("import", false, Collections.singletonMap("error", e.getMessage()));
            err.println("Error: " + e.getMessage());
            return 1;
        } finally {
            downloader.shutdownNow();
            if (envStore != null) {
                envStore.close();
                envStore = null;
            }
        }
    }

    private List<String> verifyAll(BackupStore store, String what) throws IOException {
        List<String> problems = new ArrayList<>();
        Verifier verifier = new Verifier(store, threads);
        try {
            for (int v : store.snapshotVersions()) {
                Verifier.Result r = verifier.verify(v, true);
                if (!r.valid()) {
                    for (Object m : r.missing) {
                        problems.add(what + v + " missing: " + m);
                    }
                    for (Object m : r.mismatches) {
                        problems.add(what + v + " damaged: " + m);
                    }
                }
            }
        } finally {
            verifier.close();
        }
        return problems;
    }

    /** One source's environment snapshot. */
    private static final class Env {
        int version;
        long added;
        boolean unchanged;
        double backupSeconds;
        double validateSeconds;
        double restoreSeconds;
        List<String> ignored = new ArrayList<>();
    }

    /**
     * The environment snapshot for a source (found again when resuming, else created),
     * validated against envDir and, with --restore-check, restored in memory and compared.
     */
    private Env environment(Main.ArgsView a, Source s, String prefix, Path world, Path envDir, Path store, Path temp,
                            long savedAt, boolean restoreCheck) throws IOException {
        if (envStore == null) {
            envName = a.one("--environment-name") != null ? a.one("--environment-name") : envDir.getFileName().toString();
            envStorePath = a.one("--environment-store") != null
                    ? Paths.get(a.one("--environment-store")).toAbsolutePath().normalize()
                    : store.getParent().resolve("_environments").resolve(Main.sanitizeStoreName(envName));
            if (envStorePath.equals(store)) {
                throw new Main.UsageException("the environment store must be separate from the world store");
            }
            envStore = BackupStore.open(envStorePath);
        }
        ScanPolicy policy = ScanPolicy.build(envDir, ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS, envStorePath,
                a.all("--environment-exclude"), a.all("--environment-include"),
                a.one("--environment-policy-file") == null ? null : Paths.get(a.one("--environment-policy-file")),
                java.util.Arrays.asList(world, store, temp));
        Env env = new Env();
        for (String p : ImportSources.ignored(envDir, policy.compile(envDir))) {
            Path ignoredPath = envDir.resolve(p).normalize();
            if (!ignoredPath.equals(world) && !ignoredPath.equals(store) && !ignoredPath.equals(temp)) {
                env.ignored.add(p);
            }
        }
        if (!env.ignored.isEmpty()) {
            warn(prefix + ": environment: " + env.ignored.size() + " path(s) left out by the ignore rules: " + preview(env.ignored), env.ignored);
        }
        Integer version = null;
        for (int v : envStore.snapshotVersions()) {
            Object meta = Manifests.loadMain(envStore, v).get("metadata");
            if (meta instanceof Map && s.key.equals(((Map<?, ?>) meta).get("import_source"))) {
                version = v;
            }
        }
        long t0 = System.nanoTime();
        if (version == null) {
            SnapshotCreator.Options opt = new SnapshotCreator.Options();
            opt.snapshotKind = "environment";
            opt.name = s.label;
            opt.worldName = envName;
            opt.policy = policy;
            opt.threads = threads;
            opt.createdAt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(savedAt), ZoneOffset.UTC);
            opt.log = Log::info;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("import_source", s.key);
            meta.put("import_environment", a.one("--environment"));
            meta.put("source_saved_at", savedAt);
            meta.put("imported_at", ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            meta.put("linked_environment_name", envName);
            meta.put("linked_world_store", store.toString());
            meta.put("policy_patterns", new ArrayList<Object>(policy.patterns));
            opt.metadata = meta;
            SnapshotCreator creator = new SnapshotCreator(envStore, opt);
            version = creator.create(envDir);
            env.unchanged = creator.unchanged;
            for (String warning : creator.warnings) {
                warnings.add(prefix + ": environment: " + warning);
                err.println("Warning: " + prefix + ": environment: " + warning);
            }
        }
        env.version = version;
        env.backupSeconds = seconds(t0);
        Object stats = Manifests.loadMain(envStore, version).get("stats");
        for (String k : new String[]{"added_files_size", "updated_files_size", "diff_files_size", "manifest_size"}) {
            Object n = stats instanceof Map ? ((Map<?, ?>) stats).get(k) : null;
            env.added += n instanceof Number ? ((Number) n).longValue() : 0;
        }
        long t1 = System.nanoTime();
        Validator.Result r = new Validator(envStore, threads, false).validate(version, envDir, 20);
        env.validateSeconds = seconds(t1);
        if (!r.valid.get()) {
            List<String> errors = new ArrayList<>(r.regionErrors);
            errors.addAll(r.chunkErrors);
            errors.addAll(r.fileErrors);
            throw failure(prefix, "environment snapshot " + version + " does not match its source", errors, null, s);
        }
        Map<String, Object> mark = new LinkedHashMap<>();
        mark.put("import_validated", Boolean.TRUE);
        if (restoreCheck) {
            long t2 = System.nanoTime();
            List<String> problems = ImportSources.restoreCheck(envStore, threads, version, restoreChecked(envStore, version - 1),
                    envDir, policy, false, 20);
            env.restoreSeconds = seconds(t2);
            if (!problems.isEmpty()) {
                throw failure(prefix, "environment snapshot " + version + " does not restore exactly", problems, null, s);
            }
            mark.put("import_restore_checked", Boolean.TRUE);
        }
        Main.updateMetadata(envStore, version, mark);
        return env;
    }

    /**
     * Orders sources by LastPlayed. Sources saved at the same time are ordered by their
     * newest chunk save time, then by their newest file time, then as given; tieBreak
     * records which decided.
     */
    private static void orderBySaveTime(List<Source> sources, String worldPath) throws IOException {
        for (Source s : sources) {
            s.sortTime = ImportSources.savedAtWithoutExtracting(Paths.get(s.key), worldPath);
        }
        sources.sort(Comparator.comparingLong(s -> s.sortTime));
        for (int i = 0; i < sources.size(); ) {
            int j = i + 1;
            while (j < sources.size() && sources.get(j).sortTime == sources.get(i).sortTime) {
                j++;
            }
            if (j - i > 1) {
                List<Source> tied = sources.subList(i, j);
                for (Source s : tied) {
                    s.contentTimes = ImportSources.contentTimes(Paths.get(s.key), worldPath);
                }
                tied.sort(Comparator.<Source>comparingLong(s -> s.contentTimes[0]).thenComparingLong(s -> s.contentTimes[1]));
                for (int k = 1; k < tied.size(); k++) {
                    long[] a = tied.get(k - 1).contentTimes;
                    long[] b = tied.get(k).contentTimes;
                    tied.get(k).tieBreak = a[0] != b[0] ? "chunk save times" : a[1] != b[1] ? "file modification times" : "the order given";
                }
            }
            i = j;
        }
    }

    /** The manifest of the given snapshot if an import restore-checked it, else null. */
    private static Map<String, Object> restoreChecked(BackupStore store, int version) throws IOException {
        if (version < 0 || !store.snapshotVersions().contains(version)) {
            return null;
        }
        Object meta = Manifests.loadMain(store, version).get("metadata");
        return meta instanceof Map && Boolean.TRUE.equals(((Map<?, ?>) meta).get("import_restore_checked"))
                ? Manifests.load(store, version) : null;
    }

    /** Starts downloading the next URL source while the current one is processed. */
    private void prefetch(ExecutorService downloader, Map<Integer, Future<Path>> downloads, List<Source> sources, int current,
                          Path temp) {
        for (int i = current; i < sources.size() && i <= current + 1; i++) {
            Source s = sources.get(i);
            if (s.isUrl() && !s.validated && !downloads.containsKey(i)) {
                Path dir = temp.resolve("download-" + i);
                downloads.put(i, downloader.submit(() -> {
                    ImportSources.deleteTree(dir);
                    return ImportSources.download(s.text, dir, msg -> Log.warning(s.label + ": " + msg));
                }));
            }
        }
    }

    private static Path waitFor(Future<Path> f) throws IOException {
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            throw c instanceof IOException ? (IOException) c : new IOException(c);
        }
    }

    private Failed failure(String prefix, String what, List<String> details, Path fetched, Source s) {
        StringBuilder msg = new StringBuilder(prefix + ": " + what);
        for (String d : details.subList(0, Math.min(20, details.size()))) {
            msg.append("\n  ").append(d);
            Log.error(prefix + ": " + d);
        }
        if (s != null && s.isUrl() && fetched != null) {
            msg.append("\nThe download is kept for inspection: ").append(fetched);
        }
        msg.append("\nThe import stopped here; rerunning the command validates this snapshot again and continues.");
        Log.error(prefix + ": " + what);
        return new Failed(msg.toString());
    }

    private void say(String line) {
        Log.info(line);
        if (!quiet) {
            out.println(line);
            out.flush();
        }
    }

    private void warn(String line, List<String> details) {
        warnings.add(line);
        Log.warning(line);
        if (details != null) {
            for (String d : details) {
                Log.warning("  " + d);
            }
        }
        err.println("Warning: " + line);
    }

    private static String preview(List<String> paths) {
        List<String> shown = paths.subList(0, Math.min(5, paths.size()));
        return String.join(", ", shown) + (paths.size() > shown.size() ? ", ..." : "");
    }

    private static long size(Path dir) throws IOException {
        long[] total = {0};
        Files.walkFileTree(dir, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                total[0] += attrs.size();
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc) {
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        return total[0];
    }

    private static double seconds(long since) {
        return (System.nanoTime() - since) / 1e9;
    }

    private static double round(double s) {
        return Math.round(s * 10) / 10.0;
    }
}
