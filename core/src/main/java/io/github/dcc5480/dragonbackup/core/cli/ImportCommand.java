package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.Restorer;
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
        final String label;
        Integer version;
        boolean validated;
        long sortTime;

        Source(String text) {
            this.text = text;
            this.key = ImportSources.isUrl(text) ? text : Paths.get(text).toAbsolutePath().normalize().toString();
            this.label = ImportSources.label(text);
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
        String worldPath = a.one("--world");
        String sort = a.one("--sort") == null ? "given" : a.one("--sort");
        if (sort.equals("last-played")) {
            for (Source s : sources) {
                if (s.isUrl()) {
                    throw new Main.UsageException("--sort last-played reads local sources only; list URLs oldest first");
                }
                s.sortTime = ImportSources.savedAtWithoutExtracting(Paths.get(s.key), worldPath);
            }
            sources.sort(Comparator.comparingLong(s -> s.sortTime));
        } else if (!sort.equals("given")) {
            throw new Main.UsageException("--sort must be given or last-played");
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
            say(String.format("Importing %d sources into %s%s", sources.size(), store,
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

                    double backupSeconds = 0;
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
                        opt.metadata = meta;
                        SnapshotCreator creator = new SnapshotCreator(backupStore, opt);
                        s.version = creator.create(world);
                        backupSeconds = seconds(t1);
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
                        Path restored = temp.resolve("restored");
                        ImportSources.deleteTree(restored);
                        Restorer.Result rr = new Restorer(backupStore, threads, Log::info).restore(s.version, restored, null);
                        List<String> problems = new ArrayList<>(rr.errors);
                        if (rr.ok()) {
                            problems.addAll(ImportSources.differences(world, restored, policy, 20));
                        }
                        ImportSources.deleteTree(restored);
                        restoreSeconds = seconds(t3);
                        if (!problems.isEmpty()) {
                            throw failure(prefix, "snapshot " + s.version + " does not restore exactly", problems, fetched, s);
                        }
                    }
                    Map<String, Object> mark = new LinkedHashMap<>();
                    mark.put("import_validated", Boolean.TRUE);
                    Main.updateMetadata(backupStore, s.version, mark);
                    s.validated = true;
                    previousSavedAt = savedAt;
                    imported++;
                    worldBytesTotal += worldBytes;

                    say(String.format("%s  saved %s  %s  %s%s%s  backup %.1f s  +%s  validate %.1f s%s  OK", prefix,
                            SHOWN_TIME.format(Instant.ofEpochMilli(savedAt)),
                            manifest.get("minecraft_version") == null ? "?" : manifest.get("minecraft_version"),
                            Main.human(worldBytes), s.isUrl() ? String.format("  download %.1f s", fetchSeconds) : "",
                            extracted != null ? String.format("  extract %.1f s", extractSeconds) : "",
                            backupSeconds, Main.human(added), validateSeconds,
                            restoreCheck ? String.format("  restore check %.1f s", restoreSeconds) : ""));
                    if (report != null) {
                        Map<String, Object> rec = new LinkedHashMap<>();
                        rec.put("index", (long) i);
                        rec.put("source", s.text);
                        rec.put("snapshot", (long) s.version);
                        rec.put("saved_at", savedAt);
                        rec.put("minecraft_version", manifest.get("minecraft_version"));
                        rec.put("world_bytes", worldBytes);
                        rec.put("added_bytes", added);
                        rec.put("download_s", s.isUrl() ? round(fetchSeconds) : null);
                        rec.put("extract_s", round(extractSeconds));
                        rec.put("backup_s", round(backupSeconds));
                        rec.put("validate_s", round(validateSeconds));
                        rec.put("restore_check_s", restoreCheck ? round(restoreSeconds) : null);
                        rec.put("ignored", new ArrayList<Object>(ignored));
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
            Verifier verifier = new Verifier(backupStore, threads);
            List<String> problems = new ArrayList<>();
            try {
                for (int v : backupStore.snapshotVersions()) {
                    Verifier.Result r = verifier.verify(v, true);
                    if (!r.valid()) {
                        for (Object m : r.missing) {
                            problems.add("snapshot " + v + " missing: " + m);
                        }
                        for (Object m : r.mismatches) {
                            problems.add("snapshot " + v + " damaged: " + m);
                        }
                    }
                }
            } finally {
                verifier.close();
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
        }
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
