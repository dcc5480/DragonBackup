package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The /dragonbackup command, shared by every loader. Each platform registers "dragonbackup" with
 * its own command system and passes the arguments here as words; {@link #complete}
 * provides tab completion.
 */
public final class DragonBackupCommands {
    /** The command and its short alias. */
    public static final String[] NAMES = {"dragonbackup", "dbackup"};
    private static final int LIST_PAGE_SIZE = 8;
    private static final long RESTORE_CONFIRM_WINDOW_MS = 600000L;
    private static final long START_ALL_CONFIRM_WINDOW_MS = 60000L;
    private static volatile long startAllConfirmUntilMs = 0L;
    private static volatile PendingRestoreRequest pendingRestoreRequest = null;

    private static final List<String> SUBCOMMANDS = Arrays.asList("start", "status", "progress", "list", "info", "note", "restore",
        "schedule", "quiet", "prune", "op", "deop", "help");
    private static final List<String> ENVIRONMENT_WORDS = Arrays.asList("environment", "env", "envs", "environments");

    private DragonBackupCommands() {
    }

    /**
     * Who may use /dragonbackup at all: anyone with Dragon Backup permission level 0 or more
     * (see {@link DragonBackupPermissions}). Each subcommand then needs its own level.
     */
    public static boolean canUse(ServerPlatform server, CommandSender source) {
        return DragonBackupPermissions.level(server, source) >= DragonBackupPermissions.INFO;
    }

    /** The Dragon Backup permission level a command needs (restore confirm checks the request's own level). */
    static int requiredLevel(String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "help";
        String second = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        switch (sub) {
            case "start":
                return second.equals("chunks") ? DragonBackupPermissions.CHUNK_BACKUP : DragonBackupPermissions.BACKUP;
            case "restore":
                if (second.equals("help") || second.equals("confirm")) {
                    return DragonBackupPermissions.INFO;
                }
                return second.equals("chunks") ? DragonBackupPermissions.CHUNK_RESTORE : DragonBackupPermissions.RESTORE;
            case "schedule":
            case "quiet":
                // Changing them affects every backup to come, so they need more than one backup does.
                return args.length == 1 ? DragonBackupPermissions.INFO : DragonBackupPermissions.CHUNK_RESTORE;
            case "note":
                return DragonBackupPermissions.BACKUP;
            case "prune":
                return DragonBackupPermissions.RESTORE;
            case "op":
            case "deop":
                // Setting a level needs a higher one; the command checks the details.
                return DragonBackupPermissions.CHUNK_BACKUP;
            default:
                return DragonBackupPermissions.INFO;
        }
    }

    /**
     * Whether a player's address as Minecraft reports it (ServerPlayer.getIpAddress) is the
     * in-memory connection a singleplayer world's host plays over: "local" up to Minecraft
     * 1.18, "<unknown>" since. Players who joined over LAN have an IP address.
     */
    public static boolean isLocalConnection(String address) {
        return "local".equals(address) || "<unknown>".equals(address);
    }

    /** Runs /dragonbackup with the given words; returns 1 on success, 0 otherwise. */
    public static int execute(ServerPlatform server, CommandSender source, String[] args) {
        if (server == null) {
            source.sendMessage("§cDragonBackup: the server is not available.");
            return 0;
        }
        int level = DragonBackupPermissions.level(server, source);
        if (level < DragonBackupPermissions.INFO) {
            source.sendMessage("§cYou do not have permission to use /dragonbackup.");
            return 0;
        }
        int required = requiredLevel(args);
        if (level < required) {
            source.sendMessage(DragonBackupPermissions.missing(required, level));
            return 0;
        }
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "help";
        try {
            switch (sub) {
                case "start": {
                    if (args.length > 1 && args[1].equalsIgnoreCase("chunks")) {
                        return startChunkBackup(server, source, args, level);
                    }
                    boolean environment = args.length > 1 && isEnvironmentWord(args[1]);
                    boolean all = args.length > 1 && args[1].equalsIgnoreCase("all");
                    BackupRequest request = BackupRequest.from(source, note(args, environment || all ? 2 : 1));
                    if (environment) {
                        return startEnvironmentBackup(server, source, request);
                    }
                    return all ? startAllBackups(server, source, request) : startBackup(server, source, request);
                }
                case "status":
                    return showStatus(server, source, level);
                case "progress":
                    if (args.length > 2) {
                        return usage(source, PROGRESS_USAGE);
                    }
                    return progressBar(source, args.length == 2 ? args[1] : null);
                case "quiet":
                    if (args.length > 2) {
                        return usage(source, QUIET_USAGE);
                    }
                    return quietSchedule(source, args.length == 2 ? args[1] : null);
                case "list": {
                    boolean environment = args.length > 1 && isEnvironmentWord(args[1]);
                    int pageIndex = environment ? 2 : 1;
                    if (args.length > pageIndex + 1) {
                        return usage(source, "/dragonbackup list [environment] [page]");
                    }
                    int page = args.length > pageIndex ? integer(args[pageIndex], 1, Integer.MAX_VALUE) : 1;
                    return listSnapshots(server, source, environment, page);
                }
                case "info": {
                    boolean environment = args.length > 1 && isEnvironmentWord(args[1]);
                    int index = environment ? 2 : 1;
                    if (args.length != index + 1) {
                        return usage(source, INFO_USAGE);
                    }
                    return showInfo(server, source, environment, snapshotWord(args[index]));
                }
                case "note": {
                    boolean environment = args.length > 1 && isEnvironmentWord(args[1]);
                    int index = environment ? 2 : 1;
                    if (args.length <= index) {
                        return usage(source, NOTE_USAGE);
                    }
                    return setNote(server, source, environment, integer(args[index], 0, Integer.MAX_VALUE), note(args, index + 1));
                }
                case "restore":
                    if (args.length >= 2 && args[1].equalsIgnoreCase("help") && args.length <= 3) {
                        return sendRestoreHelp(server, source, args.length == 3 ? integer(args[2], 1, Integer.MAX_VALUE) : 1);
                    }
                    if (args.length == 2 && args[1].equalsIgnoreCase("confirm")) {
                        return confirmRestore(server, source, level);
                    }
                    if (args.length >= 2 && args[1].equalsIgnoreCase("chunks")) {
                        return prepareChunkRestore(server, source, args, level);
                    }
                    if (args.length >= 3 && isEnvironmentWord(args[1])) {
                        return prepareRestoreRequest(server, source, null, Integer.valueOf(integer(args[2], 0, Integer.MAX_VALUE)), note(args, 3));
                    }
                    if (args.length >= 2 && !isEnvironmentWord(args[1])) {
                        // A number after the snapshot is the environment snapshot; other words are a note.
                        boolean withEnvironment = args.length >= 3 && isInteger(args[2]);
                        return prepareRestoreRequest(server, source, Integer.valueOf(integer(args[1], 0, Integer.MAX_VALUE)),
                            withEnvironment ? Integer.valueOf(integer(args[2], 0, Integer.MAX_VALUE)) : null,
                            note(args, withEnvironment ? 3 : 2));
                    }
                    return usage(source, "/dragonbackup restore help [page] | <world snapshot> [environment snapshot] [note] | "
                        + "environment <snapshot> [note] | " + CHUNKS_USAGE + " | confirm");
                case "schedule":
                    if (args.length == 1) {
                        return showSchedule(server, source);
                    }
                    if (args.length == 2 && args[1].equalsIgnoreCase("off")) {
                        return clearSchedule(server, source);
                    }
                    if (args.length == 2 || args.length == 3) {
                        return setSchedule(server, source, integer(args[1], 0, Integer.MAX_VALUE),
                            args.length == 3 ? integer(args[2], 0, 59) : 0);
                    }
                    return usage(source, "/dragonbackup schedule [off | <hours> [minutes]]");
                case "prune":
                    if (args.length == 3 && args[1].equalsIgnoreCase("orphaned")
                        && (args[2].equalsIgnoreCase("tempcopies") || args[2].equalsIgnoreCase("all"))) {
                        return pruneOrphaned(server, source, args[2].equalsIgnoreCase("all"));
                    }
                    return usage(source, "/dragonbackup prune orphaned <tempcopies|all>");
                case "op":
                    if (args.length == 2 && args[1].equalsIgnoreCase("list")) {
                        return listPermissions(server, source);
                    }
                    return changeLevel(server, source, level, args, true);
                case "deop":
                    return changeLevel(server, source, level, args, false);
                default:
                    return sendHelp(source, level);
            }
        } catch (NumberFormatException e) {
            source.sendMessage("§c" + e.getMessage());
            return 0;
        }
    }

    /** Tab completion for the word being typed ({@code args} includes it, possibly empty). */
    public static List<String> complete(String[] args) {
        List<String> options;
        if (args.length <= 1) {
            options = SUBCOMMANDS;
        } else {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (args.length == 2 && sub.equals("start")) {
                options = Arrays.asList("environment", "all", "chunks");
            } else if (args.length == 7 && sub.equals("start") && args[1].equalsIgnoreCase("chunks")) {
                options = Arrays.asList("overworld", "the_nether", "the_end");
            } else if (args.length == 2 && (sub.equals("list") || sub.equals("info") || sub.equals("note"))) {
                options = Collections.singletonList("environment");
            } else if (args.length == 2 && sub.equals("restore")) {
                options = Arrays.asList("help", "confirm", "environment", "chunks");
            } else if (args.length >= 8 && sub.equals("restore") && args[1].equalsIgnoreCase("chunks")) {
                options = Arrays.asList("overworld", "the_nether", "the_end", "force");
            } else if (args.length == 2 && sub.equals("schedule")) {
                options = Collections.singletonList("off");
            } else if (args.length == 2 && (sub.equals("progress") || sub.equals("quiet"))) {
                options = Arrays.asList("on", "off");
            } else if (args.length == 2 && sub.equals("op")) {
                options = Collections.singletonList("list");
            } else if (args.length == 2 && sub.equals("prune")) {
                options = Collections.singletonList("orphaned");
            } else if (args.length == 3 && sub.equals("prune")) {
                options = Arrays.asList("tempcopies", "all");
            } else {
                options = Collections.emptyList();
            }
        }
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<String>();
        for (String option : options) {
            if (option.startsWith(prefix)) {
                matches.add(option);
            }
        }
        return matches;
    }

    private static boolean isEnvironmentWord(String word) {
        return ENVIRONMENT_WORDS.contains(word.toLowerCase(Locale.ROOT));
    }

    private static boolean isInteger(String word) {
        try {
            Integer.parseInt(word);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * The words from {@code from} on as a note (one pair of quotes around it is dropped, so a
     * note can start with a word the command would otherwise read), or null if there are none.
     */
    static String note(String[] args, int from) {
        if (args.length <= from) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        for (int i = from; i < args.length; i++) {
            text.append(i > from ? " " : "").append(args[i]);
        }
        String note = text.toString().trim();
        if (note.length() >= 2 && note.startsWith("\"") && note.endsWith("\"")) {
            note = note.substring(1, note.length() - 1).trim();
        }
        return note.isEmpty() ? null : note;
    }

    /** A snapshot number, or -1 for "latest". */
    private static int snapshotWord(String word) {
        return word.equalsIgnoreCase("latest") ? -1 : integer(word, 0, Integer.MAX_VALUE);
    }

    private static int integer(String text, int min, int max) {
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new NumberFormatException("Expected a number but found '" + text + "'.");
        }
        if (value < min || value > max) {
            throw new NumberFormatException(max == Integer.MAX_VALUE
                ? "The number must be at least " + min + ", found " + value + "."
                : "The number must be between " + min + " and " + max + ", found " + value + ".");
        }
        return value;
    }

    private static int usage(CommandSender source, String usage) {
        source.sendMessage("§eUsage: " + usage);
        return 0;
    }

    /** The commands the sender's level allows. */
    private static int sendHelp(CommandSender source, int level) {
        source.sendMessage("§6[DragonBackup] Commands:");
        source.sendMessage("§e/dragonbackup status");
        source.sendMessage("§e" + PROGRESS_USAGE);
        source.sendMessage("§e/dragonbackup list [environment] [page]");
        source.sendMessage("§e" + INFO_USAGE);
        if (level >= DragonBackupPermissions.CHUNK_BACKUP) {
            source.sendMessage("§e" + CHUNK_BACKUP_USAGE);
        }
        if (level >= DragonBackupPermissions.BACKUP) {
            source.sendMessage("§e/dragonbackup start [environment|all] [note]");
            source.sendMessage("§e" + NOTE_USAGE);
        }
        if (level >= DragonBackupPermissions.CHUNK_RESTORE) {
            source.sendMessage("§e/dragonbackup restore help [page]");
            source.sendMessage("§e" + CHUNKS_USAGE);
        }
        if (level >= DragonBackupPermissions.RESTORE) {
            source.sendMessage("§e/dragonbackup restore <world snapshot> [environment snapshot] [note] | environment <snapshot> [note]");
        }
        if (level >= DragonBackupPermissions.CHUNK_RESTORE) {
            source.sendMessage("§e/dragonbackup restore confirm");
        }
        source.sendMessage(level >= DragonBackupPermissions.CHUNK_RESTORE ? "§e/dragonbackup schedule [off | <hours> [minutes]]"
            : "§e/dragonbackup schedule");
        source.sendMessage(level >= DragonBackupPermissions.CHUNK_RESTORE ? "§e" + QUIET_USAGE : "§e/dragonbackup quiet");
        if (level >= DragonBackupPermissions.RESTORE) {
            source.sendMessage("§e/dragonbackup prune orphaned <tempcopies|all>");
        }
        if (level >= DragonBackupPermissions.CHUNK_BACKUP) {
            source.sendMessage("§e" + OP_USAGE);
            source.sendMessage("§e" + DEOP_USAGE);
        }
        return 1;
    }

    private static int startBackup(ServerPlatform server, CommandSender source, BackupRequest request) {
        Log.info("Start command received from: {}", source.name());

        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are disabled for this hardcore world by config.");
            return 0;
        }

        if (!DragonBackupConfig.isEnabled()) {
            source.sendMessage("§cDragonBackup is disabled in config");
            return 0;
        }

        if (BackupProcess.isBackupRunning()) {
            source.sendMessage("§cA backup is already in progress");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        for (String warning : BackupProcess.getBackupSpaceWarnings(server)) {
            source.sendMessage("§e" + warning);
        }

        Log.info("Backup triggered by: {}", source.name());

        BackupProcess.startBackup(server, "Manual backup", request);

        return 1;
    }

    /**
     * A backup of a rectangle of chunks (block coordinates, as on the F3 screen): saving
     * pauses only while those chunks are copied, and the snapshot lists the rest of the
     * world as the one before it. Needs the Java engine.
     */
    private static int startChunkBackup(ServerPlatform server, CommandSender source, String[] args, int level) {
        if (args.length < 6) {
            return usage(source, CHUNK_BACKUP_USAGE);
        }
        int x1 = integer(args[2], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int z1 = integer(args[3], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int x2 = integer(args[4], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int z2 = integer(args[5], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int i = 6;
        String dimension = "overworld";
        if (i < args.length && isDimensionWord(args[i])) {
            dimension = dimensionArgument(args[i++]);
        }
        BackupProcess.ChunkRestoreRequest range = new BackupProcess.ChunkRestoreRequest(-1, x1, z1, x2, z2, dimension, false);
        if (!withinChunkLimit(source, level, range.sideX(), range.sideZ(), false)) {
            return 0;
        }
        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are disabled for this hardcore world by config.");
            return 0;
        }
        if (!DragonBackupConfig.isEnabled()) {
            source.sendMessage("§cDragonBackup is disabled in config");
            return 0;
        }
        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }
        if (!BackupProcess.startChunkBackup(server, range, BackupRequest.from(source, note(args, i)))) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage("§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }
        source.sendMessage("§a[DragonBackup] Backing up " + range.describe() + "...");
        return 1;
    }

    /** DIM7 (an old Forge dimension) means its folder DIM7/region; other dimension words as given. */
    private static String dimensionArgument(String word) {
        return word.matches("(?i)dim-?\\d+") ? "DIM" + word.substring(3) + "/region" : word;
    }

    private static int startAllBackups(ServerPlatform server, CommandSender source, BackupRequest request) {

        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are disabled for this hardcore world by config.");
            return 0;
        }

        if (!DragonBackupConfig.isEnabled()) {
            source.sendMessage("§cDragonBackup is disabled in config");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage("§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        long now = System.currentTimeMillis();
        if (now > startAllConfirmUntilMs) {
            startAllConfirmUntilMs = now + START_ALL_CONFIRM_WINDOW_MS;
            source.sendMessage("§6[DragonBackup] This will back up every valid world under saves/ once.");
            for (String warning : BackupProcess.getAllWorldBackupSpaceWarnings(server)) {
                source.sendMessage("§e" + warning);
            }
            source.sendMessage("§6[DragonBackup] Run /dragonbackup start all again within 60s to proceed.");
            return 1;
        }

        startAllConfirmUntilMs = 0L;
        if (!BackupProcess.startAllWorldBackups(server, "All-world backup", request)) {
            source.sendMessage("§eCould not start the all-world backup because another operation is already in progress.");
            return 0;
        }
        return 1;
    }

    private static int startEnvironmentBackup(ServerPlatform server, CommandSender source, BackupRequest request) {

        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are disabled for this hardcore world by config.");
            return 0;
        }

        if (!DragonBackupConfig.isEnabled()) {
            source.sendMessage("§cDragonBackup is disabled in config");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage("§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        for (String warning : BackupProcess.getEnvironmentBackupSpaceWarnings(server)) {
            source.sendMessage("§e" + warning);
        }

        if (!BackupProcess.startEnvironmentBackup(server, "Manual environment backup", request)) {
            source.sendMessage("§eCould not start the environment backup because another operation is already in progress.");
            return 0;
        }
        return 1;
    }

    private static int showStatus(ServerPlatform server, CommandSender source, int level) {
        if (server != null && !DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§eBackups are disabled for this hardcore world by config.");
        }
        source.sendMessage(level >= DragonBackupPermissions.OWNER ? "§aYou can use every Dragon Backup command."
            : "§aYour Dragon Backup permission level: " + level + " (" + DragonBackupPermissions.describe(level) + ").");
        if (BackupProcess.isBackupRunning() || BackupProcess.isRestoreRunning()) {
            String what = BackupProcess.isRestoreRunning() ? "Restore" : "Backup";
            ProgressTracker tracker = ProgressTracker.current();
            source.sendMessage(tracker != null ? "§a" + what + " in progress (" + tracker.activity() + "): " + tracker.describe() + "."
                : "§a" + what + " in progress...");
            long runningFor = BackupProcess.getRunningOperationDurationMillis();
            if (runningFor >= 0L) {
                source.sendMessage("§aRunning for: " + formatDuration(runningFor));
            }
        } else {
            source.sendMessage("§eNo backup currently running");
            String envIssue = BackupProcess.getEnvironmentIssue();
            if (envIssue != null) {
                sendEnvironmentIssueMessages(source, envIssue);
            }
        }
        long sinceLastBackupTicks = BackupProcess.getTimeSinceLastSuccessfulBackupTicks(server);
        if (sinceLastBackupTicks >= 0L) {
            source.sendMessage(
                "§aPrevious successful backup: " + BackupScheduler.formatGameplayDuration(sinceLastBackupTicks) + " ago (in-game time)."
            );
        } else {
            source.sendMessage("§eNo successful backups have been recorded in this world yet.");
        }
        source.sendMessage(BackupScheduler.describeSchedule(server));
        return 1;
    }

    private static int listSnapshots(ServerPlatform server, CommandSender source, boolean environment, int requestedPage) {

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        try {
            List<BackupProcess.SnapshotListEntry> snapshots = BackupProcess.listSnapshots(server, environment);
            if (snapshots.isEmpty()) {
                source.sendMessage(environment ? "§eNo environment backups found." : "§eNo world backups found.");
                return 1;
            }

            int totalPages = Math.max(1, (snapshots.size() + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE);
            int page = Math.max(1, Math.min(requestedPage, totalPages));
            int startIndex = (page - 1) * LIST_PAGE_SIZE;
            int endIndex = Math.min(snapshots.size(), startIndex + LIST_PAGE_SIZE);

            source.sendMessage(String.format("§6[DragonBackup] Page %d of %d", page, totalPages));
            source.sendMessage(String.format("§e%-12s %-10s %7s  %s", "Date", "Time", "Version", "Name"));
            for (int index = startIndex; index < endIndex; index++) {
                BackupProcess.SnapshotListEntry entry = snapshots.get(index);
                String[] timestampParts = splitTimestamp(entry.createdAt);
                source.sendMessage(
                    String.format("§a%-12s %-10s %7d  %s", timestampParts[0], timestampParts[1], entry.version, displaySnapshotName(entry.name))
                );
            }
            return 1;
        } catch (Exception e) {
            Log.error("Failed to list snapshots", e);
            source.sendMessage("§cFailed to list backups: " + e.getMessage());
            return 0;
        }
    }

    /**
     * One snapshot in full: name, time, who made it, note, linked snapshot, chunk range and
     * sizes (from the engine's list --json). Runs off the server thread.
     */
    private static int showInfo(ServerPlatform server, CommandSender source, boolean environment, int version) {
        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }
        Thread worker = new Thread(() -> {
            List<String> lines = new ArrayList<String>();
            try {
                BackupProcess.SnapshotListEntry entry = null;
                for (BackupProcess.SnapshotListEntry e : BackupProcess.listSnapshots(server, environment)) {
                    if (version < 0 ? entry == null || e.version > entry.version : e.version == version) {
                        entry = e;
                    }
                }
                if (entry == null) {
                    lines.add("§e" + (version < 0 ? "No " + (environment ? "environment" : "world") + " backups found."
                        : "There is no " + (environment ? "environment" : "world") + " snapshot #" + version + "."));
                } else {
                    describeSnapshot(entry, environment, lines);
                }
            } catch (Exception e) {
                Log.error("Failed to read snapshot info", e);
                lines.add("§cFailed to read the snapshot: " + e.getMessage());
            }
            server.execute(() -> {
                for (String line : lines) {
                    source.sendMessage(line);
                }
            });
        }, "DragonBackup-Info");
        worker.setDaemon(true);
        worker.start();
        return 1;
    }

    static void describeSnapshot(BackupProcess.SnapshotListEntry entry, boolean environment, List<String> lines) {
        lines.add("§6[DragonBackup] " + (environment ? "Environment" : "World") + " snapshot #" + entry.version + ": "
            + displaySnapshotName(entry.name));
        String[] time = splitTimestamp(entry.createdAt);
        String by = describeInitiator(entry.object("initiated_by"));
        lines.add("§aMade " + time[0] + " " + time[1] + " UTC" + (by != null ? " by " + by : "") + ".");
        String note = entry.text("note");
        if (note != null) {
            lines.add("§aNote: §f" + note);
        }
        Long linked = entry.number(environment ? "linked_world_snapshot_version" : "linked_environment_snapshot_version");
        if (linked != null) {
            lines.add("§a" + (environment ? "World" : "Environment") + " snapshot: #" + linked);
        }
        com.google.gson.JsonObject range = entry.object("chunk_range");
        if (range != null) {
            lines.add("§aChunk range backup: " + BackupProcess.describeChunkRange(range) + ".");
        }
        StringBuilder sizes = new StringBuilder();
        String minecraft = entry.text("minecraft_version");
        if (minecraft != null) {
            sizes.append("Minecraft ").append(minecraft).append(". ");
        }
        Long source = entry.number("source_size");
        if (source != null) {
            sizes.append(range != null ? "Backed up: " : environment ? "Game folder: " : "World: ")
                .append(BackupProcess.formatBytes(source.longValue())).append(". ");
        }
        Long added = entry.number("total_new_size");
        if (added != null) {
            sizes.append("Added to the store: ").append(BackupProcess.formatBytes(added.longValue())).append(".");
        }
        if (sizes.length() > 0) {
            lines.add("§a" + sizes.toString().trim());
        }
    }

    /** "Alex (uuid)", "the server console", "the schedule", or null if not recorded. */
    private static String describeInitiator(com.google.gson.JsonObject by) {
        if (by == null) {
            return null;
        }
        String kind = by.has("kind") && !by.get("kind").isJsonNull() ? by.get("kind").getAsString() : "";
        String name = by.has("name") && !by.get("name").isJsonNull() ? by.get("name").getAsString() : null;
        String uuid = by.has("uuid") && !by.get("uuid").isJsonNull() ? by.get("uuid").getAsString() : null;
        if (kind.equals("schedule")) {
            return "the schedule";
        }
        if (kind.equals("console")) {
            return "the server console";
        }
        if (name == null) {
            return kind.equals("player") ? "a player" : null;
        }
        return name + (uuid != null ? " (" + uuid + ")" : "");
    }

    private static int setNote(ServerPlatform server, CommandSender source, boolean environment, int version, String note) {
        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }
        Thread worker = new Thread(() -> {
            String message;
            try {
                BackupProcess.setNote(server, environment, version, note);
                Log.info("{} {} the note of {} snapshot {}", source.name(), note == null ? "removed" : "set",
                    environment ? "environment" : "world", version);
                message = "§a[DragonBackup] " + (note == null ? "Removed the note of " : "Set the note of ")
                    + (environment ? "environment" : "world") + " snapshot #" + version + ".";
            } catch (Exception e) {
                message = "§cCould not change the note: " + e.getMessage();
            }
            String result = message;
            server.execute(() -> source.sendMessage(result));
        }, "DragonBackup-Note");
        worker.setDaemon(true);
        worker.start();
        return 1;
    }

    private static int prepareRestoreRequest(ServerPlatform server, CommandSender source, Integer snapshotVersion,
                                             Integer environmentSnapshotVersion, String note) {

        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are disabled for this hardcore world by config.");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage("§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        pendingRestoreRequest = new PendingRestoreRequest(snapshotVersion, environmentSnapshotVersion, source.name(), System.currentTimeMillis() + RESTORE_CONFIRM_WINDOW_MS);
        pendingRestoreRequest.note = note;
        if (snapshotVersion != null) {
            source.sendMessage("§6[DragonBackup] Restore requested for world snapshot #" + snapshotVersion + ".");
            if (environmentSnapshotVersion != null) {
                source.sendMessage("§6[DragonBackup] Environment snapshot #" + environmentSnapshotVersion + " will also be restored.");
            }
        } else {
            source.sendMessage("§6[DragonBackup] Restore requested for environment snapshot #" + environmentSnapshotVersion + ".");
        }
        source.sendMessage("§6[DragonBackup] To start a restore, read the instructions by running '/dragonbackup restore help (page)'.");
        source.sendMessage("§6[DragonBackup] Run /dragonbackup restore confirm within 10m to begin.");
        return 1;
    }

    static final String CHUNKS_USAGE = "/dragonbackup restore chunks <snapshot> [<x1> <z1> <x2> <z2> [dimension]] [force] [note]";
    static final String CHUNK_BACKUP_USAGE = "/dragonbackup start chunks <x1> <z1> <x2> <z2> [dimension] [note]";
    static final String INFO_USAGE = "/dragonbackup info [environment] <snapshot|latest>";
    static final String NOTE_USAGE = "/dragonbackup note [environment] <snapshot> [note (none: remove it)]";
    static final String PROGRESS_USAGE = "/dragonbackup progress [on|off]";
    static final String QUIET_USAGE = "/dragonbackup quiet [on|off]";

    /**
     * A dimension word in a chunk command: overworld, the_nether, the_end (or nether, end),
     * a namespaced id (twilightforest:twilight_forest), a region folder (DIM7/region), or
     * an old Forge DIM folder name. Anything else starts the note.
     */
    static boolean isDimensionWord(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        return Arrays.asList("overworld", "the_nether", "the_end", "nether", "end", "region").contains(w)
            || w.contains(":") || w.contains("/") || w.matches("dim-?\\d+");
    }

    /**
     * Restore of a rectangle of chunks (block coordinates, as on the F3 screen) from a world
     * snapshot, keeping the rest of the world as it is. The engine first checks the request
     * against the live world; if it refuses (chunks saved by a newer Minecraft version,
     * conflicting block ids), adding force restores anyway.
     */
    private static int prepareChunkRestore(ServerPlatform server, CommandSender source, String[] args, int level) {
        if (args.length < 3) {
            return usage(source, CHUNKS_USAGE);
        }
        if (args.length < 7 || !isInteger(args[3])) {
            return prepareOwnRangeRestore(server, source, args, level);
        }
        int snapshot = integer(args[2], 0, Integer.MAX_VALUE);
        int x1 = integer(args[3], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int z1 = integer(args[4], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int x2 = integer(args[5], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int z2 = integer(args[6], Integer.MIN_VALUE, Integer.MAX_VALUE);
        String dimension = "overworld";
        boolean force = false;
        boolean dimensionGiven = false;
        int i = 7;
        for (; i < args.length; i++) {
            if (!force && args[i].equalsIgnoreCase("force")) {
                force = true;
            } else if (!dimensionGiven && isDimensionWord(args[i])) {
                dimension = dimensionArgument(args[i]);
                dimensionGiven = true;
            } else {
                break;
            }
        }
        String note = note(args, i);
        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are disabled for this hardcore world by config.");
            return 0;
        }
        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage("§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }
        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        BackupProcess.ChunkRestoreRequest request = new BackupProcess.ChunkRestoreRequest(snapshot, x1, z1, x2, z2, dimension, force);
        if (!withinChunkLimit(source, level, request.sideX(), request.sideZ(), true)) {
            return 0;
        }
        source.sendMessage("§6[DragonBackup] Checking " + request.describe() + " in snapshot #" + snapshot + "...");
        Thread check = new Thread(() -> {
            BackupProcess.ChunkRestoreCheck result = BackupProcess.checkChunkRestore(server, request);
            server.execute(() -> reportChunkRestoreCheck(source, request, result, note));
        }, "DragonBackup-ChunkRestoreCheck");
        check.setDaemon(true);
        check.start();
        return 1;
    }

    /**
     * restore chunks SNAPSHOT [force] [note] without coordinates: the range a chunk range
     * backup holds (for example the pre-restore backup of an earlier chunk restore, to undo
     * it). Refused for a snapshot of the whole world, which has no range of its own.
     */
    private static int prepareOwnRangeRestore(ServerPlatform server, CommandSender source, String[] args, int level) {
        int snapshot = integer(args[2], 0, Integer.MAX_VALUE);
        int i = 3;
        boolean force = i < args.length && args[i].equalsIgnoreCase("force");
        if (force) {
            i++;
        }
        String note = note(args, i);
        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are disabled for this hardcore world by config.");
            return 0;
        }
        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage("§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }
        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }
        final boolean forced = force;
        Thread check = new Thread(() -> {
            com.google.gson.JsonObject range = null;
            String problem = null;
            try {
                for (BackupProcess.SnapshotListEntry e : BackupProcess.listSnapshots(server, false)) {
                    if (e.version == snapshot) {
                        range = e.object("chunk_range");
                        problem = range == null ? "Snapshot #" + snapshot + " is a backup of the whole world; give the blocks to restore: "
                            + CHUNKS_USAGE : null;
                    }
                }
                if (range == null && problem == null) {
                    problem = "There is no world snapshot #" + snapshot + ".";
                }
            } catch (Exception e) {
                problem = "Failed to read the snapshot: " + e.getMessage();
            }
            BackupProcess.ChunkRestoreRequest request = null;
            if (range != null) {
                com.google.gson.JsonArray from = range.getAsJsonArray("from");
                com.google.gson.JsonArray to = range.getAsJsonArray("to");
                request = new BackupProcess.ChunkRestoreRequest(snapshot, from.get(0).getAsInt() * 16, from.get(1).getAsInt() * 16,
                    to.get(0).getAsInt() * 16 + 15, to.get(1).getAsInt() * 16 + 15, range.get("region_dir").getAsString(), forced);
            }
            final BackupProcess.ChunkRestoreRequest found = request;
            final String error = problem;
            BackupProcess.ChunkRestoreCheck result = found != null && withinLimitQuietly(level, found)
                ? BackupProcess.checkChunkRestore(server, found) : null;
            server.execute(() -> {
                if (error != null) {
                    source.sendMessage("§c" + error);
                } else if (!withinChunkLimit(source, level, found.sideX(), found.sideZ(), true)) {
                    return;
                } else {
                    source.sendMessage("§6[DragonBackup] Snapshot #" + snapshot + " holds " + found.describe() + ".");
                    reportChunkRestoreCheck(source, found, result, note);
                }
            });
        }, "DragonBackup-ChunkRestoreCheck");
        check.setDaemon(true);
        check.start();
        return 1;
    }

    private static boolean withinLimitQuietly(int level, BackupProcess.ChunkRestoreRequest request) {
        int limit = DragonBackupPermissions.chunkRangeLimit(level, true);
        return limit < 0 || (request.sideX() <= limit && request.sideZ() <= limit);
    }

    private static void reportChunkRestoreCheck(CommandSender source, BackupProcess.ChunkRestoreRequest request,
                                                BackupProcess.ChunkRestoreCheck result, String note) {
        int shown = 0;
        for (String line : result.messages) {
            String text = line.trim();
            if (text.isEmpty() || shown >= 6) {
                continue;
            }
            boolean problem = text.startsWith("Error") || text.contains("Warning");
            source.sendMessage((problem ? "§c" : "§a") + "[DragonBackup] " + text);
            shown++;
        }
        if (result.refused) {
            source.sendMessage("§e[DragonBackup] To restore anyway (for example across Minecraft versions), run the same command with "
                + "'force' at the end. Chunks from a newer Minecraft version may fail to load or be regenerated, and "
                + "conflicting block ids turn blocks into other blocks; the pre-restore backup can undo it.");
            return;
        }
        if (!result.ok) {
            return;
        }
        PendingRestoreRequest pending = new PendingRestoreRequest(Integer.valueOf(request.snapshotVersion), null, source.name(),
            System.currentTimeMillis() + RESTORE_CONFIRM_WINDOW_MS);
        pending.chunks = request;
        pending.note = note;
        pendingRestoreRequest = pending;
        source.sendMessage("§6[DragonBackup] This backs up these chunks first, then closes the world to put them back; the rest "
            + "of the world keeps everything until it closes.");
        source.sendMessage("§6[DragonBackup] Run /dragonbackup restore confirm within 10m to begin.");
    }

    private static int confirmRestore(ServerPlatform server, CommandSender source, int level) {

        PendingRestoreRequest request = pendingRestoreRequest;
        if (request == null || System.currentTimeMillis() > request.expiresAtMs) {
            pendingRestoreRequest = null;
            source.sendMessage("§eNo pending restore confirmation is active. Run /dragonbackup restore <snapshot> first.");
            return 0;
        }
        int required = request.chunks != null ? DragonBackupPermissions.CHUNK_RESTORE : DragonBackupPermissions.RESTORE;
        if (level < required) {
            source.sendMessage(DragonBackupPermissions.missing(required, level));
            return 0;
        }
        if (request.chunks != null && !withinChunkLimit(source, level, request.chunks.sideX(), request.chunks.sideZ(), true)) {
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage("§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }

        pendingRestoreRequest = null;
        if (request.chunks != null) {
            if (!BackupProcess.startChunkRestore(server, request.chunks, BackupRequest.from(source, request.note))) {
                source.sendMessage("§eCould not start the restore because another operation is already in progress.");
                return 0;
            }
            source.sendMessage("§a[DragonBackup] Starting restore of " + request.chunks.describe() + " from snapshot #"
                + request.chunks.snapshotVersion + "...");
            return 1;
        }
        boolean started = request.snapshotVersion != null
            ? BackupProcess.startRestore(server, request.snapshotVersion.intValue(), request.environmentSnapshotVersion,
                BackupRequest.from(source, request.note))
            : BackupProcess.startEnvironmentRestore(server, request.environmentSnapshotVersion.intValue(), BackupRequest.from(source, request.note));
        if (!started) {
            source.sendMessage("§eCould not start the restore because another operation is already in progress.");
            return 0;
        }

        source.sendMessage(
            request.snapshotVersion != null
                ? (request.environmentSnapshotVersion != null
                    ? "§a[DragonBackup] Starting restore of world snapshot #" + request.snapshotVersion + " and environment snapshot #" + request.environmentSnapshotVersion + "..."
                    : "§a[DragonBackup] Starting restore of world snapshot #" + request.snapshotVersion + "...")
                : "§a[DragonBackup] Starting restore of environment snapshot #" + request.environmentSnapshotVersion + "..."
        );
        return 1;
    }

    private static int sendRestoreHelp(ServerPlatform server, CommandSender source, int requestedPage) {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        List<String> lines = new java.util.ArrayList<String>();
        lines.add("Syntax:");
        lines.add("/dragonbackup restore <world snapshot> [environment snapshot]");
        lines.add("/dragonbackup restore environment <environment snapshot>");
        lines.add(CHUNKS_USAGE);
        lines.add("  Puts back chunks x1,z1 to x2,z2 (block coordinates) of a dimension (overworld, the_nether, the_end, or a dimension id) from a snapshot; the rest of the world stays as it is now.");
        lines.add("  If the snapshot's chunks were saved by a newer Minecraft version than the world (or block ids conflict), the restore is refused unless you add force.");
        lines.add("  Without coordinates, a chunk range backup's own chunks are put back (for example a pre-restore backup, to undo a chunk restore).");
        lines.add("  A chunk restore backs up only those chunks first, then puts them back while the world is closed; the rest of the world keeps everything until then.");
        lines.add("/dragonbackup restore confirm");
        lines.add("/dragonbackup restore help <page>");
        lines.add("A world restore always runs a pre-restore backup of the current world and environment first.");
        lines.add("A chunk range backup (/dragonbackup start chunks) restores whole as the snapshot before it with its chunks as they were when it was made; restore chunks <snapshot> puts back only its chunks.");
        lines.add("Run /dragonbackup restore confirm within 10m after requesting a restore.");
        lines.add("Environment restores can only finish after the current game process exits.");
        lines.add("If you restore only the environment, the current world stays selected and worlds under saves/ are preserved through the swap.");
        lines.add("All-world pre-restore backups before environment restore: " + (cfg.backupAllWorldsBeforeEnvironmentRestore ? "enabled" : "disabled") + ".");
        lines.add("When enabled, DragonBackup backs up every valid world under saves/ into its matching world store under dragon_backups before the environment restore.");
        lines.add("This is enabled by default, can be disabled in config, and increases restore time.");
        lines.add("Disabling it increases corruption risk if an environment restore changes shared files or other saved worlds.");
        lines.add("Restart Minecraft/server after changing that config value before running restores.");
        lines.add("Temp copies created for restore are deleted during restore preparation.");
        lines.add("Anything you do after restore preparation starts may be discarded when shutdown happens for the swap.");

        int totalPages = Math.min(4, Math.max(1, lines.size()));
        int page = Math.max(1, Math.min(requestedPage, totalPages));
        int basePageSize = lines.size() / totalPages;
        int remainder = lines.size() % totalPages;
        int startIndex = 0;
        for (int currentPage = 1; currentPage < page; currentPage++) {
            startIndex += basePageSize + (currentPage <= remainder ? 1 : 0);
        }
        int pageSize = basePageSize + (page <= remainder ? 1 : 0);
        int endIndex = Math.min(lines.size(), startIndex + pageSize);

        source.sendMessage("§6[DragonBackup] Restore help page " + page + " of " + totalPages);
        for (int index = startIndex; index < endIndex; index++) {
            source.sendMessage("§e" + lines.get(index));
        }
        return 1;
    }

    private static String[] splitTimestamp(String createdAt) {
        if (createdAt == null || createdAt.isEmpty()) {
            return new String[] {"unknown", "unknown"};
        }

        int tIndex = createdAt.indexOf('T');
        if (tIndex < 0) {
            return new String[] {createdAt, "unknown"};
        }

        String date = createdAt.substring(0, Math.min(tIndex, createdAt.length()));
        String time = createdAt.substring(tIndex + 1);
        int dotIndex = time.indexOf('.');
        if (dotIndex >= 0) {
            time = time.substring(0, dotIndex);
        }
        if (time.endsWith("Z")) {
            time = time.substring(0, time.length() - 1);
        }
        int plusIndex = time.indexOf('+');
        if (plusIndex >= 0) {
            time = time.substring(0, plusIndex);
        }
        return new String[] {date, time};
    }

    private static final class PendingRestoreRequest {
        private final Integer snapshotVersion;
        private final Integer environmentSnapshotVersion;
        private final String requesterName;
        private final long expiresAtMs;
        private BackupProcess.ChunkRestoreRequest chunks;
        /** Recorded with the pre-restore backup. */
        private String note;

        private PendingRestoreRequest(Integer snapshotVersion, Integer environmentSnapshotVersion, String requesterName, long expiresAtMs) {
            this.snapshotVersion = snapshotVersion;
            this.environmentSnapshotVersion = environmentSnapshotVersion;
            this.requesterName = requesterName;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static String formatDuration(long durationMs) {
        long totalSeconds = Math.max(0L, durationMs / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;

        if (hours > 0L) {
            if (minutes > 0L) {
                return String.format("%dh %dm", hours, minutes);
            }
            return String.format("%dh %ds", hours, seconds);
        }
        if (minutes > 0L) {
            if (seconds > 0L) {
                return String.format("%dm %ds", minutes, seconds);
            }
            return String.format("%dm", minutes);
        }
        return String.format("%ds", seconds);
    }

    /**
     * /dragonbackup progress [on|off]: whether this player sees a progress bar above the
     * hotbar while a backup or restore runs (without a choice, only during restores).
     */
    private static int progressBar(CommandSender source, String word) {
        if (!source.isPlayer()) {
            source.sendMessage("§eOnly players see progress bars; /dragonbackup status shows the progress.");
            return 0;
        }
        if (word == null) {
            Boolean choice = DragonBackupPlayers.progress(source);
            source.sendMessage(choice == null ? "§aYou see a progress bar during restores (/dragonbackup progress on: during backups too)."
                : choice.booleanValue() ? "§aYou see a progress bar during backups and restores."
                : "§aYou see no progress bars; /dragonbackup status shows the progress.");
            return 1;
        }
        Boolean on = onOff(word);
        if (on == null) {
            return usage(source, PROGRESS_USAGE);
        }
        try {
            DragonBackupPlayers.setProgress(source, on);
        } catch (java.io.IOException e) {
            source.sendMessage("§cCould not save your choice: " + e.getMessage());
            return 0;
        }
        source.sendMessage(on.booleanValue() ? "§aYou now see a progress bar during backups and restores."
            : "§aYou no longer see progress bars; /dragonbackup status shows the progress.");
        return 1;
    }

    /**
     * /dragonbackup quiet [on|off]: scheduled backups that tell no one when they start and
     * finish (problems are still shown). Saved in the config, for every world.
     */
    private static int quietSchedule(CommandSender source, String word) {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        if (word == null) {
            source.sendMessage(cfg.quietScheduledBackups
                ? "§aScheduled backups are quiet: no messages when they start or finish, only problems."
                : "§aScheduled backups say when they start and finish (/dragonbackup quiet on: only problems).");
            return 1;
        }
        Boolean on = onOff(word);
        if (on == null) {
            return usage(source, QUIET_USAGE);
        }
        cfg.quietScheduledBackups = on.booleanValue();
        cfg.save();
        source.sendMessage(on.booleanValue()
            ? "§aScheduled backups are now quiet: no messages when they start or finish, only problems."
            : "§aScheduled backups now say when they start and finish.");
        return 1;
    }

    private static Boolean onOff(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        return w.equals("on") ? Boolean.TRUE : w.equals("off") ? Boolean.FALSE : null;
    }

    private static int showSchedule(ServerPlatform server, CommandSender source) {
        source.sendMessage(BackupScheduler.describeSchedule(server));
        return 1;
    }

    private static int setSchedule(ServerPlatform server, CommandSender source, int hours, int minutes) {

        if (hours < 0 || minutes < 0 || minutes > 59 || (hours == 0 && minutes == 0)) {
            source.sendMessage("§cSchedule interval must be at least 1 in-game minute, with minutes between 0 and 59.");
            return 0;
        }

        Integer previous = BackupScheduler.setSchedule(server, hours, minutes);
        if (previous != null) {
            source.sendMessage("§eOverwriting existing schedule of every " + BackupScheduler.formatScheduleInterval(previous.intValue()) + " in-game.");
        }
        source.sendMessage(BackupScheduler.describeSchedule(server));
        return 1;
    }

    private static int clearSchedule(ServerPlatform server, CommandSender source) {
        if (BackupScheduler.clearSchedule(server)) {
            source.sendMessage("§aScheduled backups disabled.");
        } else {
            source.sendMessage("§eScheduled backups were already disabled.");
        }
        return 1;
    }

    private static int pruneOrphaned(ServerPlatform server, CommandSender source, boolean includeAll) {

        if (BackupProcess.isBackupRunning()) {
            source.sendMessage("§eCannot prune orphaned artifacts while a backup is in progress.");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        source.sendMessage(
            includeAll
                ? "§aPruning orphaned artifacts in background..."
                : "§aPruning orphaned temp copies in background..."
        );

        new Thread(() -> {
            try {
                List<String> lines = BackupProcess.pruneOrphanedArtifacts(server, includeAll);
                server.execute(() -> {
                    if (lines.isEmpty()) {
                        source.sendMessage("§aPrune completed.");
                        return;
                    }
                    for (String line : lines) {
                        source.sendMessage("§a" + line);
                    }
                });
            } catch (Exception e) {
                Log.error("DragonBackup prune failed", e);
                server.execute(() -> source.sendMessage("§cPrune failed: " + e.getMessage()));
            }
        }, includeAll ? "DragonBackup-PruneAllTask" : "DragonBackup-PruneTempcopiesTask").start();

        return 1;
    }

    /** Checks a chunk range against the limit for the sender's level (level 1 backups, level 3 restores). */
    static boolean withinChunkLimit(CommandSender source, int level, int sideX, int sideZ, boolean restore) {
        int limit = DragonBackupPermissions.chunkRangeLimit(level, restore);
        if (limit < 0 || (sideX <= limit && sideZ <= limit)) {
            return true;
        }
        source.sendMessage("§cAt your permission level a chunk range " + (restore ? "restore" : "backup") + " may be at most " + limit
            + " chunks on a side; this one is " + sideX + " by " + sideZ + ".");
        return false;
    }

    static final String OP_USAGE = "/dragonbackup op <player> [level 0-4 (default 2) | default] | op list";
    static final String DEOP_USAGE = "/dragonbackup deop <player> [lower level -1 to 3 (default -1) | default]";

    /**
     * Sets a player's Dragon Backup permission level in dragonbackup-ops.json. A player with
     * level L may raise others to at most L - 1, and lower those at L - 1 or below; level 4
     * is given and taken only from the console, by a singleplayer host, or by editing the file.
     * The level "default" (with op or deop) removes the player's entry, so their op level decides again.
     */
    private static int changeLevel(ServerPlatform server, CommandSender source, int actorLevel, String[] args, boolean promote) {
        if (args.length < 2 || args.length > 3) {
            return usage(source, promote ? OP_USAGE : DEOP_USAGE);
        }
        boolean reset = args.length == 3 && args[2].equalsIgnoreCase("default");
        int newLevel = reset ? DragonBackupPermissions.NONE : args.length == 3
            ? integer(args[2], promote ? DragonBackupPermissions.INFO : DragonBackupPermissions.NONE,
                promote ? DragonBackupPermissions.RESTORE : DragonBackupPermissions.CHUNK_RESTORE)
            : (promote ? DragonBackupPermissions.BACKUP : DragonBackupPermissions.NONE);
        String uuid;
        String name;
        int current;
        CommandSender online = null;
        for (CommandSender player : server.onlinePlayers()) {
            if (player.name().equalsIgnoreCase(args[1])) {
                online = player;
            }
        }
        if (online != null) {
            if (online.isWorldHost()) {
                source.sendMessage("§e" + online.name() + " is this world's host and can always use every command.");
                return 0;
            }
            uuid = online.uuid();
            name = online.name();
            current = DragonBackupPermissions.level(server, online);
            if (reset) {
                newLevel = DragonBackupPermissions.withoutEntry(server, online);
            }
        } else {
            DragonBackupPermissions.Entry entry = DragonBackupPermissions.findByName(server, args[1]);
            if (entry == null) {
                source.sendMessage("§c" + args[1] + " is not online; a player is added while online.");
                return 0;
            }
            uuid = entry.uuid;
            name = entry.name;
            current = Math.max(DragonBackupPermissions.NONE, Math.min(DragonBackupPermissions.RESTORE, entry.level));
            if (reset && actorLevel < DragonBackupPermissions.OWNER) {
                source.sendMessage("§c" + name + " is not online, so the level their op level gives is unknown.");
                return 0;
            }
        }
        int highest = actorLevel - 1;
        if (newLevel > highest || current > highest) {
            source.sendMessage("§cYou can set levels up to " + highest + ", for players at level " + highest + " or below ("
                + name + " has level " + current + "). Level 4 is given or taken from the server console, by a singleplayer host,"
                + " or in " + DragonBackupPermissions.OPS_FILE_NAME + ".");
            return 0;
        }
        if (!reset && (promote ? newLevel <= current : newLevel >= current)) {
            source.sendMessage("§e" + name + " has level " + current + "; " + (promote ? "op raises it, deop lowers it." : "deop lowers it, op raises it."));
            return 0;
        }
        try {
            DragonBackupPermissions.set(server, uuid, name, reset ? null : Integer.valueOf(newLevel));
        } catch (java.io.IOException e) {
            Log.error("Could not write " + DragonBackupPermissions.OPS_FILE_NAME, e);
            source.sendMessage("§cCould not save the change: " + e.getMessage());
            return 0;
        }
        Log.info("{} set the Dragon Backup permission level of {} to {}", source.name(), name, reset ? "the default" : newLevel);
        String result;
        if (!reset) {
            result = " now has Dragon Backup permission level " + newLevel + " (" + DragonBackupPermissions.describe(newLevel) + ").";
        } else if (online != null) {
            result = " is back to the level their op level gives: " + newLevel + " (" + DragonBackupPermissions.describe(newLevel) + ").";
        } else {
            result = " was removed from " + DragonBackupPermissions.OPS_FILE_NAME + "; their op level decides their level.";
        }
        source.sendMessage("§a[DragonBackup] " + name + result);
        if (online != null) {
            online.refreshCommands();
        }
        if (online != null && !online.name().equals(source.name())) {
            online.sendMessage("§e[DragonBackup] " + source.name() + " set your Dragon Backup permission level to " + newLevel + " ("
                + DragonBackupPermissions.describe(newLevel) + ").");
        }
        return 1;
    }

    private static int listPermissions(ServerPlatform server, CommandSender source) {
        int[] levels = DragonBackupPermissions.opLevels();
        StringBuilder mapping = new StringBuilder();
        for (int i = 0; i < levels.length; i++) {
            mapping.append(i == 0 ? "" : ", ").append(i).append(": op ").append(levels[i] > 4 ? "-" : String.valueOf(levels[i]));
        }
        source.sendMessage("§6[DragonBackup] Minecraft op level needed for each level: " + mapping);
        List<DragonBackupPermissions.Entry> entries = DragonBackupPermissions.list(server);
        if (entries.isEmpty()) {
            source.sendMessage("§eNo players are listed in " + DragonBackupPermissions.OPS_FILE_NAME + ".");
        }
        for (DragonBackupPermissions.Entry e : entries) {
            source.sendMessage("§a" + (e.name != null ? e.name : e.uuid) + ": level " + e.level + " ("
                + DragonBackupPermissions.describe(e.level) + ")");
        }
        return 1;
    }

    private static String displaySnapshotName(String name) {
        return name == null || name.trim().isEmpty() ? "-" : name;
    }

    private static void sendEnvironmentIssueMessages(CommandSender source, String envIssue) {
        source.sendMessage("§cDragon Backup cannot run: " + envIssue);
    }

}
