package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.snapshot.SnapshotCreator;
import io.github.dcc5480.dragonbackup.core.snapshot.Validator;
import io.github.dcc5480.dragonbackup.core.snapshot.Verifier;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.snapshot.SourceScan;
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
 * {@code import SOURCE... [--game-folders SRC...]}: turns existing world copies
 * (directories, archives, or URLs of archives) and the game folders around them into
 * snapshots, oldest first. Each snapshot is validated against its source before the next
 * one starts, and the import stops at the first failure. Sources given as files or
 * directories are only read; downloads and extracted copies are deleted once their
 * snapshots are validated. Rerunning the same command resumes.
 */
final class ImportCommand {
    private static final DateTimeFormatter SHOWN_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);

    private final PrintStream out;
    private final PrintStream err;
    private final boolean quiet;
    private final int threads;
    private final List<String> warnings = new ArrayList<>();
    /** The current item's sources whose zip was cut off, by source key (see partial). */
    private final Map<String, ImportSources.Partial> partials = new HashMap<>();
    /** What the zip of the snapshot being made held (partial), written beside the store's log once it has a number. */
    private Map<String, Object> partialList;
    /** Sources --incremental names (absolute paths or links). */
    private final java.util.Set<String> incremental = new java.util.HashSet<>();
    /** Every world source of this import and of the store's snapshots before it, by key. */
    private final java.util.Set<String> known = new java.util.HashSet<>();
    /** The last snapshot of a whole world, for ChangedFilesOnly.byContent: its number and manifest. */
    private int wholeVersion = -1;
    private Map<String, Object> whole;
    /** The game folder store (opened with the first game folder), its path and name. */
    private BackupStore envStore;
    private Path envStorePath;
    private String envName;
    private List<Item> items;

    ImportCommand(PrintStream out, PrintStream err, boolean quiet, int threads) {
        this.out = out;
        this.err = err;
        this.quiet = quiet;
        this.threads = threads;
    }

    /** One source as given and what the stores already hold for it. */
    private static final class Source {
        final String text;
        final String key;
        String label;
        Integer version;
        boolean validated;

        Source(String text) {
            this.text = text;
            this.key = ImportSources.isUrl(text) ? text : Paths.get(text).toAbsolutePath().normalize().toString();
        }

        boolean isUrl() {
            return ImportSources.isUrl(text);
        }
    }

    /** A world source, a game folder source, or both (the game folder linked to the world). */
    private static final class Item {
        final Source world;
        final Source env;
        long sortTime;
        SourceTimes worldTimes;
        long[] contentTimes;
        /** For a world saved at the same time as the one before it: what decided their order. */
        String tieBreak;

        Item(Source world, Source env) {
            this.world = world;
            this.env = env;
        }

        String label() {
            return world != null ? world.label : env.label;
        }

        boolean done() {
            return (world == null || world.validated) && (env == null || env.validated);
        }

        /** This item without the given source (one that cannot be read), or null if nothing is left. */
        Item without(Source s) {
            Item rest = new Item(s == world ? null : world, s == env ? null : env);
            if (rest.world == null && rest.env == null) {
                return null;
            }
            rest.worldTimes = rest.world != null ? worldTimes : null;
            rest.sortTime = sortTime;
            return rest;
        }
    }

    /** A source that cannot be read, found while ordering; rest is what of its item is imported. */
    private static final class Unreadable {
        final Source source;
        final boolean world;
        final String problem;
        /** A zip cut off before its end (read as a partial snapshot) that has no world, or no level.dat whole: skipped with a warning. */
        final boolean cutOff;
        Item rest;

        Unreadable(Source source, boolean world, String problem) {
            this.source = source;
            this.world = world;
            this.cutOff = cutOffZip(source);
            this.problem = cutOff ? problem + " (the zip is cut off before its end, and what it holds whole has no world in it)" : problem;
        }
    }

    /** Whether a source is a local zip cut off before its end that the import reads as a partial snapshot. */
    static boolean cutOffZip(Source s) {
        return SourceTimes.cutOffZips && !s.isUrl() && ".zip".equals(ImportSources.archiveSuffix(s.key))
                && ImportSources.cutOff(Paths.get(s.key));
    }

    /** A validation or comparison failure: the import stops with exit code 1. */
    static final class Failed extends IOException {
        private static final long serialVersionUID = 1L;

        Failed(String message) {
            super(message);
        }
    }

    /** Values of a list: "-" or "" stand for no source at that position. */
    private static List<String> withGaps(List<String> values) {
        List<String> out = new ArrayList<>();
        for (String v : values) {
            String t = v.trim();
            out.add(t.isEmpty() || t.equals("-") ? null : t);
        }
        return out;
    }

    /** Lines of sources files: '#' lines are comments, "-" or empty lines are gaps (trailing ones dropped). */
    private static List<String> fileLines(List<String> files) throws IOException {
        List<String> out = new ArrayList<>();
        for (String file : files) {
            List<String> lines = new ArrayList<>();
            for (String line : Files.readAllLines(Paths.get(file), StandardCharsets.UTF_8)) {
                if (lines.isEmpty() && line.startsWith("\uFEFF")) {
                    line = line.substring(1);  // the mark Notepad begins a file with
                }
                if (!line.trim().startsWith("#")) {
                    lines.add(line);
                }
            }
            while (!lines.isEmpty() && lines.get(lines.size() - 1).trim().isEmpty()) {
                lines.remove(lines.size() - 1);
            }
            out.addAll(withGaps(lines));
        }
        return out;
    }

    private static List<Source> sources(List<String> texts) {
        List<String> given = new ArrayList<>();
        for (String t : texts) {
            if (t != null) {
                given.add(t);
            }
        }
        List<String> labels = ImportSources.labels(given);
        List<Source> out = new ArrayList<>();
        int k = 0;
        for (String t : texts) {
            if (t == null) {
                out.add(null);
                continue;
            }
            Source s = new Source(t);
            if (!s.isUrl() && !Files.exists(Paths.get(s.key))) {
                throw new Main.UsageException("source not found: " + t);
            }
            s.label = labels.get(k++);
            out.add(s);
        }
        return out;
    }

    int run(Main.ArgsView a, Path storePath) throws IOException {
        List<String> worldTexts = withGaps(a.positional());
        worldTexts.addAll(fileLines(a.all("--sources-file")));
        List<String> envTexts = withGaps(a.all("--game-folders"));
        envTexts.addAll(fileLines(a.all("--game-folder-sources-file")));
        List<Source> worlds = sources(worldTexts);
        List<Source> envs = sources(envTexts);
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < Math.max(worlds.size(), envs.size()); i++) {  // paired by position; the rest stand alone
            Source w = i < worlds.size() ? worlds.get(i) : null;
            Source e = i < envs.size() ? envs.get(i) : null;
            if (w != null || e != null) {
                items.add(new Item(w, e));
            }
        }
        for (Source e : sources(withGaps(a.all("--game-folder")))) {
            if (e != null) {
                items.add(new Item(null, e));
            }
        }
        this.items = items;
        if (items.isEmpty()) {
            throw new Main.UsageException("import needs sources (folders, archives or URLs), --sources-file or --game-folders");
        }
        for (Item it : items) {
            if (it.world != null && it.env != null && !it.world.isUrl() && !it.env.isUrl()) {
                Path w = Paths.get(it.world.key).toRealPath();
                if (ImportSources.levelDat(w) != null && Paths.get(it.env.key).toRealPath().startsWith(w)) {
                    throw new Main.UsageException("the game folder " + it.env.text + " is the world folder " + it.world.text
                            + " or inside it; a game folder is the folder around a world, such as a server folder");
                }
            }
        }
        String worldPath = a.one("--world");
        String sort = a.one("--sort") == null ? "saved" : a.one("--sort");
        if (sort.equals("last-played")) {
            sort = "saved";
        }
        boolean skipUnreadable = a.flag("--skip-unreadable-sources");
        SourceTimes.cutOffZips = !a.flag("--no-partial");
        for (Source s : sources(withGaps(a.all("--incremental")))) {
            if (s != null) {
                incremental.add(s.key);
            }
        }
        for (Item it : items) {
            if (it.world != null) {
                known.add(it.world.key);
            }
        }
        for (String s : incremental) {
            if (!known.contains(s)) {
                throw new Main.UsageException("--incremental names a source that is not imported: " + s);
            }
        }
        List<Unreadable> unreadable = new ArrayList<>();
        if (sort.equals("saved")) {
            orderBySaveTime(items, worldPath, unreadable);
        } else if (!sort.equals("given")) {
            throw new Main.UsageException("--sort must be saved (alias last-played) or given");
        }
        List<Unreadable> stopping = new ArrayList<>();
        for (Unreadable u : unreadable) {
            if (!u.cutOff) {
                stopping.add(u);
            }
        }
        if (!stopping.isEmpty() && !skipUnreadable) {
            StringBuilder msg = new StringBuilder(stopping.size() + " source(s) cannot be read, so nothing was imported:");
            for (Unreadable u : stopping) {
                msg.append("\n  ").append(u.problem);
            }
            throw new IOException(msg.append("\nLeave them out, or add --skip-unreadable-sources to import the rest.").toString());
        }
        if (items.isEmpty()) {
            StringBuilder msg = new StringBuilder("none of the sources can be imported:");
            for (Unreadable u : unreadable) {
                msg.append("\n  ").append(u.problem);
            }
            throw new IOException(msg.toString());
        }
        boolean restoreCheck = a.flag("--restore-check");
        Path report = a.one("--report") == null ? null : Paths.get(a.one("--report")).toAbsolutePath();

        Files.createDirectories(storePath);
        Path store = storePath.toRealPath();
        Path temp = a.one("--temp-base") != null ? Paths.get(a.one("--temp-base")).toAbsolutePath().normalize()
                : store.resolveSibling("." + store.getFileName() + "-import");
        Long keepFree = Main.keepFree(a);
        ImportSources.guard = keepFree == null ? null : new io.github.dcc5480.dragonbackup.core.util.SpaceGuard(temp,
                keepFree == SnapshotCreator.AUTO_KEEP_FREE ? io.github.dcc5480.dragonbackup.core.util.SpaceGuard.MIN_RESERVE : keepFree,
                keepFree == SnapshotCreator.AUTO_KEEP_FREE);
        Log.setup(store, "import");
        Map<String, Object> logArgs = new LinkedHashMap<>();
        logArgs.put("store", store);
        logArgs.put("sources", items.size());
        logArgs.put("restore_check", restoreCheck);
        Log.commandStart("import", logArgs);
        for (Unreadable u : unreadable) {
            skip(report, u.source.label, u.source, u.world, u.problem, u.rest);
        }

        long began = System.nanoTime();
        long worldBytesTotal = 0;
        long addedTotal = 0;
        long withoutDiffsTotal = 0;
        int imported = 0;
        int left = 0;  // items with nothing that can be imported (--sort given finds them in their turn)
        ExecutorService downloader = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "dragonbackup-download");
            t.setDaemon(true);
            return t;
        });
        Map<String, Future<Path>> downloads = new HashMap<>();
        try (BackupStore backupStore = BackupStore.open(store)) {
            String worldName = a.one("--world-name");
            Long previousSavedAt = null;
            String linkedEnvStore = null;
            Long newestBackup = null;
            for (int v : backupStore.snapshotVersions()) {
                Map<String, Object> m = Manifests.loadMain(backupStore, v);
                Object meta = m.get("metadata");
                try {
                    newestBackup = Instant.parse(String.valueOf(m.get("created_at"))).toEpochMilli();
                } catch (java.time.DateTimeException e) {
                    // no time to compare with
                }
                if (!(meta instanceof Map)) {
                    continue;
                }
                Map<?, ?> md = (Map<?, ?>) meta;
                if (md.get("import_source") instanceof String) {
                    known.add((String) md.get("import_source"));
                }
                if (worldName == null && m.get("world_name") instanceof String) {
                    worldName = (String) m.get("world_name");
                }
                if (md.get("linked_environment_store") instanceof String) {
                    linkedEnvStore = (String) md.get("linked_environment_store");
                }
                for (Item it : items) {
                    if (it.world != null && it.world.key.equals(md.get("import_source"))) {
                        it.world.version = v;
                        it.world.validated = Boolean.TRUE.equals(md.get("import_validated"));
                        Object saved = md.get("source_saved_at");
                        previousSavedAt = saved instanceof Number ? ((Number) saved).longValue() : previousSavedAt;
                    }
                }
            }
            boolean anyEnv = false;
            for (Item it : items) {
                anyEnv |= it.env != null;
            }
            if (anyEnv && a.one("--game-folder-store") == null && linkedEnvStore != null && Files.isDirectory(Paths.get(linkedEnvStore))) {
                openEnvStore(Paths.get(linkedEnvStore), a.one("--game-folder-name") != null ? a.one("--game-folder-name")
                        : Paths.get(linkedEnvStore).getFileName().toString(), store);
            } else if (anyEnv && a.one("--game-folder-store") != null) {
                Path p = Paths.get(a.one("--game-folder-store")).toAbsolutePath().normalize();
                openEnvStore(p, a.one("--game-folder-name") != null ? a.one("--game-folder-name") : p.getFileName().toString(), store);
            } else if (anyEnv) {  // the default store of an earlier run, if its name is known before extracting
                String name = a.one("--game-folder-name");
                for (Item it : items) {
                    if (name == null && it.env != null && !it.env.isUrl() && Files.isDirectory(Paths.get(it.env.key))) {
                        name = Paths.get(it.env.key).getFileName().toString();
                    }
                }
                Path p = name == null ? null : PrivateData.gameFolders(store.getParent()).resolve(Main.sanitizeStoreName(name));
                if (p != null && Files.isDirectory(p)) {
                    openEnvStore(p, name, store);
                }
            }
            int done = 0;
            for (Item it : items) {
                done += it.done() ? 1 : 0;
            }
            say(String.format("Importing %d source(s) into %s, %s%s", items.size(), store,
                    sort.equals("saved") ? "ordered by save time" : "in the order given",
                    done > 0 ? " (" + done + " already imported)" : ""));
            for (int i = 0; i < items.size(); i++) {
                Item it = items.get(i);
                if (it.done()) {
                    continue;
                }
                partials.clear();
                partialList = null;
                prefetch(downloader, downloads, items, i, temp);
                String prefix = String.format("[%" + String.valueOf(items.size()).length() + "d/%d] %s", i + 1, items.size(), it.label());
                Map<String, Path> roots = new HashMap<>();   // source key -> fetched or extracted root
                List<Path> cleanup = new ArrayList<>();
                double fetchSeconds = 0;
                double extractSeconds = 0;
                try {
                    Path world = null;
                    Path envDir = null;
                    for (Source s : new Source[]{it.world, it.env}) {
                        if (s == null) {
                            continue;
                        }
                        boolean isWorld = s == it.world;
                        try {
                            if (!roots.containsKey(s.key)) {
                                long t0 = System.nanoTime();
                                Path fetched = s.isUrl() ? waitFor(downloads.remove(s.key)) : Paths.get(s.key);
                                fetchSeconds += seconds(t0);
                                long t1 = System.nanoTime();
                                Path root = fetched;
                                if (ImportSources.isArchive(fetched)) {
                                    root = temp.resolve("extracted-" + roots.size());
                                    ImportSources.deleteTree(root);
                                    List<String> links = new ArrayList<>();
                                    ImportSources.Partial part = ImportSources.extract(fetched, root, !a.flag("--no-partial"), links);
                                    if (!links.isEmpty()) {
                                        warn(s.key + ": " + links.size() + " link(s) in the archive were left out: "
                                                + String.join(", ", links.subList(0, Math.min(5, links.size()))) + (links.size() > 5 ? ", ..." : ""), null);
                                    }
                                    cleanup.add(root);
                                    if (part != null) {
                                        part.root = root;
                                        partials.put(s.key, part);
                                    }
                                }
                                extractSeconds += seconds(t1);
                                roots.put(s.key, root);
                            }
                            if (isWorld) {
                                world = ImportSources.findWorld(roots.get(s.key), worldPath);
                            } else {
                                envDir = environmentRoot(roots.get(s.key), s, world);
                            }
                        } catch (IOException e) {
                            boolean cutOff = partials.containsKey(s.key);
                            String problem = describe(s, e) + (cutOff
                                    ? " (the zip is cut off before its end, and what it holds whole has no world in it)" : "");
                            if (!skipUnreadable && !cutOff) {
                                throw failure(prefix, "cannot be read (add --skip-unreadable-sources to import the rest)",
                                        Collections.singletonList(problem), it, temp);
                            }
                            it = it.without(s);
                            skip(report, prefix, s, isWorld, problem, it);
                            if (it == null) {
                                break;
                            }
                            items.set(i, it);
                        }
                    }
                    if (it == null) {
                        left++;
                        continue;
                    }
                    if (envDir != null && world != null && (envDir.equals(world) || envDir.startsWith(world))) {
                        throw new Main.UsageException(prefix + ": the game folder " + it.env.text + " is the world folder or inside it");
                    }

                    long savedAt = world != null ? ImportSources.savedAt(world) : SourceTimes.read(envDir.toString(), false, null, false).newestFile;
                    Env env = envDir == null ? null : environment(a, it, prefix, world, envDir, store, temp, savedAt, restoreCheck);
                    if (world == null) {
                        imported++;
                        say(String.format("%s  game folder  saved %s  %s%s%s  backup %.1f s  %s  validate %.1f s%s  OK", prefix,
                                SHOWN_TIME.format(Instant.ofEpochMilli(savedAt)), Main.human(size(envDir)),
                                it.env.isUrl() ? String.format("  download %.1f s", fetchSeconds) : "",
                                cleanup.isEmpty() ? "" : String.format("  extract %.1f s", extractSeconds),
                                env.backupSeconds, env.unchanged ? "unchanged" : "+" + Main.human(env.added), env.validateSeconds,
                                restoreCheck ? String.format("  restore check %.1f s", env.restoreSeconds) : ""));
                        writeReport(report, i, it, null, env, savedAt, restoreCheck);
                        continue;
                    }

                    if (worldName == null) {
                        worldName = world.getFileName().toString();
                    }
                    Source s = it.world;
                    ScanPolicy policy = ScanPolicy.build(world, ScanPolicy.DEFAULT_WORLD_PATTERNS, store,
                            a.all("--exclude"), a.all("--include"), a.all("--private"),
                            a.one("--policy-file") == null ? null : Paths.get(a.one("--policy-file")), null);
                    List<String> ignored = ImportSources.ignored(world, policy.compile(world));
                    if (!ignored.isEmpty()) {
                        warn(prefix + ": " + ignored.size() + " path(s) left out by the ignore rules: " + preview(ignored), ignored);
                    }
                    if (previousSavedAt != null && savedAt < previousSavedAt) {
                        warn(prefix + ": saved " + SHOWN_TIME.format(Instant.ofEpochMilli(savedAt))
                                + ", before the previous source (" + SHOWN_TIME.format(Instant.ofEpochMilli(previousSavedAt))
                                + "); are the sources oldest first?", null);
                    }
                    if (previousSavedAt == null && newestBackup != null && savedAt < newestBackup) {
                        warn(prefix + ": saved " + SHOWN_TIME.format(Instant.ofEpochMilli(savedAt)) + ", before the store's newest snapshot ("
                                + SHOWN_TIME.format(Instant.ofEpochMilli(newestBackup)) + "): the snapshots are numbered in the order they are"
                                + " made, so \"latest\" is now this older world until the next backup", null);
                    }
                    long worldBytes = size(world);

                    double backupSeconds = 0;
                    boolean unchanged = false;
                    long t1 = System.nanoTime();
                    SnapshotCreator backup = null;
                    if (s.version == null) {
                        SnapshotCreator.Options opt = new SnapshotCreator.Options();
                        opt.name = s.label;
                        opt.worldName = worldName;
                        opt.keepFree = Main.keepFree(a);
                        opt.policy = policy;
                        opt.minecraftInfoPath = world;
                        opt.threads = threads;
                        opt.createdAt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(savedAt), ZoneOffset.UTC);
                        opt.log = Log::info;
                        opt.readAll = !a.flag("--trust-times");  // copies may be months apart: a file's turn in the rolling read too late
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
                        partial(s, world, null, opt, meta, prefix);
                        if (!opt.partial && !a.flag("--no-incremental")) {
                            joinChanged(backupStore, s, world, opt, meta, prefix);
                        }
                        TerminalProgress meter = TerminalProgress.start(err, quiet, prefix);
                        if (meter != null) {
                            opt.scan = io.github.dcc5480.dragonbackup.core.snapshot.SourceScan.scan(world, true, policy);
                            meter.addTotal(opt.scan.regionFiles.size() + opt.scan.otherFiles.size(), opt.scan.bytes());
                            opt.onRegionProcessed = meter.item();
                            opt.onFileProcessed = meter.item();
                        }
                        SnapshotCreator creator = new SnapshotCreator(backupStore, opt);
                        backup = creator;
                        try {
                            s.version = creator.create(world);
                            writePartialList(backupStore, s.version);
                        } finally {
                            if (meter != null) {
                                meter.finish();
                            }
                        }
                        backupSeconds = seconds(t1);
                        unchanged = creator.unchanged;
                        if (it.tieBreak != null && !unchanged) {
                            String tie = prefix + ": saved at the same time as the previous world (same LastPlayed) but different;"
                                    + " ordered by " + it.tieBreak;
                            if (it.tieBreak.equals("the order given")) {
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
                    // With diffs off: its diffs as stored whole (as the snapshot recorded them).
                    long withoutDiffs = added;
                    for (String k : new String[]{"diff_chunks", "diff_files"}) {
                        withoutDiffs += (stats.get(k + "_whole_size") instanceof Number ? ((Number) stats.get(k + "_whole_size")).longValue() : 0)
                                - (stats.get(k + "_size") instanceof Number && stats.containsKey(k + "_whole_size")
                                    ? ((Number) stats.get(k + "_size")).longValue() : 0);
                    }

                    long t2 = System.nanoTime();
                    Validator.Result r = validator(backupStore, backup).validate(s.version, world, 20);
                    double validateSeconds = seconds(t2);
                    if (!r.valid.get()) {
                        List<String> errors = new ArrayList<>(r.regionErrors);
                        errors.addAll(r.chunkErrors);
                        errors.addAll(r.fileErrors);
                        throw failure(prefix, "snapshot " + s.version + " does not match its source", errors, it, temp);
                    }
                    double restoreSeconds = 0;
                    if (restoreCheck) {
                        long t3 = System.nanoTime();
                        List<String> problems = ImportSources.restoreCheck(backupStore, threads, s.version,
                                restoreChecked(backupStore, s.version - 1), world, policy, 20);
                        restoreSeconds = seconds(t3);
                        if (!problems.isEmpty()) {
                            throw failure(prefix, "snapshot " + s.version + " does not restore exactly", problems, it, temp);
                        }
                    }
                    Map<String, Object> mark = new LinkedHashMap<>();
                    mark.put("import_validated", Boolean.TRUE);
                    if (restoreCheck) {
                        mark.put("import_restore_checked", Boolean.TRUE);
                    }
                    Main.updateMetadata(backupStore, s.version, mark);
                    if (env != null) {
                        // The world's too: it may have been imported before its game folder was given.
                        Map<String, Object> links = new LinkedHashMap<>();
                        links.put("linked_environment_snapshot_version", (long) env.version);
                        links.put("linked_environment_store", envStorePath.toString());
                        links.put("linked_environment_name", envName);
                        Main.updateMetadata(backupStore, s.version, links);
                        Main.updateMetadata(envStore, env.version, Collections.singletonMap("linked_world_snapshot_version", (Object) (long) s.version));
                    }
                    s.validated = true;
                    previousSavedAt = savedAt;
                    imported++;
                    worldBytesTotal += worldBytes;
                    addedTotal += added;
                    withoutDiffsTotal += withoutDiffs;

                    String forge = ImportSources.forgeVersion(world);
                    String version = (manifest.get("minecraft_version") instanceof String ? (String) manifest.get("minecraft_version")
                            : "pre-1.9") + (forge != null ? " " + forge : "");
                    say(String.format("%s  saved %s  %s  %s%s%s  backup %.1f s  %s  validate %.1f s%s  OK", prefix,
                            SHOWN_TIME.format(Instant.ofEpochMilli(savedAt)), version, Main.human(worldBytes),
                            fetchSeconds >= 0.05 && (s.isUrl() || (it.env != null && it.env.isUrl())) ? String.format("  download %.1f s", fetchSeconds) : "",
                            cleanup.isEmpty() ? "" : String.format("  extract %.1f s", extractSeconds),
                            backupSeconds, unchanged ? "unchanged" : "+" + Main.human(added), validateSeconds,
                            restoreCheck ? String.format("  restore check %.1f s", restoreSeconds) : "")
                            + (env == null ? "" : String.format("  game folder %s", env.unchanged ? "unchanged" : "+" + Main.human(env.added))));
                    Map<String, Object> rec = new LinkedHashMap<>();
                    rec.put("snapshot", (long) s.version);
                    rec.put("minecraft_version", manifest.get("minecraft_version"));
                    rec.put("world_bytes", worldBytes);
                    rec.put("added_bytes", added);
                    rec.put("added_without_diffs_bytes", withoutDiffs);
                    rec.put("unchanged", unchanged);
                    rec.put("download_s", s.isUrl() ? round(fetchSeconds) : null);
                    rec.put("extract_s", round(extractSeconds));
                    rec.put("backup_s", round(backupSeconds));
                    rec.put("validate_s", round(validateSeconds));
                    rec.put("restore_check_s", restoreCheck ? round(restoreSeconds) : null);
                    rec.put("ignored", new ArrayList<Object>(ignored));
                    rec.put("stats", stats);
                    writeReport(report, i, it, rec, env, savedAt, restoreCheck);
                } finally {
                    for (Path p : cleanup) {
                        ImportSources.deleteTree(p);
                    }
                }
                for (Source s : new Source[]{it.world, it.env}) {
                    if (s != null && s.isUrl() && it.done()) {
                        ImportSources.deleteTree(downloadDir(temp, s));
                    }
                }
            }

            if (left == items.size()) {
                throw new Failed("none of the sources can be imported (see the warnings above)");
            }
            long t4 = System.nanoTime();
            List<String> problems = verifyAll(backupStore, "snapshot ");
            if (envStore != null) {
                problems.addAll(verifyAll(envStore, "game folder snapshot "));
            }
            if (!problems.isEmpty()) {
                throw failure("verify all --deep", "the store does not verify", problems, null, temp);
            }
            say(String.format("verify all --deep: OK (%.1f s)", seconds(t4)));
            long storeBytes = size(store);
            say(String.format("Done: %d source(s) imported (%s of worlds), store now %s (%s added; with diffs off, about %s), %.0f s%s",
                    imported, Main.human(worldBytesTotal), Main.human(storeBytes), Main.human(addedTotal), Main.human(withoutDiffsTotal),
                    seconds(began),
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

    /**
     * The folder of a game folder source: a folder as given (when the world
     * comes from the same folder, the world inside it is left out); for an archive, its
     * single top-level folder if it has one, else everything extracted.
     */
    private static Path environmentRoot(Path root, Source env, Path world) throws IOException {
        if (!env.isUrl() && Files.isDirectory(Paths.get(env.key))) {
            return root;
        }
        try (java.util.stream.Stream<Path> children = Files.list(root)) {
            List<Path> all = new ArrayList<>();
            children.forEach(all::add);
            return all.size() == 1 && Files.isDirectory(all.get(0)) && (world == null || !world.equals(all.get(0))) ? all.get(0) : root;
        }
    }

    /**
     * Warns about a source left out by --skip-unreadable-sources, saying what of its item is still
     * imported (rest, null if nothing), and adds a report line for it.
     */
    private void skip(Path report, String prefix, Source s, boolean world, String problem, Item rest) throws IOException {
        warn(prefix + ": skipped the " + (world ? "world" : "game folder") + ", which cannot be read: " + problem
                + (rest == null ? "" : world ? "; its game folder is imported on its own" : "; its world is imported without it"), null);
        if (report == null) {
            return;
        }
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put(world ? "source" : "environment_source", s.text);
        rec.put("skipped", problem);
        try (Writer w = Files.newBufferedWriter(report, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            w.write(Json.write(rec, false) + "\n");
        }
    }

    private void writeReport(Path report, int index, Item it, Map<String, Object> world, Env env, long savedAt,
                             boolean restoreCheck) throws IOException {
        if (report == null) {
            return;
        }
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("index", (long) index);
        rec.put("source", it.world != null ? it.world.text : null);
        rec.put("saved_at", savedAt);
        if (world != null) {
            rec.putAll(world);
        }
        if (env != null) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("source", it.env.text);
            e.put("snapshot", (long) env.version);
            e.put("added_bytes", env.added);
            e.put("unchanged", env.unchanged);
            e.put("backup_s", round(env.backupSeconds));
            e.put("validate_s", round(env.validateSeconds));
            e.put("restore_check_s", restoreCheck ? round(env.restoreSeconds) : null);
            e.put("ignored", new ArrayList<Object>(env.ignored));
            rec.put("environment", e);
        }
        try (Writer w = Files.newBufferedWriter(report, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            w.write(Json.write(rec, false) + "\n");
        }
    }

    /** Opens the game folder store and marks the game folder sources it already holds (resuming). */
    private void openEnvStore(Path path, String name, Path store) throws IOException {
        if (path.equals(store)) {
            throw new Main.UsageException("the game folder store must be separate from the world store");
        }
        envStorePath = path;
        envName = name;
        envStore = BackupStore.open(path);
        findEnvironments(items);
    }

    /** Marks game folder sources the game folder store already holds (resuming). */
    private void findEnvironments(List<Item> items) throws IOException {
        for (int v : envStore.snapshotVersions()) {
            Object meta = Manifests.loadMain(envStore, v).get("metadata");
            if (!(meta instanceof Map)) {
                continue;
            }
            for (Item it : items) {
                if (it.env != null && it.env.key.equals(((Map<?, ?>) meta).get("import_source"))) {
                    it.env.version = v;
                    it.env.validated = Boolean.TRUE.equals(((Map<?, ?>) meta).get("import_validated"));
                }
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

    /** One source's game folder snapshot. */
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
     * The game folder snapshot of an item (found again when resuming, else created; linked
     * to the item's world when it has one), validated against envDir and, with
     * --restore-check, restored in memory and compared.
     */
    private Env environment(Main.ArgsView a, Item it, String prefix, Path world, Path envDir, Path store, Path temp,
                            long savedAt, boolean restoreCheck) throws IOException {
        Source s = it.env;
        if (envStore == null) {
            String name = a.one("--game-folder-name") != null ? a.one("--game-folder-name")
                    : temp.equals(envDir.getParent()) ? s.label  // an archive with several top-level entries
                    : envDir.getFileName().toString();
            openEnvStore(PrivateData.gameFolders(store.getParent()).resolve(Main.sanitizeStoreName(name)), name, store);
        }
        List<Path> excludes = new ArrayList<>(java.util.Arrays.asList(store, temp, envStorePath));
        if (world != null) {
            excludes.add(world);
        }
        ScanPolicy policy = ScanPolicy.build(envDir, ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS, envStorePath,
                a.all("--game-folder-exclude"), a.all("--game-folder-include"), a.all("--game-folder-private"),
                a.one("--game-folder-policy-file") == null ? null : Paths.get(a.one("--game-folder-policy-file")), excludes);
        Env env = new Env();
        for (String p : ImportSources.ignored(envDir, policy.compile(envDir))) {
            if (!excludes.contains(envDir.resolve(p).normalize())) {
                env.ignored.add(p);
            }
        }
        if (!env.ignored.isEmpty()) {
            warn(prefix + ": game folder: " + env.ignored.size() + " path(s) left out by the ignore rules: " + preview(env.ignored), env.ignored);
        }
        long t0 = System.nanoTime();
        SnapshotCreator backup = null;
        if (s.version == null) {
            SnapshotCreator.Options opt = new SnapshotCreator.Options();
            opt.snapshotKind = "environment";
            opt.name = it.label();
            opt.worldName = envName;
            opt.keepFree = Main.keepFree(a);
            opt.policy = policy;
            opt.threads = threads;
            opt.createdAt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(savedAt), ZoneOffset.UTC);
            opt.log = Log::info;
            opt.readAll = !a.flag("--trust-times");  // as the world's
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("import_source", s.key);
            meta.put("source_saved_at", savedAt);
            meta.put("imported_at", ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            meta.put("linked_environment_name", envName);
            if (world != null) {
                meta.put("linked_world_store", store.toString());
            }
            meta.put("policy_patterns", new ArrayList<Object>(policy.patterns));
            opt.metadata = meta;
            partial(s, envDir, world, opt, meta, prefix + ": game folder");
            SnapshotCreator creator = new SnapshotCreator(envStore, opt);
            backup = creator;
            s.version = creator.create(envDir);
            writePartialList(envStore, s.version);
            env.unchanged = creator.unchanged;
            for (String warning : creator.warnings) {
                warnings.add(prefix + ": game folder: " + warning);
                err.println("Warning: " + prefix + ": game folder: " + warning);
            }
        }
        int version = s.version;
        env.version = version;
        env.backupSeconds = seconds(t0);
        Object stats = Manifests.loadMain(envStore, version).get("stats");
        for (String k : new String[]{"added_files_size", "updated_files_size", "diff_files_size", "manifest_size"}) {
            Object n = stats instanceof Map ? ((Map<?, ?>) stats).get(k) : null;
            env.added += n instanceof Number ? ((Number) n).longValue() : 0;
        }
        long t1 = System.nanoTime();
        Validator.Result r = validator(envStore, backup).validate(version, envDir, 20);
        env.validateSeconds = seconds(t1);
        if (!r.valid.get()) {
            List<String> errors = new ArrayList<>(r.regionErrors);
            errors.addAll(r.chunkErrors);
            errors.addAll(r.fileErrors);
            throw failure(prefix, "game folder snapshot " + version + " does not match its source", errors, it, temp);
        }
        Map<String, Object> mark = new LinkedHashMap<>();
        mark.put("import_validated", Boolean.TRUE);
        if (restoreCheck) {
            long t2 = System.nanoTime();
            List<String> problems = ImportSources.restoreCheck(envStore, threads, version, restoreChecked(envStore, version - 1),
                    envDir, policy, 20);
            env.restoreSeconds = seconds(t2);
            if (!problems.isEmpty()) {
                throw failure(prefix, "game folder snapshot " + version + " does not restore exactly", problems, it, temp);
            }
            mark.put("import_restore_checked", Boolean.TRUE);
        }
        Main.updateMetadata(envStore, version, mark);
        s.validated = true;
        return env;
    }

    /**
     * The check of a snapshot: what its backup in this run (null: an earlier run's) found
     * unchanged, or did not read (--trust-times), is not read a second time.
     */
    private Validator validator(BackupStore of, SnapshotCreator backup) {
        Validator v = new Validator(of, threads, false);
        if (backup != null) {
            v.notReadAgain = backup.notReadAgain;
            v.privateNotReadAgain = backup.privateNotReadAgain;
        }
        return v;
    }

    /**
     * Orders items by save time: a world's LastPlayed, or a game folder's newest file time.
     * Worlds saved at the same time are ordered by their newest chunk save time, then by
     * their newest file time, then as given; tieBreak records which decided. Sources that
     * cannot be read are added to unreadable and taken out of their items (an item with
     * nothing left is removed).
     */
    private static void orderBySaveTime(List<Item> items, String worldPath, List<Unreadable> unreadable) throws IOException {
        for (java.util.ListIterator<Item> i = items.listIterator(); i.hasNext(); ) {
            Item it = i.next();
            Item rest = it;
            List<Unreadable> found = new ArrayList<>();
            if (it.world != null) {
                try {
                    it.worldTimes = SourceTimes.read(it.world.key, true, worldPath, false);
                    it.sortTime = it.worldTimes.sortTime();
                } catch (IOException e) {
                    found.add(new Unreadable(it.world, true, describe(it.world, e)));
                    rest = rest.without(it.world);
                }
            }
            if (it.env != null) {
                try {
                    if (rest.world == null) {
                        rest.sortTime = SourceTimes.read(it.env.key, false, null, false).sortTime();
                    } else if (!it.env.isUrl() && ".zip".equals(ImportSources.archiveSuffix(it.env.key))
                            && !(SourceTimes.cutOffZips && ImportSources.cutOff(Paths.get(it.env.key)))) {
                        ImportSources.openZip(Paths.get(it.env.key), StandardCharsets.UTF_8).close();
                    }
                } catch (IOException e) {
                    found.add(new Unreadable(it.env, false, describe(it.env, e)));
                    rest = rest.without(it.env);
                }
            }
            for (Unreadable u : found) {
                u.rest = rest;
                unreadable.add(u);
            }
            if (rest == null) {
                i.remove();
            } else if (rest != it) {
                i.set(rest);
            }
        }
        items.sort(Comparator.comparingLong(it -> it.sortTime));
        for (int i = 0; i < items.size(); ) {
            int j = i + 1;
            while (j < items.size() && items.get(j).sortTime == items.get(i).sortTime) {
                j++;
            }
            List<Item> tied = new ArrayList<>();
            for (Item it : items.subList(i, j)) {
                if (it.world != null) {
                    tied.add(it);
                }
            }
            if (tied.size() > 1) {
                for (Item it : tied) {
                    SourceTimes t = SourceTimes.read(it.world.key, true, worldPath, true);
                    it.contentTimes = new long[]{t.newestChunk, t.newestFile};
                }
                List<Item> sorted = new ArrayList<>(tied);
                sorted.sort(Comparator.<Item>comparingLong(it -> it.contentTimes[0]).thenComparingLong(it -> it.contentTimes[1]));
                for (int k = 1; k < sorted.size(); k++) {
                    long[] x = sorted.get(k - 1).contentTimes;
                    long[] y = sorted.get(k).contentTimes;
                    sorted.get(k).tieBreak = x[0] != y[0] ? "chunk save times" : x[1] != y[1] ? "file modification times" : "the order given";
                }
                int k = 0;  // the tied worlds take their new order in the tied positions
                for (int p = i; p < j; p++) {
                    if (items.get(p).world != null) {
                        items.set(p, sorted.get(k++));
                    }
                }
            }
            i = j;
        }
    }

    /** The reason a source cannot be read, naming it. */
    private static String describe(Source s, IOException e) {
        String problem = e.getMessage() != null ? e.getMessage() : e.toString();
        return problem.contains(s.key) ? problem : s.text + ": " + problem;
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

    private static Path downloadDir(Path temp, Source s) {
        return temp.resolve("download-" + Integer.toHexString(s.key.hashCode())
                + Integer.toHexString(new StringBuilder(s.key).reverse().toString().hashCode()));
    }

    /** Starts downloading the URL sources of the current and next items. */
    private void prefetch(ExecutorService downloader, Map<String, Future<Path>> downloads, List<Item> items, int current,
                          Path temp) {
        for (int i = current; i < items.size() && i <= current + 1; i++) {
            Item it = items.get(i);
            for (Source s : new Source[]{it.world, it.env}) {
                if (s != null && s.isUrl() && !it.done() && !downloads.containsKey(s.key)) {
                    Path dir = downloadDir(temp, s);
                    downloads.put(s.key, downloader.submit(() -> {
                        ImportSources.deleteTree(dir);
                        return ImportSources.download(s.text, dir, msg -> Log.warning(s.label + ": " + msg));
                    }));
                }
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

    private Failed failure(String prefix, String what, List<String> details, Item it, Path temp) {
        StringBuilder msg = new StringBuilder(prefix + ": " + what);
        for (String d : details.subList(0, Math.min(20, details.size()))) {
            msg.append("\n  ").append(d);
            Log.error(prefix + ": " + d);
        }
        if (it != null) {
            for (Source s : new Source[]{it.world, it.env}) {
                if (s != null && s.isUrl()) {
                    msg.append("\nThe download is kept for inspection: ").append(downloadDir(temp, s));
                }
            }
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

    /**
     * A snapshot of root (a world, or a game folder leaving out world) whose source zip was
     * cut off (ImportSources.Partial; --no-partial: never): marks it partial
     * (Manifests.PARTIAL_KEY, and its name says so), so what the zip lost is listed as in the
     * snapshot before; moves what was read of the member cut, unless a region file (whose whole
     * chunks are kept in place), to .dragonbackup-partial/, so it is not backed up as the file;
     * and writes what the zip held whole to the store's log.
     */
    private void partial(Source s, Path root, Path leaveOut, SnapshotCreator.Options opt, Map<String, Object> meta, String prefix)
            throws IOException {
        ImportSources.Partial part = partials.get(s.key);
        if (part == null) {
            return;
        }
        String archive = s.key.substring(Math.max(s.key.lastIndexOf('/'), s.key.lastIndexOf('\\')) + 1);
        List<String> whole = new ArrayList<>();
        for (String name : part.whole) {
            Path f = part.root.resolve(name).normalize();
            if (f.startsWith(root) && (leaveOut == null || !f.startsWith(leaveOut)) && !f.equals(root)) {
                whole.add(SourceScan.relative(root, f));
            }
        }
        String cut = null;
        if (part.cut != null) {
            Path f = part.root.resolve(part.cut).normalize();
            if (f.startsWith(root) && (leaveOut == null || !f.startsWith(leaveOut))) {
                cut = SourceScan.relative(root, f);
                if (part.cutRegion) {
                    opt.partialRegion = cut;
                    opt.lostChunks = part.lostChunks;
                } else if (Files.exists(f)) {
                    Path kept = root.resolve(Manifests.PARTIAL_FOLDER + cut);
                    Files.createDirectories(kept.getParent());
                    Files.move(f, kept);
                }
            }
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("reason", "cut-off zip");
        info.put("archive", archive);
        info.put("members_whole", (long) whole.size());
        info.put("member_cut", cut);
        if (cut != null) {
            info.put("member_cut_bytes_read", part.cutBytes);
            if (part.cutRegion) {
                info.put("member_cut_chunks_lost", part.lostChunks == null ? null : (long) part.lostChunks.size());
            } else {
                info.put("member_cut_kept_as", Manifests.PARTIAL_FOLDER + cut);
            }
        }
        meta.put(Manifests.PARTIAL_KEY, info);
        opt.partial = true;
        // Short, as the mods' list shows it whole; the source's label goes to the note.
        String label = opt.name;
        opt.name = "Partial: cut-off zip";
        meta.put("note", (label != null ? label + ": " : "") + archive + " cut off" + (cut != null ? " in " + cut : " between files"));
        warn(prefix + ": " + archive + " is cut off" + (cut != null ? " in " + cut : "") + "; " + whole.size()
                + " file(s) in it read whole. The snapshot is partial: what the zip lost is listed as in the snapshot"
                + " before, and restores refuse it unless --allow-partial", null);
        Collections.sort(whole);
        partialList = new LinkedHashMap<>();
        partialList.put("archive", archive);
        partialList.put("source", s.key);
        partialList.put("read_whole", whole);
        partialList.put("cut", cut);
        partialList.put("cut_bytes_read", cut != null ? part.cutBytes : null);
        if (cut != null && part.cutRegion) {
            List<Object> lost = new ArrayList<>();
            if (part.lostChunks != null) {
                for (int c : part.lostChunks) {
                    lost.add((c & 31) + "," + (c >> 5));
                }
            }
            partialList.put("cut_chunks_lost", part.lostChunks == null ? null : lost);
        }
    }

    /**
     * A world source that holds only the files changed since an earlier backup
     * (ChangedFilesOnly; --no-incremental: never): its snapshot is partial, as for a zip cut
     * off, so what it lacks is listed as in the snapshot before. Its files are whole, but such
     * backups do not record which files were deleted, so those are listed too.
     */
    private void joinChanged(BackupStore store, Source s, Path world, SnapshotCreator.Options opt, Map<String, Object> meta, String prefix)
            throws IOException {
        Integer before = null;
        for (int v : store.snapshotVersions()) {
            before = before == null || v > before ? Integer.valueOf(v) : before;
        }
        ChangedFilesOnly changed = incremental.contains(s.key) ? ChangedFilesOnly.asked() : ChangedFilesOnly.byName(s.key, s.isUrl());
        if (changed == null) {
            ChangedFilesOnly.Compared compared = loadWhole(store) ? ChangedFilesOnly.byContent(store, wholeVersion, whole, world) : null;
            changed = compared == null ? null : compared.found;
            if (changed == null) {
                if (compared != null && compared.regionsMissing * 2 > compared.regions) {
                    warn(prefix + ": " + compared.regionsMissing + " of the " + compared.regions + " region files of snapshot " + wholeVersion
                            + " are not in it. It is imported as the whole world, as it holds unchanged ones; if it is a backup of only the"
                            + " files that changed, import it with --incremental", null);
                }
                return;
            }
        }
        String archive = s.key.substring(Math.max(s.key.lastIndexOf('/'), s.key.lastIndexOf('\\')) + 1);
        List<String> held = new ArrayList<>();
        try (java.util.stream.Stream<Path> files = Files.walk(world)) {
            files.filter(Files::isRegularFile).forEach(f -> held.add(SourceScan.relative(world, f)));
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        Collections.sort(held);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("reason", Manifests.PARTIAL_INCREMENTAL);
        info.put("archive", archive);
        info.put("members_whole", (long) held.size());
        meta.put(Manifests.PARTIAL_KEY, info);
        opt.partial = true;
        String label = opt.name;
        opt.name = "Partial: incremental backup";
        meta.put("note", (label != null ? label + ": " : "") + archive + " holds only changed files"
                + (before == null ? "" : ", joined to snapshot " + before));
        warn(prefix + ": holds only the files that changed since an earlier backup (" + changed.because + "). "
                + (before == null ? "There is no snapshot before it to join it to, so its snapshot holds only those files."
                : "It is joined to snapshot " + before + ": the files it lacks are listed as they were there, also any deleted since.")
                + " The snapshot is partial, and restores refuse it unless --allow-partial"
                + (changed.before.isEmpty() ? " (--no-incremental imports it as a whole world)" : ""), null);
        List<String> gone = new ArrayList<>(changed.before);
        gone.removeAll(known);
        if (!gone.isEmpty()) {
            warn(prefix + ": " + gone.size() + " backup(s) it builds on are not imported, so files that changed only in them are as they"
                    + " were before: " + preview(gone), gone);
        }
        partialList = new LinkedHashMap<>();
        partialList.put("archive", archive);
        partialList.put("source", s.key);
        partialList.put("read_whole", held);
    }

    /** Loads the newest snapshot of a whole world (not a partial one), if it is not the one loaded; false if there is none. */
    private boolean loadWhole(BackupStore store) throws IOException {
        List<Integer> versions = new ArrayList<>(store.snapshotVersions());
        versions.sort(Collections.reverseOrder());
        for (int v : versions) {
            if (v == wholeVersion) {
                return true;
            }
            Map<String, Object> main = Manifests.loadMain(store, v);
            if (!Manifests.isPartial(main) && "world".equals(main.getOrDefault("snapshot_kind", "world"))) {
                whole = Manifests.load(store, v);
                wholeVersion = v;
                return true;
            }
        }
        return false;
    }

    /**
     * Writes what the zip of a partial snapshot held (partial) to
     * private/logs/partial-snapshot-&lt;number&gt;.json in the store: one file per snapshot, private
     * (it names the source), apart from the store's log.
     */
    private void writePartialList(BackupStore store, int version) throws IOException {
        if (partialList == null) {
            return;
        }
        Map<String, Object> list = partialList;
        partialList = null;
        list.put("snapshot", (long) version);
        Path file = store.root.resolve("private").resolve("logs").resolve("partial-snapshot-" + version + ".json");
        Files.createDirectories(file.getParent());
        Files.write(file, Json.write(list, true).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Log.info("Snapshot " + version + " is partial; what its zip held is listed in " + file.getFileName());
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
            public java.nio.file.FileVisitResult preVisitDirectory(Path d, java.nio.file.attribute.BasicFileAttributes attrs) {
                return ScanPolicy.warnsAgainstSharing(d) && !d.equals(dir) ? java.nio.file.FileVisitResult.SKIP_SUBTREE
                        : java.nio.file.FileVisitResult.CONTINUE;
            }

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
