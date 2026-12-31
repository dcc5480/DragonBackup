package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.snapshot.ChunkRange;
import io.github.dcc5480.dragonbackup.core.snapshot.ChunkRestorer;
import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.Restorer;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.snapshot.SnapshotCreator;
import io.github.dcc5480.dragonbackup.core.snapshot.SourceScan;
import io.github.dcc5480.dragonbackup.core.snapshot.Validator;
import io.github.dcc5480.dragonbackup.core.snapshot.Verifier;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.JarGroups;
import io.github.dcc5480.dragonbackup.core.util.Json;
import io.github.dcc5480.dragonbackup.core.store.MirrorSync;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.store.StoreRecovery;
import io.github.dcc5480.dragonbackup.core.store.StoreSize;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Log;
import io.github.dcc5480.dragonbackup.core.util.SpaceGuard;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Command-line interface: {@code java -jar dragonbackup.jar --store FOLDER <command> ...}.
 * Works on stores without running Minecraft (command-line.md).
 */
public final class Main {
    private final PrintStream out;
    private final PrintStream err;
    private boolean quiet;
    private Path storePath;
    /** The command being run, for the usage shown with an error. */
    private String command;
    private int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));

    private Main(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        Main m = new Main(out, err);
        int priority = Thread.currentThread().getPriority();  // --priority lowers it for this run only
        try {
            return m.dispatch(args);
        } catch (UsageException e) {
            err.println("Error: " + e.getMessage());
            err.println();
            String usage = m.command == null ? null : Help.usage(m.command);
            if (usage == null) {
                err.print(Help.overview());
            } else {
                err.print(usage);
                err.println("Run \"" + Help.program() + " help " + m.command + "\" for details.");
            }
            return 2;
        } catch (ChunkRestorer.RefusedException e) {
            err.println("Error: " + e.getMessage());
            return ChunkRestorer.REFUSED_EXIT_CODE;
        } catch (io.github.dcc5480.dragonbackup.core.util.SpaceGuard.LowSpace e) {
            err.println("Error: " + e.getMessage() + " (--keep-free 0 backs up anyway, if you accept that the disk may fill up.)");
            return 1;
        } catch (IOException | RuntimeException e) {
            err.println("Error: " + io.github.dcc5480.dragonbackup.core.util.DiskFull.message(e, m.storePath));
            if (System.getenv("DRAGONBACKUP_DEBUG") != null) {
                e.printStackTrace(err);
            }
            return 1;
        } finally {
            Thread.currentThread().setPriority(priority);
        }
    }

    /**
     * The Java thread priority --priority names. The engine's threads are all started from
     * the thread that runs the command, so they take its priority. Windows honors these
     * (below-normal: THREAD_PRIORITY_BELOW_NORMAL, lowest: THREAD_PRIORITY_LOWEST); Linux and
     * macOS ignore them, where the mods start the engine under nice instead.
     */
    static int threadPriority(String name) {
        if (name.equals("normal")) {
            return Thread.NORM_PRIORITY;
        } else if (name.equals("below-normal")) {
            return Thread.NORM_PRIORITY - 1;
        } else if (name.equals("lowest")) {
            return Thread.MIN_PRIORITY;
        }
        throw new UsageException("--priority is normal, below-normal or lowest, not " + name);
    }

    static final class UsageException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    /** Read access to parsed arguments. */
    interface ArgsView {
        String one(String name);

        List<String> all(String name);

        boolean flag(String name);

        List<String> positional();
    }

    /** Parsed arguments: positionals, flags and repeatable options. */
    private static final class Args implements ArgsView {
        final List<String> positional = new ArrayList<>();
        final Map<String, List<String>> options = new HashMap<>();

        public String one(String name) {
            List<String> v = options.get(name);
            return v == null ? null : v.get(v.size() - 1);
        }

        public List<String> all(String name) {
            List<String> v = options.get(name);
            return v == null ? new ArrayList<>() : v;
        }

        public boolean flag(String name) {
            return options.containsKey(name);
        }

        public List<String> positional() {
            return positional;
        }
    }

    private static final List<String> VALUE_OPTIONS = Arrays.asList(
            "--store", "--threads", "--name", "-n", "--diff-threshold", "--exclude", "--include", "--seconds",
            "--policy-file", "--game-folder", "--game-folder-store", "--game-folder-name", "--game-folder-exclude",
            "--game-folder-include", "--game-folder-policy-file", "--from", "--to", "--dimension",
            "--world-path", "--additional-world-path", "--store-path", "--restore-path", "--world-name", "--notify-failure-path",
            "--game-folder-path", "--game-folder-store-path", "--mod-loader",
            "--mod-version", "--mod-minecraft-version", "--progress-file", "--game-folder-output",
            "--source-path", "--dest-path", "--snapshot-kind", "--backup-policy-file", "--restore-policy-file", "--exclude-path",
            "--state-file", "--wait-pid", "--wait-lock", "--temp-base", "--path", "--sources-file", "--world", "--sort", "--report",
            "--game-folder-sources-file", "--note", "--initiated-by", "--initiated-by-name", "--initiated-by-uuid", "--snapshots",
            "--swap-into", "--keep-unchanged", "--private", "--game-folder-private", "--outside-links", "--rules", "--keep-free", "--copied-at", "--carried",
            "--mirror", "--check-every", "--check-store-every", "--priority");
    /**
     * Options without a value. Any other option is refused, so that a mistyped one (say
     * --keepfree 5GB) is not taken as a flag nothing reads. --validate is the mods' default.
     */
    private static final List<String> FLAG_OPTIONS = Arrays.asList(
            "--allow-partial", "--blocks", "--confirm", "--deep", "--defer-if-busy", "--disable-diffs", "--dry-run", "--force",
            "--full-validate", "--ignore-case", "--json", "--keep-cut-off", "--last-backup-rules", "--leave-copies", "--missing-snapshots", "--no-compact",
            "--no-game-folder", "--no-incremental", "--no-mirror", "--no-partial", "--no-related", "--no-validate", "--or-when-told", "--validate", "--quiet", "-q", "--random",
            "--read-all", "--regex", "--restore-check", "--restore-game-folder", "--skip-unreadable-sources", "--trust-times", "--undo", "--verbose", "-v",
            "--help", "-h", "--version");
    /** Options whose values become rules (ScanPolicy.commandPatternProblem). */
    private static final List<String> RULE_PATTERN_OPTIONS = Arrays.asList("--exclude", "--include", "--private",
            "--game-folder-exclude", "--game-folder-include", "--game-folder-private");
    /** Options taking every following value up to the next option ("-" and "" are values). */
    private static final List<String> LIST_OPTIONS = Arrays.asList("--game-folders", "--incremental");

    private static Args parse(List<String> argv) {
        Args a = new Args();
        for (int i = 0; i < argv.size(); i++) {
            String s = argv.get(i);
            String name = s;
            String value = null;
            if (s.startsWith("--") && s.contains("=")) {
                name = s.substring(0, s.indexOf('='));
                value = s.substring(s.indexOf('=') + 1);
            }
            if (LIST_OPTIONS.contains(s)) {
                List<String> values = a.options.computeIfAbsent(s, k -> new ArrayList<>());
                while (i + 1 < argv.size() && !isOption(argv.get(i + 1))) {
                    values.add(argv.get(++i));
                }
            } else if (VALUE_OPTIONS.contains(name)) {
                if (value == null) {
                    if (i + 1 >= argv.size()) {
                        throw new UsageException(name + " needs a value");
                    }
                    value = argv.get(++i);
                }
                String problem = RULE_PATTERN_OPTIONS.contains(name) ? ScanPolicy.commandPatternProblem(name, value) : null;
                if (problem != null) {
                    throw new UsageException(problem);
                }
                a.options.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            } else if (s.startsWith("-") && s.length() > 1 && !isNumber(s)) {
                if (!FLAG_OPTIONS.contains(s)) {
                    throw new UsageException("unknown option " + s + " (\"help COMMAND\" lists a command's options)");
                }
                a.options.computeIfAbsent(s, k -> new ArrayList<>());
            } else {
                a.positional.add(s);
            }
        }
        return a;
    }

    /** Options every command takes. */
    private static final List<String> COMMON_OPTIONS = Arrays.asList("--store", "-q", "--quiet", "--threads", "--priority", "-v", "--verbose");

    /** Options the mods pass to these commands (docs/mod-interface.md), which their help pages leave out. */
    private static final Map<String, List<String>> MODS_OPTIONS = new HashMap<>();

    static {
        MODS_OPTIONS.put("restore", Arrays.asList("--progress-file", "--swap-into", "--keep-unchanged", "--snapshot-kind", "--backup-policy-file",
                "--restore-policy-file", "--exclude-path"));
        MODS_OPTIONS.put("backup", Arrays.asList("--initiated-by", "--initiated-by-name", "--initiated-by-uuid"));
    }

    /**
     * Refuses an option another command has and this one does not read, which would otherwise do
     * nothing (backup --dry-run would back up). A command's help page lists the options it takes.
     */
    private void refuseOthersOptions(Args a) {
        if (Help.forMods(command)) {
            return;
        }
        String page = Help.page(command);
        List<String> forMods = MODS_OPTIONS.getOrDefault(command, Collections.<String>emptyList());
        for (String option : a.options.keySet()) {
            if (!COMMON_OPTIONS.contains(option) && !forMods.contains(option)
                    && !java.util.regex.Pattern.compile("(?<![\\w-])" + option + "(?![\\w-])").matcher(page).find()) {
                throw new UsageException(command + " has no option " + option + " (another command has)");
            }
        }
    }

    /** The version the jar was built as (its manifest), or "(not built as a jar)". */
    static String version() {
        String v = io.github.dcc5480.dragonbackup.core.util.Version.current();
        return v == null ? "(not built as a jar)" : v;
    }

    private static boolean isOption(String s) {
        return s.startsWith("-") && s.length() > 1 && !isNumber(s);
    }

    private static boolean isNumber(String s) {
        try {
            Long.parseLong(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private int dispatch(String[] argv) throws IOException {
        List<String> list = new ArrayList<>(Arrays.asList(argv));
        boolean help = list.contains("--help") || list.contains("-h");
        int commandIndex = -1;
        for (int i = 0; i < list.size(); i++) {
            String s = list.get(i);
            if (VALUE_OPTIONS.contains(s)) {
                i++;
                continue;
            }
            if (!s.startsWith("-")) {
                command = s;
                commandIndex = i;
                break;
            }
        }
        if (command == null && help) {
            out.print(Help.overview());
            return 0;
        }
        if (command == null && list.contains("--version")) {
            out.println("Dragon Backup " + version() + " (store format " + io.github.dcc5480.dragonbackup.core.store.BackupStore.STORE_FORMAT_VERSION + ")");
            return 0;
        }
        if (command == null) {
            throw new UsageException("no command given");
        }
        List<String> rest = new ArrayList<>(list.subList(0, commandIndex));
        rest.addAll(list.subList(commandIndex + 1, list.size()));
        if (command.equals("help")) {
            List<String> topics = parse(rest).positional;
            String topic = topics.isEmpty() ? null : topics.get(0);
            command = topic;
            if (topic != null && Help.page(topic) == null) {
                throw new UsageException("unknown command " + topic);
            }
            out.print(topic == null ? Help.overview() : Help.page(topic));
            return 0;
        }
        if (Help.page(command) == null) {
            String unknown = command;
            command = null;
            throw new UsageException("unknown command " + unknown);
        }
        if (help) {
            out.print(Help.page(command));
            return 0;
        }
        Args a = parse(rest);
        refuseOthersOptions(a);
        quiet = a.flag("-q") || a.flag("--quiet");
        if (a.one("--threads") != null) {
            threads = Math.max(1, Integer.parseInt(a.one("--threads")));
        }
        if (a.one("--priority") != null) {
            Thread.currentThread().setPriority(threadPriority(a.one("--priority")));
        }
        storePath = Paths.get(a.one("--store") != null ? a.one("--store") : "dragon_backups").toAbsolutePath().normalize();
        if (READ_COMMANDS.contains(command)) {
            requireStore(storePath);
            noteCutShortEdit();
            if (!command.equals("recover")) {
                noteMissingSnapshots();
            }
        }
        if (EDIT_COMMANDS.contains(command)) {
            noteEditingAMirror();
        }
        Log.commandLine(version(), command, argv);
        if (LOGGED_COMMANDS.contains(command)) {
            Log.setupIfPresent(storePath, command);
        }
        ModCommands mod = new ModCommands(out, err, quiet, threads);
        int code = run(a, mod);
        if (code == 0 && EDIT_COMMANDS.contains(command) && !a.flag("--dry-run") && !a.flag("--no-mirror")) {
            syncMirrorsAfterEdit(a.all("--mirror"), a.flag("--json") ? err : out);
        }
        return code;
    }

    /** Commands that edit a store: the mirrors given (--mirror) and those its game's settings list are synced after them. */
    private static final List<String> EDIT_COMMANDS = Arrays.asList("remove", "move-private", "move-main", "apply-private-rules",
            "rewrite", "delete");

    /**
     * After an edit: each mirror given (--mirror DIR, laid out as for backup --mirror) and each
     * that the settings of the store's game list (store.GameMirrors; only one that exists: a new
     * one is made by the next backup) brought up to date, as the next backup would, so that what
     * the edit erased does not stay in them until then. One that cannot be is a warning; the
     * edit itself is done.
     */
    private void syncMirrorsAfterEdit(List<String> dirs, PrintStream info) {
        List<Path> mirrors = new ArrayList<>();
        boolean environment = isEnvironmentStore(storePath);
        for (String dir : dirs) {
            Path folder = Paths.get(dir).toAbsolutePath().normalize();
            mirrors.add(environment ? PrivateData.gameFolders(folder).resolve(storePath.getFileName().toString())
                    : folder.resolve(storePath.getFileName().toString()));
        }
        io.github.dcc5480.dragonbackup.core.store.GameMirrors.Found found = io.github.dcc5480.dragonbackup.core.store.GameMirrors.find(storePath);
        if (found != null) {
            for (Path mirror : found.mirrors) {
                if (mirrors.contains(mirror)) {
                    continue;
                }
                if (Files.isRegularFile(mirror.resolve(BackupStore.DB_FILENAME))) {
                    mirrors.add(mirror);
                } else if (!quiet) {
                    info.println("Mirror " + mirror + " (from " + found.settings + ") is not there yet: the next backup makes it");
                }
            }
        }
        for (Path mirror : mirrors) {
            Map<String, Object> m = syncMirror(storePath, mirror, 0, threads, "the edit itself is done", null, false);
            if (Boolean.TRUE.equals(m.get("ok"))) {
                if (!quiet) {
                    info.println("Mirror " + mirror + ": " + m.get("message"));
                }
            } else {
                err.println("Warning: mirror " + mirror + " not updated: " + m.get("message"));
            }
            for (String key : new String[]{"storeDamaged", "storeMissing"}) {
                if (m.containsKey(key)) {
                    err.println("Warning: mirror " + mirror + ": " + m.get(key));
                }
            }
        }
    }

    /** Whether a store holds a game folder's backups (its latest snapshot's kind), as backup --mirror places those in _gamefolders/. */
    private static boolean isEnvironmentStore(Path root) {
        try (BackupStore store = BackupStore.openReadOnly(root)) {
            java.util.TreeMap<Integer, Path> manifests = store.manifestFiles();
            if (!manifests.isEmpty()) {
                return "environment".equals(io.github.dcc5480.dragonbackup.core.snapshot.Manifests.loadMain(store, manifests.lastKey())
                        .get("snapshot_kind"));
            }
        } catch (IOException | RuntimeException e) {
            // unreadable: as its folder says
        }
        return PrivateData.isGameFolders(root.getParent());
    }

    /**
     * Says, before an edit of a mirror (a store a sync writes: MirrorSync.OF_KEY), that the
     * next sync from its store makes it the same as that store again, undoing the edit.
     */
    private void noteEditingAMirror() {
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            if (store.meta(MirrorSync.OF_KEY) != null) {
                err.println("Warning: this store is a mirror: the next sync from the store it mirrors makes it the same as"
                        + " that store again, undoing this edit. Edit the store instead (its mirrors follow), or, to keep this"
                        + " one apart from it, back up into it first: it is then a store of its own.");
            }
        } catch (IOException | RuntimeException e) {
            // a store that cannot be opened: the command says why
        }
    }

    private int run(Args a, ModCommands mod) throws IOException {
        switch (command) {
            case "mod-backup":
                return mod.modBackup(a);
            case "mod-backup-game-folder":
                return mod.modBackupEnvironment(a);
            case "mod-mirror":
                return mod.modMirror(a);
            case "snapshot-counts":
                return mod.snapshotCounts(a, storePath);
            case "restore-files":
                return mod.restoreFiles(a, storePath);
            case "restore-preserve-ignored":
                return mod.restorePreserveIgnored(a);
            case "complete-restore-swap":
                return mod.completeRestoreSwap(a);
            case "prune":
                return mod.prune(a, storePath);
            case "advance-tempcopy-queue":
                return mod.advanceTempcopyQueue(a, storePath);
            case "estimate-size":
                return mod.estimateSize(a);
            case "backup":
                return backup(a);
            case "restore":
                return mod.restore(a, storePath);
            case "import":
                return new ImportCommand(out, err, quiet, threads).run(a, storePath);
            case "restore-chunks":
                return restoreChunks(a);
            case "verify":
                return verify(a);
            case "recover":
                return recover(a);
            case "validate":
                return validate(a);
            case "list":
                return a.flag("--json") ? listJson(a) : list(a);
            case "info":
                return info(a);
            case "note":
                return note(a);
            case "stats":
                return stats();
            case "find":
                return find(a);
            case "remove":
                return remove(a);
            case "move-private":
                return move(a, true);
            case "move-main":
                return move(a, false);
            case "apply-private-rules":
                return applyPrivateRules(a);
            case "rewrite":
                return rewrite(a);
            case "delete":
                return delete(a);
            case "recompress-jars":
                return recompressJars(a);
            default:
                throw new UsageException("unknown command " + command);
        }
    }

    /**
     * Commands the store's log names though they write nothing else there (the others set it up
     * themselves; list, info, stats, find and snapshot-counts, which the mods run at any time, are in no log).
     */
    private static final List<String> LOGGED_COMMANDS = Arrays.asList("note", "verify", "validate", "restore-files", "restore-chunks",
            "recompress-jars", "recover");

    /** Commands that only read a store: they say if an edit of it was cut short, which they leave to the next backup or edit. */
    private static final List<String> READ_ONLY_COMMANDS = Arrays.asList("list", "info", "stats", "verify", "validate", "restore",
            "restore-files", "restore-chunks", "find");

    /**
     * Says, before a command that only reads the store, that an edit of it was cut short:
     * the store is consistent and restores, but what the edit was to erase may still be there
     * until the next backup or edit finishes it (edit.UnfinishedEdit).
     */
    private void noteCutShortEdit() {
        if (!READ_ONLY_COMMANDS.contains(command)) {
            return;
        }
        Map<String, Object> edit = io.github.dcc5480.dragonbackup.core.edit.UnfinishedEdit.read(storePath);
        if (edit != null) {
            err.println("Note: " + io.github.dcc5480.dragonbackup.core.edit.UnfinishedEdit.describe(edit) + " of this store was cut short."
                    + " Every snapshot it lists restores, but the edit is only part done (what it was to erase or change may still be"
                    + " there): the next backup, or the next edit, finishes it.");
        }
    }

    /**
     * Says, before any command on an existing store, that snapshots it holds have lost their
     * manifests (BackupStore.missingSnapshots): what they hold is still in the store, and
     * edits refuse to run until they are back or given up (edit.EditGuard).
     */
    private void noteMissingSnapshots() {
        if (!Files.isRegularFile(storePath.resolve(BackupStore.DB_FILENAME))) {
            return;
        }
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            String missing = io.github.dcc5480.dragonbackup.core.edit.EditGuard.missing(store, java.util.Collections.<Integer>emptySet());
            if (missing != null) {
                err.println("Warning: " + missing + ".");
            }
        } catch (IOException | RuntimeException e) {
            // a store that cannot be opened: the command says why
        }
    }

    /** Commands that read or edit an existing store: they must not create one where there is none. */
    private static final List<String> READ_COMMANDS = Arrays.asList("list", "info", "note", "stats", "verify", "validate", "restore",
            "restore-files", "restore-chunks", "snapshot-counts", "find", "remove", "move-private", "move-main", "apply-private-rules", "rewrite", "delete",
            "recover", "recompress-jars");

    /** Refuses a path that holds no store, naming the stores below it (such as dragon_backups/). */
    static void requireStore(Path path) throws IOException {
        if (Files.isRegularFile(path.resolve(BackupStore.DB_FILENAME))) {
            return;
        }
        List<Path> stores = new ArrayList<>();
        if (Files.isDirectory(path)) {
            List<Path> candidates = new ArrayList<>();
            try (java.util.stream.Stream<Path> children = Files.list(path)) {
                children.sorted().forEach(candidates::add);
            }
            Path environments = path.resolve(PrivateData.GAME_FOLDERS);
            if (Files.isDirectory(environments)) {
                try (java.util.stream.Stream<Path> children = Files.list(environments)) {
                    children.sorted().forEach(candidates::add);
                }
            }
            for (Path candidate : candidates) {
                if (Files.isRegularFile(candidate.resolve(BackupStore.DB_FILENAME))) {
                    stores.add(candidate);
                }
            }
        }
        StringBuilder message = new StringBuilder("no backup store in " + path + " (a store is a folder holding "
                + BackupStore.DB_FILENAME + ")");
        if (stores.isEmpty()) {
            message.append("; choose one with --store (the mods keep one per world in dragon_backups/<world>)");
        } else {
            message.append("; these folders in it are stores, choose one with --store:");
            for (Path store : stores.subList(0, Math.min(stores.size(), 20))) {
                message.append("\n  ").append(store);
            }
            if (stores.size() > 20) {
                message.append("\n  ... and ").append(stores.size() - 20).append(" more");
            }
        }
        throw new UsageException(message.toString());
    }

    private void log(String s) {
        if (!quiet) {
            err.println(s);
        }
    }

    private int snapshotArg(Args a, int index, BackupStore store) {
        if (a.positional.size() <= index) {
            throw new UsageException("missing snapshot version");
        }
        String s = a.positional.get(index);
        if (s.equals("latest")) {
            List<Integer> versions = store.snapshotVersions();
            if (versions.isEmpty()) {
                throw new UsageException("the store has no snapshots");
            }
            return versions.get(versions.size() - 1);
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new UsageException("invalid snapshot version " + s);
        }
    }

    // ------------------------------------------------------------------------------
    // backup
    // ------------------------------------------------------------------------------

    static String sanitizeStoreName(String name) {
        StringBuilder sb = new StringBuilder();
        for (char c : name.trim().toCharArray()) {
            sb.append(Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.' ? c : '_');
        }
        return sb.length() == 0 ? "gamefolder" : sb.toString();
    }

    /**
     * --keep-free SIZE: the space a backup keeps free on the store's disk (SpaceGuard): bytes,
     * or with KB, MB, GB or TB; "auto" (the default) for 1 GB or a tenth of what is backed up,
     * whichever is more; 0 for none.
     */
    static Long keepFree(ArgsView a) {
        String value = a.one("--keep-free");
        if (value == null || value.equalsIgnoreCase("auto")) {
            return SnapshotCreator.AUTO_KEEP_FREE;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)\\s*(\\d+(?:\\.\\d+)?)\\s*([KMGT]?)B?\\s*").matcher(value);
        if (!m.matches()) {
            throw new UsageException("--keep-free takes a size such as 2GB or 500MB, auto, or 0 (not " + value + ")");
        }
        long bytes = (long) (Double.parseDouble(m.group(1)) * Math.pow(1000, " KMGT".indexOf(m.group(2).toUpperCase(java.util.Locale.ROOT))));  // "" -> 0
        return bytes > 0 ? bytes : null;
    }

    /**
     * --from X,Z --to X,Z [--blocks] [--dimension D]: the chunks of a chunk range backup, or
     * null. The dimension is found as restore-chunks finds it, in the store's latest snapshot
     * or else in the world folder.
     */
    static ChunkRange chunkRangeArgs(ArgsView a, BackupStore store, Path world) throws IOException {
        if (a.one("--from") == null && a.one("--to") == null) {
            return null;
        }
        if (a.one("--from") == null || a.one("--to") == null) {
            throw new UsageException("--from and --to go together");
        }
        int[] c1 = corner(a.one("--from"));
        int[] c2 = corner(a.one("--to"));
        if (a.flag("--blocks")) {
            c1 = new int[]{c1[0] >> 4, c1[1] >> 4};
            c2 = new int[]{c2[0] >> 4, c2[1] >> 4};
        }
        List<Integer> versions = store.snapshotVersions();
        Map<String, Object> regions = versions.isEmpty() ? new LinkedHashMap<>()
                : ChunkRestorer.allRegions(store, Manifests.load(store, versions.get(versions.size() - 1)));
        String dimension = a.one("--dimension") != null ? a.one("--dimension") : "overworld";
        try {
            return new ChunkRange(ChunkRestorer.resolveRegionDir(regions, world, dimension), c1[0], c1[1], c2[0], c2[1]);
        } catch (IllegalArgumentException e) {
            throw new UsageException(e.getMessage());
        }
    }

    private int backup(Args a) throws IOException {
        if (a.positional.isEmpty()) {
            throw new UsageException("backup needs a world directory");
        }
        Path world = Paths.get(a.positional.get(0)).toRealPath();
        boolean noEnvironment = a.flag("--no-game-folder");
        if (a.one("--from") != null && a.one("--game-folder") != null) {
            throw new UsageException("a chunk range backup (--from, --to) backs up no game folder");
        }
        if ((a.one("--from") == null) != (a.one("--to") == null)) {
            throw new UsageException("--from and --to go together");
        }
        if (a.one("--from") != null) {
            noEnvironment = true;
        }
        Path environment = a.one("--game-folder") == null ? null : Paths.get(a.one("--game-folder"));
        if (!noEnvironment && environment == null) {
            throw new UsageException("--game-folder is required unless --no-game-folder is set");
        }
        if (environment != null) {
            if (!Files.exists(environment)) {
                throw new IOException("game folder path does not exist: " + environment);
            }
            environment = environment.toRealPath();
            if (environment.equals(world)) {
                throw new IOException("game folder path must be separate from the world path");
            }
        }
        SnapshotCreator.Options base = new SnapshotCreator.Options();
        base.enableDiffs = !a.flag("--disable-diffs");
        base.keepFree = keepFree(a);
        base.readAll = a.flag("--read-all");
        base.keepCutOff = a.flag("--keep-cut-off");
        if (a.one("--diff-threshold") != null) {
            base.diffThreshold = Double.parseDouble(a.one("--diff-threshold"));
        }
        String name = a.one("--name") != null ? a.one("--name") : a.one("-n");
        boolean open = OpenWorld.in(world) != null;
        if (open) {
            log("Note: Minecraft has this world open. The backup is good only if nothing is saved meanwhile: use save-off and"
                    + " save-all flush first, and save-on after.");
        }
        Files.createDirectories(storePath);
        Path storeReal = storePath.toRealPath();
        Log.setup(storeReal, "backup");
        Map<String, Object> logArgs = new LinkedHashMap<>();
        logArgs.put("world", world);
        logArgs.put("store", storeReal);
        Log.commandStart("backup", logArgs);

        Integer environmentVersion = null;
        Path environmentStorePath = null;
        String environmentName = null;
        BackupStore environmentStore = null;
        TerminalProgress meter = TerminalProgress.start(err, quiet, "Backing up");
        try (BackupStore store = BackupStore.open(storeReal)) {
            if (environment != null) {
                environmentName = a.one("--game-folder-name") != null ? a.one("--game-folder-name") : environment.getFileName().toString();
                environmentStorePath = a.one("--game-folder-store") != null
                        ? Paths.get(a.one("--game-folder-store")).toAbsolutePath().normalize()
                        : PrivateData.gameFolders(storeReal.getParent()).resolve(sanitizeStoreName(environmentName));
                if (environmentStorePath.equals(storeReal)) {
                    throw new IOException("game folder store must be separate from the world store");
                }
                environmentStore = BackupStore.open(environmentStorePath);
                List<Path> excludes = new ArrayList<>();
                excludes.add(world);
                excludes.add(storeReal);
                ScanPolicy envPolicy = ScanPolicy.build(environment, ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS,
                        environmentStorePath, a.all("--game-folder-exclude"), a.all("--game-folder-include"),
                        a.all("--game-folder-private"), a.one("--game-folder-policy-file") == null ? null : Paths.get(a.one("--game-folder-policy-file")), excludes);
                SnapshotCreator.Options env = copy(base);
                env.snapshotKind = "environment";
                env.name = name;
                env.worldName = environmentName;
                env.policy = envPolicy;
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("environment_root", environment.toString());
                meta.put("environment_store", environmentStorePath.toString());
                meta.put("linked_environment_name", environmentName);
                meta.put("policy_files", pathStrings(envPolicy.policyFiles));
                meta.put("policy_patterns", new ArrayList<>(envPolicy.patterns));
                meta.put("linked_world_store", storeReal.toString());
                meta.put("linked_world_root", world.toString());
                meta.putAll(ModCommands.requestMetadata(a));
                env.metadata = meta;
                if (meter != null) {
                    env.scan = SourceScan.scan(environment, true, envPolicy);
                    meter.addTotal(env.scan.regionFiles.size() + env.scan.otherFiles.size(), env.scan.bytes());
                    env.onRegionProcessed = meter.item();
                    env.onFileProcessed = meter.item();
                }
                SnapshotCreator envCreator = new SnapshotCreator(environmentStore, env);
                environmentVersion = envCreator.create(environment);
                log("Game folder snapshot version " + environmentVersion + " (" + environmentStorePath + ")");
                for (String warning : envCreator.warnings) {
                    err.println("Warning: game folder: " + warning);
                }
            }
            ScanPolicy worldPolicy = ScanPolicy.build(world, ScanPolicy.DEFAULT_WORLD_PATTERNS, storeReal,
                    a.all("--exclude"), a.all("--include"), a.all("--private"),
                    a.one("--policy-file") == null ? null : Paths.get(a.one("--policy-file")), null);
            SnapshotCreator.Options opt = copy(base);
            opt.name = name;
            opt.policy = worldPolicy;
            opt.minecraftInfoPath = world;
            opt.range = chunkRangeArgs(a, store, world);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("linked_environment_snapshot_version", environmentVersion == null ? null : (long) (int) environmentVersion);
            meta.put("linked_environment_store", environmentStorePath == null ? null : environmentStorePath.toString());
            meta.put("linked_environment_root", environment == null ? null : environment.toString());
            meta.put("linked_environment_name", environmentName);
            meta.put("policy_files", pathStrings(worldPolicy.policyFiles));
            meta.put("policy_patterns", new ArrayList<>(worldPolicy.patterns));
            meta.put("world_root", world.toString());
            meta.putAll(ModCommands.requestMetadata(a));
            opt.metadata = meta;
            opt.log = this::log;
            if (meter != null) {
                opt.scan = SourceScan.scan(world, true, worldPolicy);
                meter.addTotal(opt.scan.regionFiles.size() + opt.scan.otherFiles.size(), opt.scan.bytes());
                opt.onRegionProcessed = meter.item();
                opt.onFileProcessed = meter.item();
            }
            SnapshotCreator creator = new SnapshotCreator(store, opt);
            int version = creator.create(world);
            if (meter != null) {
                meter.finish();
            }
            if (!open && OpenWorld.in(world) != null) {
                err.println("Warning: Minecraft opened this world while it was being backed up, so this backup may hold some files from"
                        + " before a save and some from after it. Back it up again.");
            }
            for (String warning : creator.warnings) {
                err.println("Warning: " + warning);
            }
            if (environmentStore != null) {
                Map<String, Object> updates = new LinkedHashMap<>();
                updates.put("linked_world_snapshot_version", (long) version);
                updates.put("linked_world_name", world.getFileName().toString());
                updateMetadata(environmentStore, environmentVersion, updates);
            }
            printSummary(store, version);
            if (!quiet) {
                out.println("Snapshot version: " + version);
            }
            for (Map<String, Object> m : syncMirrors(a.all("--mirror"), store.root, environmentStore == null ? null : environmentStore.root,
                    0, 1, creator.keptFree, base.keepFree != null && base.keepFree == SnapshotCreator.AUTO_KEEP_FREE)) {
                if (Boolean.TRUE.equals(m.get("ok"))) {
                    if (!quiet) {
                        out.println("Mirror " + m.get("path") + ": " + m.get("message"));
                    }
                } else {
                    err.println("Warning: mirror " + m.get("path") + " not updated: " + m.get("message"));
                }
                if (m.containsKey("storeDamaged")) {
                    err.println("Warning: mirror " + m.get("path") + ": " + m.get("storeDamaged"));
                }
                if (m.containsKey("storeMissing")) {
                    err.println("Warning: mirror " + m.get("path") + ": " + m.get("storeMissing"));
                }
            }
            Log.commandEnd("backup", true, Collections.singletonMap("version", version));
            return 0;
        } finally {
            if (meter != null) {
                meter.finish();
            }
            if (environmentStore != null) {
                environmentStore.close();
            }
        }
    }

    /**
     * Brings the mirrors of a backup's stores up to date (MirrorSync): in each folder of dirs,
     * the world store's at DIR/<its folder name> and the game folder store's (if any) at
     * DIR/_gamefolders/<its folder name>, as in the backup folder (store null: a game folder
     * backup alone). Secondary to the backup: a mirror that cannot be synced is reported, not
     * thrown, and the next backup syncs it again.
     * Returns one {path, ok, message} per mirror, each also logged.
     *
     * <p>Then each mirror synced gets a slice of its rolling check (MirrorCheck: a
     * checkEvery-th of it each time, so all of it once every checkEvery syncs, as verify all
     * --deep checks a store; 0: never), with threads. What the slice checked is "checked" in its result, damage it found
     * "damaged", and "verified" says how a pass that ended went.
     *
     * <p>keepFree: the bytes a sync keeps free on the mirror's drive (null: none), or
     * SnapshotCreator.AUTO_KEEP_FREE for SpaceGuard.reserveFor what the store last backed up;
     * automatic: it was not given but worked out that way (as the message says).
     */
    static List<Map<String, Object>> syncMirrors(List<String> dirs, Path store, Path environmentStore,
                                                 int checkEvery, int threads, Long keepFree, boolean automatic) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String dir : dirs) {
            if (store != null) {
                out.add(syncMirror(store, mirrorOf(dir, store, false), checkEvery, threads,
                        "the backup itself is done", keepFree, automatic));
            }
            if (environmentStore != null) {
                out.add(syncMirror(environmentStore, mirrorOf(dir, environmentStore, true),
                        checkEvery, threads, "the backup itself is done", keepFree, automatic));
            }
        }
        return out;
    }

    /** Where a store's mirror is in a mirror folder. */
    static Path mirrorOf(String folder, Path store, boolean environment) {
        Path mirrors = Paths.get(folder).toAbsolutePath().normalize();
        return (environment ? PrivateData.gameFolders(mirrors) : mirrors).resolve(store.getFileName().toString());
    }

    private static Map<String, Object> syncMirror(Path store, Path mirror, int checkEvery, int threads, String done,
                                                  Long keepFree, boolean automatic) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", mirror.toString());
        try {
            long started = System.nanoTime();
            MirrorSync.Result r = MirrorSync.sync(store, mirror, Main::storeRowProblem, keepFree == null ? null
                    : SpaceGuard.forMirror(mirror, keepFree == SnapshotCreator.AUTO_KEEP_FREE ? SpaceGuard.reserveFor(lastSourceSize(store)) : keepFree,
                            automatic));
            m.put("ok", true);
            m.put("message", r + String.format(Locale.ROOT, " (%.1f s)", (System.nanoTime() - started) / 1e9));
            Log.info("Mirror " + mirror + ": " + m.get("message"));
            if (!r.storeDamaged.isEmpty()) {
                m.put("storeDamaged", "the store " + store + " is damaged: " + r.storeDamaged.size() + " stored version"
                        + (r.storeDamaged.size() == 1 ? "" : "s") + " fail their recorded hash (" + r.storeDamaged.get(0)
                        + (r.storeDamaged.size() > 1 ? "; and more" : "") + "); the mirror keeps its sound copies (see verify all --deep on"
                        + " the store; restore from the mirror, or use the mirror in its place)");
                Log.warning("Mirror " + mirror + ": " + m.get("storeDamaged"));
            }
            if (!r.missingKept.isEmpty()) {
                m.put("storeMissing", "the store " + store + " is missing " + String.join(" and ", r.missingKept) + " (their manifests are"
                        + " gone, though Dragon Backup never deleted them): the mirror keeps its copies of their files; copy them back"
                        + " into the store's snapshots/ folder (or private/store/snapshots/), or see recover --missing-snapshots");
                Log.warning("Mirror " + mirror + ": " + m.get("storeMissing"));
            }
        } catch (IOException | RuntimeException e) {
            m.put("ok", false);
            m.put("message", e.getMessage() + " (" + done + "; the next backup brings the mirror up to date)");
            Log.warning("Mirror " + mirror + " not updated: " + m.get("message"));
            return m;
        }
        if (checkEvery > 0) {
            try {
                MirrorCheck.Outcome c = MirrorCheck.run(store, mirror, checkEvery, threads);
                if (c != null) {
                    List<String> fileNotes = c.fileNotes;
                    if (!fileNotes.isEmpty()) {
                        m.put("files", fileNotes.size() + " file" + (fileNotes.size() == 1 ? "" : "s") + " differed from the store's: "
                                + String.join("; ", fileNotes.subList(0, Math.min(3, fileNotes.size()))) + (fileNotes.size() > 3 ? "; and more" : ""));
                        Log.warning("Mirror " + mirror + ": " + m.get("files"));
                    }
                    if (c.checked != null) {
                        m.put("checked", c.checked);
                        Log.info("Mirror " + mirror + ": " + c.checked);
                    }
                    if (c.verified != null) {
                        m.put("verified", c.verified);
                    }
                    List<String> problems = c.problems;
                    if (!problems.isEmpty()) {
                        String verdict = problems.remove(problems.size() - 1);
                        m.put("damaged", problems.size() + " stored version" + (problems.size() == 1 ? "" : "s")
                                + " damaged or missing (" + problems.get(0)
                                + (problems.size() > 1 ? "; and more" : "") + "): " + verdict);
                        Log.warning("Mirror " + mirror + " is damaged: " + m.get("damaged"));
                    } else if (Boolean.TRUE.equals(c.verified)) {
                        Log.info("Mirror " + mirror + " verified: every stored version checked in the last pass, none damaged or missing");
                    }
                }
            } catch (IOException | RuntimeException e) {
                Log.warning("Mirror " + mirror + " could not be checked: " + e.getMessage());  // checked again next time
            }
        }
        return m;
    }

    /** The size of what the store's newest snapshot backed up, as the mods record it; 0 if not recorded. */
    private static long lastSourceSize(Path root) {
        try (BackupStore store = BackupStore.openReadOnly(root)) {
            List<Integer> versions = store.snapshotVersions();
            Object metadata = versions.isEmpty() ? null : Manifests.loadMain(store, versions.get(versions.size() - 1)).get("metadata");
            Object size = metadata instanceof Map ? ((Map<?, ?>) metadata).get("source_size") : null;
            return size instanceof Number ? ((Number) size).longValue() : 0;
        } catch (IOException | RuntimeException e) {
            return 0;  // its manifest is damaged: the mirror is brought up to date all the same
        }
    }

    /**
     * MirrorSync.RowCheck: a chunk or file version the store changed in place, checked as
     * verify --deep checks it, before a sync copies it over the mirror's (other tables record
     * no hash: null).
     */
    private static String storeRowProblem(BackupStore store, String table, Map<String, Object> row) {
        try {
            if (table.equals("chunks")) {
                String region = (String) row.get("region_path");
                if (region == null) {
                    return null;  // a region the comparison copies too
                }
                String problem = Verifier.chunkVersionProblem(store, region, ((Number) row.get("cx")).intValue(),
                        ((Number) row.get("cz")).intValue(), ((Number) row.get("version")).intValue());
                return problem == null ? null : "chunk " + region + ":" + row.get("cx") + "," + row.get("cz") + " v" + row.get("version") + ": " + problem;
            }
            if (table.equals("files")) {
                String path = String.valueOf(row.get("path"));
                String problem = Verifier.fileVersionProblem(store, path, ((Number) row.get("version")).intValue());
                return problem == null ? null : "file " + path + " v" + row.get("version") + ": " + problem;
            }
            if (table.equals("jar_groups")) {
                return JarGroups.rowHash((byte[]) row.get("meta"), (byte[]) row.get("data")) == ((Number) row.get("hash")).longValue() ? null
                        : "jar group " + row.get("id") + ": does not match its recorded hash";
            }
        } catch (RuntimeException e) {
            return null;  // not checkable: copied, as before
        }
        return null;
    }

    private static List<Object> pathStrings(List<Path> paths) {
        List<Object> out = new ArrayList<>();
        for (Path p : paths) {
            out.add(p.toString());
        }
        return out;
    }

    private SnapshotCreator.Options copy(SnapshotCreator.Options base) {
        SnapshotCreator.Options o = new SnapshotCreator.Options();
        o.enableDiffs = base.enableDiffs;
        o.diffThreshold = base.diffThreshold;
        o.keepFree = base.keepFree;
        o.readAll = base.readAll;
        o.keepCutOff = base.keepCutOff;
        o.threads = threads;
        o.log = this::log;
        return o;
    }

    /**
     * After recompression changed the store's size: the latest snapshot's recorded store size
     * (StoreSize.KEY in its stats) is set to what the store takes now, under the store's write
     * lock (left as it was if a backup or an edit holds it: the next backup records it anyway).
     */
    @SuppressWarnings("unchecked")
    static void recordStoreSize(BackupStore store) throws IOException {
        try (java.io.Closeable lock = store.writeLock(false)) {
            if (lock == null) {
                return;
            }
            java.util.TreeMap<Integer, Path> manifests = store.manifestFiles();
            if (manifests.isEmpty()) {
                return;
            }
            int version = manifests.lastKey();
            Map<String, Object> manifest = Manifests.loadMain(store, version);
            if (!(manifest.get("stats") instanceof Map)) {
                return;
            }
            Map<String, Object> stats = (Map<String, Object>) manifest.get("stats");
            long before = Files.size(manifests.get(version));
            stats.put(StoreSize.KEY, StoreSize.total(store));
            long main = Manifests.mainSize(store, manifest);
            stats.put(StoreSize.KEY, ((Number) stats.get(StoreSize.KEY)).longValue() + main - before);
            Manifests.writeMain(store, manifests.get(version), manifest);
        }
    }

    /** Adds to a snapshot's metadata, once no other backup or edit holds the store's write lock (it may rewrite the manifest). */
    @SuppressWarnings("unchecked")
    static void updateMetadata(BackupStore store, int version, Map<String, Object> updates) throws IOException {
        try (java.io.Closeable lock = store.writeLock(true)) {
            Path path = store.manifestPath(version);
            Map<String, Object> manifest = Manifests.loadMain(store, version);
            Object meta = manifest.get("metadata");
            Map<String, Object> metadata = meta instanceof Map ? (Map<String, Object>) meta : new LinkedHashMap<>();
            metadata.putAll(updates);
            manifest.put("metadata", metadata);
            Manifests.writeMain(store, path, manifest);
        }
    }

    @SuppressWarnings("unchecked")
    private void printSummary(BackupStore store, int version) throws IOException {
        if (quiet) {
            return;
        }
        Map<String, Object> m = Manifests.loadMain(store, version);
        Map<String, Object> s = (Map<String, Object>) m.get("stats");
        err.println(String.format("Snapshot %d: %s chunks (%s added, %s updated, %s diff, %s re-saved, %s unchanged), %s files (%s added, %s updated, %s diff, %s unchanged), %.2fs",
                version, s.get("total_chunks"), s.get("added_chunks"), s.get("updated_chunks"), s.get("diff_chunks"),
                s.getOrDefault("resaved_chunks", 0L), s.get("unchanged_chunks"),
                s.get("total_files"), s.get("added_files"), s.get("updated_files"), s.get("diff_files"), s.get("unchanged_files"),
                ((Number) s.get("snapshot_total_time_sec")).doubleValue()));
    }

    // ------------------------------------------------------------------------------
    // restore / restore-chunks
    // ------------------------------------------------------------------------------

    static int[] corner(String s) {
        String[] parts = s.split(",");
        if (parts.length != 2) {
            throw new UsageException("corner must be X,Z: " + s);
        }
        return new int[]{Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
    }

    private int restoreChunks(Args a) throws IOException {
        java.io.Closeable held = null;  // the world, against the game and other restores
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            int version = snapshotArg(a, 0, store);
            if (a.positional.size() < 2) {
                throw new UsageException("restore-chunks needs a world directory");
            }
            if (a.one("--from") == null || a.one("--to") == null) {
                throw new UsageException("--from and --to are required");
            }
            Path world = Paths.get(a.positional.get(1)).toAbsolutePath().normalize();
            held = a.flag("--dry-run") ? null : OpenWorld.hold(world);
            int[] c1 = corner(a.one("--from"));
            int[] c2 = corner(a.one("--to"));
            if (a.flag("--blocks")) {
                c1 = new int[]{c1[0] >> 4, c1[1] >> 4};
                c2 = new int[]{c2[0] >> 4, c2[1] >> 4};
            }
            String dimension = a.one("--dimension") != null ? a.one("--dimension") : "overworld";
            Map<String, Object> main = Manifests.loadMain(store, version);
            if (Manifests.isPartial(main) && !a.flag("--allow-partial")) {
                err.println("Error: " + ModCommands.partialRefusal(version, main));
                return 1;
            }
            Map<String, Object> regions = ChunkRestorer.allRegions(store, Manifests.load(store, version));
            String regionDir;
            try {
                regionDir = ChunkRestorer.resolveRegionDir(regions, world, dimension);
            } catch (IllegalArgumentException e) {
                err.println("Error: " + e.getMessage());
                return 1;
            }
            Long keepFree = keepFree(a);
            if (keepFree != null && !a.flag("--dry-run")) {
                // The region files it changes are rewritten and copied aside: little next to the reserve.
                boolean auto = keepFree == SnapshotCreator.AUTO_KEEP_FREE;
                try {
                    io.github.dcc5480.dragonbackup.core.util.SpaceGuard.forRestore(world, auto
                            ? io.github.dcc5480.dragonbackup.core.util.SpaceGuard.MIN_RESERVE : keepFree, auto).checkRoomFor(0);
                } catch (io.github.dcc5480.dragonbackup.core.util.SpaceGuard.LowSpace e) {
                    err.println("Error: " + e.getMessage() + " " + ModCommands.RESTORE_ANYWAY);
                    return 1;
                }
            }
            TerminalProgress.Stages meter = TerminalProgress.stages(err, quiet);
            ChunkRestorer.Report report;
            try {
                report = ChunkRestorer.restore(store, version, world, c1[0], c1[1], c2[0], c2[1], regionDir,
                        !a.flag("--no-related"), a.flag("--force"), a.flag("--dry-run"), null,
                        meter != null ? meter : io.github.dcc5480.dragonbackup.core.edit.EditProgress.NONE);
            } finally {
                if (meter != null) {
                    meter.finish();
                }
            }
            for (String w : report.warnings) {
                err.println("Warning: " + w);
            }
            String verb = a.flag("--dry-run") ? "Would restore" : "Restored";
            out.println(verb + " " + report.chunksRestored + " chunk(s) and remove " + report.chunksRemoved + " chunk(s)"
                    + (report.backupDir != null ? "; original region files saved in " + report.backupDir : ""));
            return 0;
        } finally {
            if (held != null) {
                held.close();
            }
        }
    }

    // ------------------------------------------------------------------------------
    // verify / list / info / stats
    // ------------------------------------------------------------------------------

    private int verify(Args a) throws IOException {
        boolean deep = a.flag("--deep");
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            List<Integer> versions;
            if (a.positional.isEmpty() || a.positional.get(0).equals("all")) {
                versions = store.snapshotVersions();
            } else {
                versions = Collections.singletonList(snapshotArg(a, 0, store));
            }
            Verifier verifier = new Verifier(store, threads);
            TerminalProgress meter = TerminalProgress.start(err, quiet, "Verifying");
            if (meter != null) {
                // The total is known one snapshot at a time: until then, the others count as the first.
                int[] first = {-1};
                verifier.onSnapshotEntries = entries -> {
                    if (first[0] < 0) {
                        first[0] = entries;
                        meter.addTotal((long) entries * versions.size(), 0);
                    } else {
                        meter.addTotal(entries - first[0], 0);
                    }
                };
                verifier.onEntryChecked = meter.item();
            }
            boolean ok = true;
            try {
                for (int v : versions) {
                    Verifier.Result r = verifier.verify(v, deep);
                    if (meter != null) {
                        meter.finish();  // drawn again by the next snapshot's progress
                    }
                    ok &= r.valid();
                    if (!quiet || !r.valid()) {
                        out.println(String.format("Snapshot %d: chunks %d/%d, files %d/%d%s: %s", v, r.chunksFound.get(), r.chunksTotal.get(),
                                r.filesFound.get(), r.filesTotal.get(),
                                deep ? String.format(", hashes %d checked, %d mismatched, %d without hash", r.hashChecked.get(),
                                        r.mismatches.size(), r.hashUnhashed.get()) : "",
                                r.valid() ? "OK" : "INVALID"));
                        ModCommands.reportProblems("  missing", r.missing);
                        ModCommands.reportProblems("  damaged", r.mismatches);
                    }
                    for (String note : r.notes) {
                        out.println("Snapshot " + v + ": " + note);
                    }
                }
            } finally {
                if (meter != null) {
                    meter.finish();
                }
                verifier.close();
            }
            return ok ? 0 : 1;
        }
    }

    /**
     * Rebuilds a damaged store database (and its private section's) from what can still be read,
     * then deep-verifies every snapshot to say which ones are complete.
     */
    private int recover(Args a) throws IOException {
        boolean force = a.flag("--force");
        boolean rebuiltAny = false;
        try (java.io.Closeable lock = BackupStore.writeLock(storePath, false)) {
            if (lock == null) {
                throw new IOException("A backup is writing to the store: recover once it is done");
            }
            if (a.flag("--missing-snapshots")) {
                // Snapshots the store holds whose manifests were lost: rebuilt from their payloads, or their rows.
                List<String> rebuilt = io.github.dcc5480.dragonbackup.core.snapshot.SnapshotRebuild.rebuildMissing(storePath);
                out.println(rebuilt.isEmpty() ? "No snapshot is missing its manifest." : "Rebuilt " + rebuilt.size() + " snapshot(s):");
                for (String line : rebuilt) {
                    out.println("  " + line);
                }
                rebuiltAny |= !rebuilt.isEmpty();
            }
            Path privateStore = PrivateData.store(storePath);
            List<Path> sections = new ArrayList<>(Collections.singletonList(storePath));
            if (Files.isRegularFile(privateStore.resolve(BackupStore.DB_FILENAME))) {
                sections.add(privateStore);
            }
            for (Path section : sections) {
                String label = section.equals(storePath) ? "The store's database" : "The private section's database";
                List<String> problems = StoreRecovery.integrityProblems(section.resolve(BackupStore.DB_FILENAME));
                if (problems.isEmpty() && !force) {
                    out.println(label + " reads cleanly.");
                    continue;
                }
                if (!problems.isEmpty()) {
                    out.println(label + " is damaged (SQLite: " + problems.get(0)
                            + (problems.size() > 1 ? ", and more" : "") + ").");
                }
                out.println("Copying what can still be read into a new database...");
                StoreRecovery.Report report = StoreRecovery.recoverInPlace(section);
                rebuiltAny = true;
                for (StoreRecovery.Table t : report.tables.values()) {
                    if (t.lostAny() || !quiet) {
                        out.println(String.format("  %s: %d rows copied%s%s", t.name, t.copied,
                                t.unreadableRows > 0 ? ", " + t.unreadableRows + " rows unreadable" : "",
                                t.unreachable.isEmpty() ? "" : ", " + t.unreachable.size() + " stretch"
                                        + (t.unreachable.size() == 1 ? "" : "es") + " of rows unreachable"));
                    }
                }
                out.println("  " + (report.lostAny() ? "Some rows were lost." : "Nothing was lost.")
                        + " The damaged database is kept, unchanged, as " + report.keptAs.getFileName()
                        + " (other recovery tools may get more out of it; delete it when you no longer need it).");
            }
        }
        if (!rebuiltAny) {
            out.println("Nothing to rebuild; checking every snapshot anyway (verify all --deep)...");
        } else {
            out.println("Checking every snapshot (verify all --deep)...");
        }
        int complete = 0;
        List<Integer> incomplete = new ArrayList<>();
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            Verifier verifier = new Verifier(store, threads);
            List<Integer> versions = store.snapshotVersions();
            try {
                for (int v : versions) {
                    Verifier.Result r;
                    try {
                        r = verifier.verify(v, true);
                    } catch (IOException | RuntimeException e) {
                        out.println("Snapshot " + v + ": cannot be read: " + e.getMessage());
                        incomplete.add(v);
                        continue;
                    }
                    if (r.valid()) {
                        complete++;
                        continue;
                    }
                    incomplete.add(v);
                    out.println(String.format("Snapshot %d: %d of %d chunks and %d of %d files present, %d damaged: INCOMPLETE",
                            v, r.chunksFound.get(), r.chunksTotal.get(), r.filesFound.get(), r.filesTotal.get(), r.mismatches.size()));
                    ModCommands.reportProblems("  missing", r.missing);
                    ModCommands.reportProblems("  damaged", r.mismatches);
                }
            } finally {
                verifier.close();
            }
            out.println(complete + " of " + versions.size() + " snapshots are complete"
                    + (incomplete.isEmpty() ? "." : "; incomplete: " + incomplete
                    + ". Restoring one of them fails at what is listed above; restore-files restores"
                    + " chosen files and folders from it, and earlier snapshots may hold what was lost."));
        }
        return incomplete.isEmpty() ? 0 : 1;
    }

    /** Checks that a snapshot reproduces a world (what mod-backup runs after each backup). */
    private int validate(Args a) throws IOException {
        if (a.positional.size() < 2) {
            throw new UsageException("validate needs SNAPSHOT and WORLD");
        }
        Path world = Paths.get(a.positional.get(1)).toAbsolutePath().normalize();
        if (!Files.isDirectory(world)) {
            throw new UsageException("world not found: " + world);
        }
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            int version = snapshotArg(a, 0, store);
            Validator validator = new Validator(store, threads, a.flag("--full-validate"));
            TerminalProgress meter = TerminalProgress.start(err, quiet, "Checking");
            if (meter != null) {
                long[] size = Restorer.restoreSize(store, Manifests.load(store, version));
                meter.addTotal(size[0] + size[1], size[2]);
                validator.onRegionProcessed = meter.item();
                validator.onFileProcessed = meter.item();
            }
            Validator.Result r;
            try {
                r = validator.validate(version, world, 10);
            } finally {
                if (meter != null) {
                    meter.finish();
                }
            }
            // The backup's own check lets these be: a file the game deleted meanwhile.
            boolean same = r.valid.get() && r.filesMissingInOriginal.isEmpty();
            if (!quiet || !same) {
                long edited = r.chunksEdited.get() + r.filesEdited.get();
                out.println(String.format("Snapshot %d: chunks %d/%d, files %d/%d%s: %s", version, r.chunksValid.get(), r.chunksTotal.get(),
                        r.filesValid.get(), r.filesTotal.get(),
                        edited > 0 ? String.format(" (%d chunks and %d files edited since, not compared)", r.chunksEdited.get(), r.filesEdited.get())
                                : "", same ? "VALID" : "INVALID"));
                List<String> errors = new ArrayList<>(r.regionErrors);
                errors.addAll(r.chunkErrors);
                errors.addAll(r.fileErrors);
                for (String missing : r.filesMissingInOriginal) {
                    errors.add(missing + " - not in the world folder");
                }
                for (String e : errors) {
                    out.println("  " + e);
                }
            }
            return same ? 0 : 1;
        }
    }

    @SuppressWarnings("unchecked")
    private int list(Args a) throws IOException {
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            for (int v : snapshotSelection(a.one("--snapshots"), store.snapshotVersions())) {
                try {
                    Map<String, Object> m = Manifests.loadMain(store, v);
                    Object stats = m.get("stats");
                    Map<String, Object> s = stats instanceof Map ? (Map<String, Object>) stats : new HashMap<>();
                    long added = num(s, "added_chunks_size") + num(s, "updated_chunks_size") + num(s, "diff_chunks_size")
                            + num(s, "added_files_size") + num(s, "updated_files_size") + num(s, "diff_files_size") + num(s, "manifest_size");
                    out.println(String.format("%4d  %s  %-12s %8d chunks %6d files  +%s%s", v, m.get("created_at"),
                            m.get("minecraft_version") == null ? "" : m.get("minecraft_version"), num(s, "total_chunks"), num(s, "total_files"),
                            human(added), m.get("name") == null ? "" : "  " + m.get("name")));
                } catch (IOException e) {
                    out.println(String.format("%4d  ERROR: %s", v, e.getMessage()));
                }
            }
            return 0;
        }
    }

    private int listJson(Args a) throws IOException {
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            out.println(io.github.dcc5480.dragonbackup.core.util.Json.write(
                    ModCommands.listSnapshots(store, snapshotSelection(a.one("--snapshots"), store.snapshotVersions())), true));
            return 0;
        }
    }

    private static long num(Map<String, Object> s, String key) {
        Object v = s.get(key);
        return v instanceof Number ? ((Number) v).longValue() : 0;
    }

    static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1fKB", bytes / 1024.0);
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format("%.2fMB", bytes / 1024.0 / 1024);
        }
        return String.format("%.2fGB", bytes / 1024.0 / 1024 / 1024);
    }

    private int info(Args a) throws IOException {
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            int version = snapshotArg(a, 0, store);
            out.println(io.github.dcc5480.dragonbackup.core.util.Json.write(Manifests.loadMain(store, version), true));
            return 0;
        }
    }

    /** Every stored version holding a text or a UUID (StoreSearch). */
    private int find(Args a) throws IOException {
        if (a.positional().isEmpty()) {
            throw new UsageException("usage: find TEXT_OR_UUID [--ignore-case] [--regex] [--json]");
        }
        String query = String.join(" ", a.positional());
        java.util.regex.Pattern pattern = null;
        if (a.flag("--regex")) {
            try {
                pattern = java.util.regex.Pattern.compile(query, a.flag("--ignore-case")
                        ? java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE : 0);
            } catch (java.util.regex.PatternSyntaxException e) {
                throw new UsageException("not a regular expression: " + e.getDescription());
            }
        }
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            io.github.dcc5480.dragonbackup.core.edit.StoreSearch.Result r = search(store, query, pattern, a.flag("--ignore-case"),
                    a.flag("--json"));
            Path privatePath = PrivateData.store(storePath);
            if (Files.isDirectory(privatePath)) {
                try (BackupStore priv = PrivateData.openReadOnly(store)) {
                    io.github.dcc5480.dragonbackup.core.edit.StoreSearch.Result p = search(priv, query, pattern, a.flag("--ignore-case"), a.flag("--json"));
                    for (io.github.dcc5480.dragonbackup.core.edit.StoreSearch.Match match : p.matches) {
                        match.privateSection = true;
                        r.matches.add(match);
                    }
                    r.chunkVersions += p.chunkVersions;
                    r.fileVersions += p.fileVersions;
                    for (String e : p.errors) {
                        r.errors.add("private section: " + e);
                    }
                }
            }
            if (a.flag("--json")) {
                Map<String, Object> m = new LinkedHashMap<>();
                List<Object> matches = new ArrayList<>();
                for (io.github.dcc5480.dragonbackup.core.edit.StoreSearch.Match match : r.matches) {
                    matches.add(match.toMap());
                }
                m.put("matches", matches);
                m.put("chunk_versions_searched", r.chunkVersions);
                m.put("file_versions_searched", r.fileVersions);
                m.put("errors", new ArrayList<Object>(r.errors));
                out.println(io.github.dcc5480.dragonbackup.core.util.Json.write(m, true));
            } else {
                for (io.github.dcc5480.dragonbackup.core.edit.StoreSearch.Match match : r.matches) {
                    String what = match.chunk != null ? "chunk " + match.key + ":" + match.chunk : match.key;
                    String used = match.firstSnapshot == null ? "in no snapshot"
                            : match.firstSnapshot.equals(match.lastSnapshot) ? "snapshot " + match.firstSnapshot
                            : "snapshots " + match.firstSnapshot + "-" + match.lastSnapshot + " (" + match.snapshotCount + ")";
                    out.println(what + " v" + match.version + (match.privateSection ? " [private]" : "") + " (" + used + "): "
                            + String.join(", ", match.where));
                }
                for (String e : r.errors) {
                    err.println("Could not search " + e);
                }
                if (!quiet) {
                    out.println(r.matches.size() + " stored version(s) hold it, of " + r.chunkVersions + " chunk and " + r.fileVersions
                            + " file versions searched.");
                }
            }
            return r.errors.isEmpty() ? 0 : 1;
        }
    }

    private io.github.dcc5480.dragonbackup.core.edit.StoreSearch.Result search(BackupStore store, String query,
            java.util.regex.Pattern pattern, boolean ignoreCase, boolean json) throws IOException {
        io.github.dcc5480.dragonbackup.core.edit.StoreSearch search = pattern != null
                ? new io.github.dcc5480.dragonbackup.core.edit.StoreSearch(store, pattern, threads)
                : new io.github.dcc5480.dragonbackup.core.edit.StoreSearch(store, query, ignoreCase, threads);
        TerminalProgress.Stages meter = TerminalProgress.stages(err, quiet || json);
        if (meter != null) {
            search.progress = meter;
        }
        try {
            return search.run();
        } finally {
            if (meter != null) {
                meter.finish();
            }
        }
    }

    /**
     * Removes files and folders (gitignore patterns) from snapshots and erases what no
     * snapshot needs any more (edit.StoreEditor).
     */
    private int remove(Args a) throws IOException {
        List<String> patterns = pathPatterns(a);
        if (patterns.isEmpty() || !a.positional().isEmpty()) {
            throw new UsageException("usage: remove --path PATTERN [--path PATTERN ...] [--snapshots all|N|A-B|A,B] [--note TEXT]"
                    + " [--dry-run] [--no-compact] [--json]");
        }
        boolean dryRun = a.flag("--dry-run");
        Log.setup(storePath, "remove");
        try (BackupStore store = BackupStore.open(storePath)) {
            java.util.Set<Integer> selected = snapshotSelection(a.one("--snapshots"), store.snapshotVersions());
            io.github.dcc5480.dragonbackup.core.edit.StoreEditor editor = new io.github.dcc5480.dragonbackup.core.edit.StoreEditor(
                    store, patterns, selected, a.one("--note"), !a.flag("--no-compact"));
            TerminalProgress.Stages meter = TerminalProgress.stages(err, quiet || a.flag("--json"));
            if (meter != null) {
                editor.progress = meter;
            }
            io.github.dcc5480.dragonbackup.core.edit.StoreEditor.Result r;
            try {
                r = editor.remove(dryRun);
            } finally {
                if (meter != null) {
                    meter.finish();
                }
            }
            for (Map.Entry<Integer, List<String>> e : r.removed.entrySet()) {
                Log.info((dryRun ? "Would remove from snapshot " : "Removed from snapshot ") + e.getKey() + ": " + String.join(", ", e.getValue()));
            }
            if (a.flag("--json")) {
                out.println(io.github.dcc5480.dragonbackup.core.util.Json.write(r.toMap(), true));
            } else {
                for (Map.Entry<Integer, List<String>> e : r.removed.entrySet()) {
                    out.println("Snapshot " + e.getKey() + ": " + (dryRun ? "would remove " : "removed ") + e.getValue().size() + " path(s)"
                            + (e.getValue().size() <= 5 ? ": " + String.join(", ", e.getValue()) : ""));
                }
                for (String w : r.warnings) {
                    err.println("Warning: " + w);
                }
                if (!quiet) {
                    out.println(r.collected.describe(dryRun));
                    if (!dryRun) {
                        out.println("Store: " + FileOps.formatBytes(r.sizeBefore) + " before, " + FileOps.formatBytes(r.sizeAfter) + " after.");
                    }
                }
            }
            return 0;
        }
    }

    /** remove's and the moves' --path patterns, refused if one starts with a rule file's mark. */
    private static List<String> pathPatterns(Args a) {
        for (String p : a.all("--path")) {
            String problem = ScanPolicy.commandPatternProblem("--path", p);
            if (problem != null) {
                throw new UsageException(problem);
            }
        }
        return a.all("--path");
    }

    /** Moves files and folders (gitignore patterns) into the private section or out of it, in every snapshot (edit.SectionMover). */
    private int move(Args a, boolean toPrivate) throws IOException {
        String command = toPrivate ? "move-private" : "move-main";
        List<String> patterns = pathPatterns(a);
        if (patterns.isEmpty() || !a.positional().isEmpty()) {
            throw new UsageException("usage: " + command + " --path PATTERN [--path PATTERN ...] [--leave-copies] [--note TEXT] [--dry-run]"
                    + " [--no-compact] [--json]");
        }
        boolean dryRun = a.flag("--dry-run");
        Log.setup(storePath, command);
        try (BackupStore store = BackupStore.open(storePath)) {
            io.github.dcc5480.dragonbackup.core.edit.SectionMover mover = new io.github.dcc5480.dragonbackup.core.edit.SectionMover(
                    store, toPrivate, patterns, a.one("--note"), !a.flag("--no-compact"), threads);
            mover.leaveCopies = a.flag("--leave-copies");
            TerminalProgress.Stages meter = TerminalProgress.stages(err, quiet || a.flag("--json"));
            if (meter != null) {
                mover.progress = meter;
            }
            io.github.dcc5480.dragonbackup.core.edit.SectionMover.Result r;
            try {
                r = mover.move(dryRun);
            } finally {
                if (meter != null) {
                    meter.finish();
                }
            }
            logMove(r, toPrivate, dryRun);
            if (a.flag("--json")) {
                out.println(io.github.dcc5480.dragonbackup.core.util.Json.write(r.toMap(), true));
            } else {
                printMove(r, toPrivate, dryRun, mover.leaveCopies, true);
            }
            return 0;
        }
    }

    /** Each snapshot's moved paths, into the store's log. */
    private static void logMove(io.github.dcc5480.dragonbackup.core.edit.SectionMover.Result r, boolean toPrivate, boolean dryRun) {
        for (Map.Entry<Integer, List<String>> e : r.moved.entrySet()) {
            Log.info((dryRun ? "Would move to " : "Moved to ") + (toPrivate ? "the private section" : "the store itself") + " in snapshot "
                    + e.getKey() + ": " + String.join(", ", e.getValue()));
        }
        for (String c : r.copiesLeft) {
            Log.info("Holds what moves, and stays: " + c);
        }
    }

    /** What a move did (or would do), for people; with rulesHint, how to keep later backups from undoing it. */
    private void printMove(io.github.dcc5480.dragonbackup.core.edit.SectionMover.Result r, boolean toPrivate, boolean dryRun, boolean leaveCopies,
                           boolean rulesHint) {
        String where = toPrivate ? "the private section" : "the store itself";
        if (r.moved.isEmpty()) {
            out.println("Nothing to move " + (toPrivate ? "into the private section." : "out of the private section."));
        }
        for (Map.Entry<Integer, List<String>> e : r.moved.entrySet()) {
            out.println("Snapshot " + e.getKey() + ": " + (dryRun ? "would move " : "moved ") + e.getValue().size() + " path(s) to "
                    + where + (e.getValue().size() <= 5 ? ": " + String.join(", ", e.getValue()) : ""));
        }
        for (String w : r.warnings) {
            err.println("Warning: " + w);
        }
        if (!r.copiesLeft.isEmpty() && !toPrivate) {
            err.println("Warning: " + r.copiesLeft.size() + " version(s) of paths staying in the private section hold what "
                    + (dryRun ? "would move" : "moved") + " to the store itself, so their content is no longer only private"
                    + " (move those paths as well if they should go with it):");
            for (String c : r.copiesLeft) {
                err.println("  " + c);
            }
        } else if (!r.copiesLeft.isEmpty()) {
            err.println((dryRun && !leaveCopies ? "It would be refused: " : "Left where they are: ") + r.copiesLeft.size()
                    + " version(s) of paths that stay hold what moves (move those too, or use --leave-copies):");
            for (String c : r.copiesLeft) {
                err.println("  " + c);
            }
        }
        if (!quiet && !dryRun && !r.moved.isEmpty()) {
            out.println("Copied " + r.rowsCopied + " stored version(s)" + (r.storedWhole > 0 ? ", " + r.storedWhole
                    + " of them stored whole (they referred to a path that stayed)" : "")
                    + (r.privateSnapshotsMade > 0 ? "; " + r.privateSnapshotsMade + " snapshot(s) got a private section of their own" : "")
                    + ". " + r.collected.describe(false));
            out.println("Store: " + FileOps.formatBytes(r.sizeBefore) + " before, " + FileOps.formatBytes(r.sizeAfter) + " after.");
            if (rulesHint) {
                out.println("Later backups put these paths where the rules say: " + (toPrivate
                        ? "add a rule starting with ? for them, or the next backup stores them in the store itself again."
                        : "take back the ? rule that names them, or the next backup stores them in the private section again."));
            }
        }
    }

    /** Puts every stored path in the section the rules choose, in every snapshot (edit.SectionMover.applyRules). */
    private int applyPrivateRules(Args a) throws IOException {
        boolean last = a.flag("--last-backup-rules");
        List<Path> files = new ArrayList<>();
        for (String f : a.all("--rules")) {
            Path file = Paths.get(f);
            if (!Files.isRegularFile(file)) {
                throw new UsageException("no rule file " + f);
            }
            files.add(file);
        }
        List<String> privately = a.all("--private");
        if ((!last && files.isEmpty() && privately.isEmpty()) || !a.positional().isEmpty()) {
            throw new UsageException("usage: apply-private-rules [--last-backup-rules] [--rules FILE ...] [--private PATTERN ...]"
                    + " [--leave-copies] [--note TEXT] [--dry-run] [--no-compact] [--json] (at least one of the first three)");
        }
        boolean dryRun = a.flag("--dry-run");
        Log.setup(storePath, "apply-private-rules");
        try (BackupStore store = BackupStore.open(storePath)) {
            Map<String, List<String>> rules = io.github.dcc5480.dragonbackup.core.edit.SectionMover.privateRuleLines(store, last, files, privately);
            TerminalProgress.Stages meter = TerminalProgress.stages(err, quiet || a.flag("--json"));
            io.github.dcc5480.dragonbackup.core.edit.SectionMover.Result[] r;
            try {
                r = io.github.dcc5480.dragonbackup.core.edit.SectionMover.applyRules(store, rules, a.one("--note"), !a.flag("--no-compact"), threads,
                        a.flag("--leave-copies"), dryRun, meter != null ? meter : io.github.dcc5480.dragonbackup.core.edit.EditProgress.NONE);
            } finally {
                if (meter != null) {
                    meter.finish();
                }
            }
            logMove(r[0], true, dryRun);
            logMove(r[1], false, dryRun);
            if (a.flag("--json")) {
                Map<String, Object> both = new java.util.LinkedHashMap<>();
                both.put("to_private", r[0].toMap());
                both.put("to_main", r[1].toMap());
                out.println(io.github.dcc5480.dragonbackup.core.util.Json.write(both, true));
            } else {
                printMove(r[0], true, dryRun, a.flag("--leave-copies"), false);
                printMove(r[1], false, dryRun, a.flag("--leave-copies"), false);
                if (!dryRun && !last && !(r[0].moved.isEmpty() && r[1].moved.isEmpty())) {
                    out.println("Later backups put paths where their own rules say: make the rule files say the same, or the next"
                            + " backup puts paths back where those rules choose.");
                }
            }
            return 0;
        }
    }

    /** Deletes whole snapshots and what only they held (edit.SnapshotDeleter). */
    private int delete(Args a) throws IOException {
        if (a.positional().size() != 1) {
            throw new UsageException("usage: delete SNAPSHOTS [--force] [--dry-run] [--no-compact] [--json]"
                    + " (SNAPSHOTS: latest, N, A-B, a comma-separated list of those, or all)");
        }
        boolean dryRun = a.flag("--dry-run");
        Log.setup(storePath, "delete");
        try (BackupStore store = BackupStore.open(storePath)) {
            java.util.Set<Integer> gone = new java.util.TreeSet<>();
            java.util.Set<Integer> chosen = deleteSelection(a.positional().get(0), store.snapshotVersions(), store.nextVersion(), gone);
            // Named (or "all"), snapshots whose manifests went missing are given up, with what only they hold.
            java.util.Set<Integer> forget = new java.util.TreeSet<>(store.missingSnapshots());
            if (!java.util.Arrays.asList(a.positional().get(0).replace(" ", "").split(",")).contains("all")) {
                forget.retainAll(gone);
            }
            gone.removeAll(forget);
            if (chosen.isEmpty() && gone.isEmpty() && forget.isEmpty()) {
                throw new UsageException("no snapshot matches " + a.positional().get(0));
            }
            if (!gone.isEmpty() && !a.flag("--json")) {
                out.println("Snapshot(s) " + gone + " already deleted: erasing what no snapshot names, as a delete cut short leaves it.");
            }
            if (!forget.isEmpty() && !a.flag("--json")) {
                out.println("Snapshot(s) " + forget + " lost their manifests: " + (dryRun ? "would give" : "giving") + " them up,"
                        + " with what only they hold.");
            }
            io.github.dcc5480.dragonbackup.core.edit.SnapshotDeleter deleter = new io.github.dcc5480.dragonbackup.core.edit.SnapshotDeleter(
                    store, chosen, a.flag("--force"), !a.flag("--no-compact")).forget(forget);
            TerminalProgress.Stages meter = TerminalProgress.stages(err, quiet || a.flag("--json"));
            if (meter != null) {
                deleter.progress = meter;
            }
            io.github.dcc5480.dragonbackup.core.edit.SnapshotDeleter.Result r;
            try {
                r = deleter.delete(dryRun);
            } finally {
                if (meter != null) {
                    meter.finish();
                }
            }
            Log.info((dryRun ? "Would delete snapshots " : "Deleted snapshots ") + r.deleted);
            if (a.flag("--json")) {
                Map<String, Object> m = r.toMap();
                List<Object> already = new ArrayList<>();
                for (int v : gone) {
                    already.add((long) v);
                }
                m.put("already_deleted", already);
                List<Object> givenUp = new ArrayList<>();
                for (int v : forget) {
                    givenUp.add((long) v);
                }
                m.put("missing_given_up", givenUp);
                out.println(io.github.dcc5480.dragonbackup.core.util.Json.write(m, true));
            } else {
                if (!r.deleted.isEmpty() || gone.isEmpty()) {
                    out.println((dryRun ? "Would delete " : "Deleted ") + r.deleted.size() + " snapshot(s): " + r.deleted);
                }
                for (String w : r.warnings) {
                    err.println("Warning: " + w);
                }
                if (!quiet) {
                    out.println(r.collected.describe(dryRun));
                    if (!dryRun) {
                        out.println("Store: " + FileOps.formatBytes(r.sizeBefore) + " before, " + FileOps.formatBytes(r.sizeAfter) + " after.");
                    }
                }
            }
            return 0;
        }
    }

    /** Replaces a player's UUID or a text in every stored version (edit.StoreRewriter). */
    private int rewrite(Args a) throws IOException {
        boolean random = a.flag("--random");
        if (a.positional().size() != (random ? 1 : 2)) {
            throw new UsageException("usage: rewrite OLD (NEW | --random) [--regex] [--ignore-case] [--note TEXT] [--dry-run]"
                    + " [--no-compact] [--json] (OLD a UUID, a text, or with --regex an expression)");
        }
        boolean dryRun = a.flag("--dry-run");
        Log.setup(storePath, "rewrite");
        try (BackupStore store = BackupStore.open(storePath)) {
            io.github.dcc5480.dragonbackup.core.edit.StoreRewriter rewriter;
            try {
                rewriter = new io.github.dcc5480.dragonbackup.core.edit.StoreRewriter(store, a.positional().get(0),
                        random ? null : a.positional().get(1), a.flag("--regex"), a.flag("--ignore-case"), random, a.one("--note"),
                        !a.flag("--no-compact"), threads);
            } catch (IllegalArgumentException e) {
                throw new UsageException(e.getMessage());
            }
            TerminalProgress.Stages meter = TerminalProgress.stages(err, quiet || a.flag("--json"));
            if (meter != null) {
                rewriter.progress = meter;
            }
            io.github.dcc5480.dragonbackup.core.edit.StoreRewriter.Result r;
            try {
                r = rewriter.rewrite(dryRun);
            } finally {
                if (meter != null) {
                    meter.finish();
                }
            }
            Log.info((dryRun ? "Would replace" : "Replaced") + " what was asked by " + (random ? r.replacement : "the text given"));
            if (a.flag("--json")) {
                out.println(io.github.dcc5480.dragonbackup.core.util.Json.write(r.toMap(), true));
            } else {
                String verb = dryRun ? "Would rewrite " : "Rewrote ";
                out.println(verb + r.chunkVersionsRewritten + " chunk and " + r.fileVersionsRewritten + " file version(s)"
                        + (r.filesRenamed > 0 ? ", renamed " + r.filesRenamed + " file(s)" : "")
                        + (r.storedWhole > 0 ? "; " + r.storedWhole + " stored whole" : "")
                        + (dryRun ? "" : ", with " + r.replacement) + ".");
                for (String w : r.warnings) {
                    err.println("Warning: " + w);
                }
                if (!dryRun && !quiet) {
                    for (Map.Entry<Integer, Integer> e : r.changedBySnapshot.entrySet()) {
                        out.println("Snapshot " + e.getKey() + ": " + e.getValue() + " file(s) and chunk(s) changed");
                    }
                    out.println("Store: " + FileOps.formatBytes(r.sizeBefore) + " before, " + FileOps.formatBytes(r.sizeAfter) + " after.");
                }
            }
            return 0;
        }
    }

    /**
     * Snapshot versions from "all" (or null), "latest", "N", "A-B", or a comma-separated list
     * of those; each must exist.
     */
    static java.util.Set<Integer> snapshotSelection(String spec, List<Integer> versions) {
        java.util.Set<Integer> out = new java.util.TreeSet<>();
        if (spec == null || spec.trim().equals("all")) {
            out.addAll(versions);
            return out;
        }
        for (String part : spec.split(",")) {
            String p = part.trim();
            try {
                if (p.equals("latest")) {
                    if (versions.isEmpty()) {
                        throw new UsageException("the store has no snapshots");
                    }
                    out.add(versions.get(versions.size() - 1));
                } else if (p.indexOf('-', 1) > 0) {
                    int from = Integer.parseInt(p.substring(0, p.indexOf('-', 1)).trim());
                    int to = Integer.parseInt(p.substring(p.indexOf('-', 1) + 1).trim());
                    for (int v : versions) {
                        if (v >= from && v <= to) {
                            out.add(v);
                        }
                    }
                } else {
                    int v = Integer.parseInt(p);
                    if (!versions.contains(v)) {
                        throw new UsageException("no snapshot " + v);
                    }
                    out.add(v);
                }
            } catch (NumberFormatException e) {
                throw new UsageException("invalid snapshots " + spec + " (all, latest, N, A-B, or a list of those)");
            }
        }
        return out;
    }

    /**
     * As snapshotSelection, for delete: a number (or a range with no snapshot left in it)
     * below the next snapshot's whose snapshots are gone is added to gone instead, as a
     * delete cut short after removing their manifests leaves them: deleting again finishes
     * the job. A number at or above the next snapshot's is refused, as no snapshot.
     */
    static java.util.Set<Integer> deleteSelection(String spec, List<Integer> versions, int next, java.util.Set<Integer> gone) {
        java.util.Set<Integer> out = new java.util.TreeSet<>();
        for (String part : spec.split(",")) {
            String p = part.trim();
            try {
                if (p.indexOf('-', 1) > 0 && !p.equals("all")) {
                    int from = Integer.parseInt(p.substring(0, p.indexOf('-', 1)).trim());
                    int to = Integer.parseInt(p.substring(p.indexOf('-', 1) + 1).trim());
                    java.util.Set<Integer> in = snapshotSelection(p, versions);
                    if (in.isEmpty()) {
                        for (int v = Math.max(from, 0); v <= Math.min(to, next - 1); v++) {
                            gone.add(v);
                        }
                    }
                    out.addAll(in);
                    continue;
                }
                if (!p.equals("all") && !p.equals("latest")) {
                    int v = Integer.parseInt(p);
                    if (!versions.contains(v) && v >= 0 && v < next) {
                        gone.add(v);
                        continue;
                    }
                }
            } catch (NumberFormatException e) {
                // refused below, as by snapshotSelection
            }
            out.addAll(snapshotSelection(p, versions));
        }
        return out;
    }

    /** Sets (or, without text, removes) a snapshot's note: metadata "note". */
    @SuppressWarnings("unchecked")
    private int note(Args a) throws IOException {
        try (BackupStore store = BackupStore.open(storePath); java.io.Closeable lock = store.writeLock(false)) {
            if (lock == null) {
                throw new IOException("A backup is writing to the store: change the note once it is done");
            }
            int version = snapshotArg(a, 0, store);
            String text = (a.one("--note") != null ? a.one("--note")
                    : String.join(" ", a.positional().subList(1, a.positional().size()))).trim();
            Path path = store.manifestPath(version);
            Map<String, Object> manifest = Manifests.loadMain(store, version);
            Map<String, Object> metadata = manifest.get("metadata") instanceof Map
                    ? (Map<String, Object>) manifest.get("metadata") : new LinkedHashMap<>();
            if (text.isEmpty()) {
                metadata.remove("note");
            } else {
                metadata.put("note", text);
            }
            manifest.put("metadata", metadata);
            Manifests.writeMain(store, path, manifest);
            if (!quiet) {
                out.println(text.isEmpty() ? "Removed the note of snapshot " + version + "." : "Set the note of snapshot " + version + ".");
            }
            return 0;
        }
    }

    /**
     * Stores the content of jar entries backups kept as they are (JarGroups.recompress), or
     * with --undo keeps them as in the jar again (JarGroups.keepAsInJar), at low priority,
     * until done, --seconds have passed, or a backup or edit needs the store.
     */
    private int recompressJars(Args a) throws IOException {
        String limit = a.one("--seconds");
        long deadline = limit == null ? Long.MAX_VALUE : System.nanoTime() + (long) (Double.parseDouble(limit) * 1e9);
        Thread.currentThread().setPriority(Thread.MIN_PRIORITY);  // where the OS honors it (Windows)
        long start = System.nanoTime();
        try (BackupStore store = BackupStore.open(storePath)) {
            boolean undo = a.flag("--undo");
            java.util.function.BooleanSupplier stop = () -> System.nanoTime() > deadline;
            JarGroups.Recompressed r = undo ? JarGroups.keepAsInJar(store, stop) : JarGroups.recompress(store, stop);
            if (r.groups > 0) {
                recordStoreSize(store);
            }
            double seconds = (System.nanoTime() - start) / 1e9;
            if (a.flag("--json")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("groups", r.groups);
                m.put("entries", r.entries);
                m.put("verbatim", r.verbatim);
                m.put("bytes_before", r.before);
                m.put("bytes_after", r.after);
                m.put("groups_left", r.left);
                m.put("stopped_by", r.stoppedBy);
                m.put("seconds", Math.round(seconds * 10) / 10.0);
                out.println(Json.write(m, false));
            } else if (!quiet || r.groups > 0) {
                out.println(String.format((undo ? "Rewrote %d group(s): %d entries kept as in the jar again%s;"
                        : "Recompressed %d group(s): %d entries now held decompressed, %d kept as they are;")
                        + " %s to %s in %.1f s.%s", r.groups, r.entries, undo ? "" : r.verbatim, human(r.before), human(r.after), seconds,
                        r.left == 0 ? "" : " " + r.left + " group(s) left for another run"
                        + (r.stoppedBy == null ? "" : " (" + ("busy".equals(r.stoppedBy) ? "a backup or edit was using the store" : "time is up") + ")") + "."));
            }
            return 0;
        }
    }

    private int stats() throws IOException {
        try (BackupStore store = BackupStore.openReadOnly(storePath)) {
            long[] chunks = store.countAndSize("chunks");
            long[] files = store.countAndSize("files");
            long dbSize = Files.size(store.root.resolve(BackupStore.DB_FILENAME));
            out.println("Snapshots:      " + store.snapshotVersions().size());
            out.println("Regions:        " + store.regionCount());
            out.println("Chunk versions: " + chunks[0] + " (" + human(chunks[1]) + ")");
            out.println("File versions:  " + files[0] + " (" + human(files[1]) + ")");
            long[] parts = store.countAndSize("file_parts");
            long[] jars = store.countAndSize("jar_groups");
            if (parts[0] > 0) {
                out.println("File parts:     " + parts[0] + " (" + human(parts[1]) + ", of files of 64 MiB or more)");
            }
            if (jars[0] > 0) {
                out.println("Jar entries:    " + jars[0] + " group(s) (" + human(jars[1]) + ")");
            }
            out.println("Database size:  " + human(dbSize));
            out.println("Logs:           " + human(Log.storeLogsSize(store.root)));
            // What the snapshots' diffs saved, from each one's record of its diffs stored whole.
            long extra = 0;
            int unrecorded = 0;
            for (int version : store.snapshotVersions()) {
                Object s = Manifests.loadMain(store, version).get("stats");
                @SuppressWarnings("unchecked")
                Map<String, Object> m = s instanceof Map ? (Map<String, Object>) s : Collections.<String, Object>emptyMap();
                if (m.containsKey("diff_chunks_whole_size")) {
                    extra += num(m, "diff_chunks_whole_size") - num(m, "diff_chunks_size")
                            + num(m, "diff_files_whole_size") - num(m, "diff_files_size");
                } else if (num(m, "diff_chunks") + num(m, "diff_files") > 0) {
                    unrecorded++;
                }
            }
            out.println("Without diffs:  about " + human(chunks[1] + files[1] + extra) + " of chunk and file versions"
                    + (unrecorded > 0 ? " (" + unrecorded + " older snapshot(s) with diffs did not record their size whole: not counted)" : ""));
            return 0;
        }
    }
}
