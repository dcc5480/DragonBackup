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
    private static volatile long setupConfirmUntilMs = 0L;
    private static volatile long startAllConfirmUntilMs = 0L;
    private static volatile boolean setupRunning = false;
    private static volatile PendingRestoreRequest pendingRestoreRequest = null;

    private static final List<String> SUBCOMMANDS = Arrays.asList("start", "status", "list", "restore", "schedule", "prune", "setup",
        "op", "deop", "help");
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
                return DragonBackupPermissions.BACKUP;
            case "restore":
                if (second.equals("help") || second.equals("confirm")) {
                    return DragonBackupPermissions.INFO;
                }
                return second.equals("chunks") ? DragonBackupPermissions.CHUNK_RESTORE : DragonBackupPermissions.RESTORE;
            case "schedule":
                return args.length == 1 ? DragonBackupPermissions.INFO : DragonBackupPermissions.BACKUP;
            case "prune":
            case "setup":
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
                case "start":
                    if (args.length == 1) {
                        return startBackup(server, source);
                    }
                    if (args.length == 2 && isEnvironmentWord(args[1])) {
                        return startEnvironmentBackup(server, source);
                    }
                    if (args.length == 2 && args[1].equalsIgnoreCase("all")) {
                        return startAllBackups(server, source);
                    }
                    return usage(source, "/dragonbackup start [environment|all]");
                case "status":
                    return showStatus(server, source, level);
                case "list": {
                    boolean environment = args.length > 1 && isEnvironmentWord(args[1]);
                    int pageIndex = environment ? 2 : 1;
                    if (args.length > pageIndex + 1) {
                        return usage(source, "/dragonbackup list [environment] [page]");
                    }
                    int page = args.length > pageIndex ? integer(args[pageIndex], 1, Integer.MAX_VALUE) : 1;
                    return listSnapshots(server, source, environment, page);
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
                    if (args.length == 3 && isEnvironmentWord(args[1])) {
                        return prepareEnvironmentRestore(server, source, integer(args[2], 0, Integer.MAX_VALUE));
                    }
                    if (args.length == 2) {
                        return prepareRestore(server, source, integer(args[1], 0, Integer.MAX_VALUE), null);
                    }
                    if (args.length == 3) {
                        return prepareRestore(server, source, integer(args[1], 0, Integer.MAX_VALUE),
                            Integer.valueOf(integer(args[2], 0, Integer.MAX_VALUE)));
                    }
                    return usage(source, "/dragonbackup restore help [page] | <world snapshot> [environment snapshot] | environment <snapshot> | "
                        + CHUNKS_USAGE + " | confirm");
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
                case "setup":
                    return setupEnvironment(server, source);
                case "op":
                    if (args.length == 2 && args[1].equalsIgnoreCase("list")) {
                        return listPermissions(source);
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
                options = Arrays.asList("environment", "all");
            } else if (args.length == 2 && sub.equals("list")) {
                options = Collections.singletonList("environment");
            } else if (args.length == 2 && sub.equals("restore")) {
                options = Arrays.asList("help", "confirm", "environment", "chunks");
            } else if (args.length >= 8 && sub.equals("restore") && args[1].equalsIgnoreCase("chunks")) {
                options = Arrays.asList("overworld", "the_nether", "the_end", "force");
            } else if (args.length == 2 && sub.equals("schedule")) {
                options = Collections.singletonList("off");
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
        source.sendMessage("§e/dragonbackup list [environment] [page]");
        if (level >= DragonBackupPermissions.BACKUP) {
            source.sendMessage("§e/dragonbackup start [environment|all]");
        }
        if (level >= DragonBackupPermissions.CHUNK_RESTORE) {
            source.sendMessage("§e/dragonbackup restore help [page]");
            source.sendMessage("§e" + CHUNKS_USAGE);
        }
        if (level >= DragonBackupPermissions.RESTORE) {
            source.sendMessage("§e/dragonbackup restore <world snapshot> [environment snapshot] | environment <snapshot>");
        }
        if (level >= DragonBackupPermissions.CHUNK_RESTORE) {
            source.sendMessage("§e/dragonbackup restore confirm");
        }
        source.sendMessage(level >= DragonBackupPermissions.BACKUP ? "§e/dragonbackup schedule [off | <hours> [minutes]]"
            : "§e/dragonbackup schedule");
        if (level >= DragonBackupPermissions.RESTORE) {
            source.sendMessage("§e/dragonbackup prune orphaned <tempcopies|all>");
        }
        if (level >= DragonBackupPermissions.CHUNK_BACKUP) {
            source.sendMessage("§e" + OP_USAGE);
            source.sendMessage("§e" + DEOP_USAGE);
        }
        return 1;
    }

    private static int startBackup(ServerPlatform server, CommandSender source) {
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

        BackupProcess.startBackup(server, "Manual backup");

        return 1;
    }

    private static int startAllBackups(ServerPlatform server, CommandSender source) {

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
        if (!BackupProcess.startAllWorldBackups(server, "All-world backup")) {
            source.sendMessage("§eCould not start the all-world backup because another operation is already in progress.");
            return 0;
        }
        return 1;
    }

    private static int startEnvironmentBackup(ServerPlatform server, CommandSender source) {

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

        if (!BackupProcess.startEnvironmentBackup(server, "Manual environment backup")) {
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
        if (BackupProcess.isBackupRunning()) {
            source.sendMessage("§aBackup in progress...");
            long runningFor = BackupProcess.getRunningOperationDurationMillis();
            if (runningFor >= 0L) {
                source.sendMessage("§aRunning for: " + formatDuration(runningFor));
            }
        } else if (BackupProcess.isRestoreRunning()) {
            source.sendMessage("§aRestore in progress...");
            long runningFor = BackupProcess.getRunningOperationDurationMillis();
            if (runningFor >= 0L) {
                source.sendMessage("§aRunning for: " + formatDuration(runningFor));
            }
        } else if (setupRunning) {
            source.sendMessage("§eSetup in progress...");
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

    private static int prepareRestore(ServerPlatform server, CommandSender source, int snapshotVersion, Integer environmentSnapshotVersion) {
        return prepareRestoreRequest(server, source, Integer.valueOf(snapshotVersion), environmentSnapshotVersion);
    }

    private static int prepareEnvironmentRestore(ServerPlatform server, CommandSender source, int environmentSnapshotVersion) {
        return prepareRestoreRequest(server, source, null, Integer.valueOf(environmentSnapshotVersion));
    }

    private static int prepareRestoreRequest(ServerPlatform server, CommandSender source, Integer snapshotVersion, Integer environmentSnapshotVersion) {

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

    static final String CHUNKS_USAGE = "/dragonbackup restore chunks <snapshot> <x1> <z1> <x2> <z2> [dimension] [force]";

    /**
     * Restore of a rectangle of chunks (block coordinates, as on the F3 screen) from a world
     * snapshot, keeping the rest of the world as it is. The engine first checks the request
     * against the live world; if it refuses (chunks saved by a newer Minecraft version,
     * conflicting block ids), adding force restores anyway.
     */
    private static int prepareChunkRestore(ServerPlatform server, CommandSender source, String[] args, int level) {
        if (args.length < 7 || args.length > 9) {
            return usage(source, CHUNKS_USAGE);
        }
        int snapshot = integer(args[2], 0, Integer.MAX_VALUE);
        int x1 = integer(args[3], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int z1 = integer(args[4], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int x2 = integer(args[5], Integer.MIN_VALUE, Integer.MAX_VALUE);
        int z2 = integer(args[6], Integer.MIN_VALUE, Integer.MAX_VALUE);
        String dimension = "overworld";
        boolean force = false;
        boolean dimensionGiven = false;
        for (int i = 7; i < args.length; i++) {
            if (args[i].equalsIgnoreCase("force")) {
                force = true;
            } else if (!dimensionGiven) {
                dimension = args[i];
                dimensionGiven = true;
            } else {
                return usage(source, CHUNKS_USAGE);
            }
        }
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
            server.execute(() -> reportChunkRestoreCheck(source, request, result));
        }, "DragonBackup-ChunkRestoreCheck");
        check.setDaemon(true);
        check.start();
        return 1;
    }

    private static void reportChunkRestoreCheck(CommandSender source, BackupProcess.ChunkRestoreRequest request,
                                                BackupProcess.ChunkRestoreCheck result) {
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
        pendingRestoreRequest = pending;
        source.sendMessage("§6[DragonBackup] The rest of the world stays as it is now. Like a world restore, this backs up the "
            + "world first, then closes it to put the chunks back.");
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
            if (!BackupProcess.startChunkRestore(server, request.chunks)) {
                source.sendMessage("§eCould not start the restore because another operation is already in progress.");
                return 0;
            }
            source.sendMessage("§a[DragonBackup] Starting restore of " + request.chunks.describe() + " from snapshot #"
                + request.chunks.snapshotVersion + "...");
            return 1;
        }
        boolean started = request.snapshotVersion != null
            ? BackupProcess.startRestore(server, request.snapshotVersion.intValue(), request.environmentSnapshotVersion)
            : BackupProcess.startEnvironmentRestore(server, request.environmentSnapshotVersion.intValue());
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
        lines.add("/dragonbackup restore confirm");
        lines.add("/dragonbackup restore help <page>");
        lines.add("A restore always runs a pre-restore backup of the current world and environment first.");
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

    private static int setupEnvironment(ServerPlatform server, CommandSender source) {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        if (!cfg.autoSetupVenv && !cfg.autoCloneRepo) {
            source.sendMessage("§eAutomatic setup is disabled in config. Enable autoSetupVenv or autoCloneRepo first.");
            return 0;
        }

        if (setupRunning) {
            source.sendMessage("§eSetup is already running.");
            return 0;
        }

        String issue = BackupProcess.getEnvironmentIssue();
        if (issue == null) {
            source.sendMessage("§aSetup already complete. Environment is ready.");
            return 1;
        }

        long now = System.currentTimeMillis();
        if (now > setupConfirmUntilMs) {
            setupConfirmUntilMs = now + 60000;
            source.sendMessage("§6Setup will run external commands (git clone, python -m venv, pip install)." );
            source.sendMessage("§6Run /dragonbackup setup again within 60s to proceed.");
            return 1;
        }

        setupConfirmUntilMs = 0L;
        setupRunning = true;
                source.sendMessage("§aStarting setup in background...");

        new Thread(() -> {
            try {
                BackupProcess.setupEnvironment();
                if (server != null) {
                    server.execute(() -> source.sendMessage("§aSetup complete. Prerequisites are ready."));
                }
            } catch (Exception e) {
                Log.error("DragonBackup setup failed", e);
                if (server != null) {
                    server.execute(() -> source.sendMessage("§cSetup failed: " + e.getMessage()));
                }
            } finally {
                setupRunning = false;
            }
        }, "DragonBackup-SetupTask").start();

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
     * The level "default" removes the player's entry, so their op level decides again.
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
                newLevel = DragonBackupPermissions.fromOpLevel(online.permissionLevel());
            }
        } else {
            DragonBackupPermissions.Entry entry = DragonBackupPermissions.findByName(args[1]);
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
            DragonBackupPermissions.set(uuid, name, reset ? null : Integer.valueOf(newLevel));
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

    private static int listPermissions(CommandSender source) {
        int[] levels = DragonBackupPermissions.opLevels();
        StringBuilder mapping = new StringBuilder();
        for (int i = 0; i < levels.length; i++) {
            mapping.append(i == 0 ? "" : ", ").append(i).append(": op ").append(levels[i] > 4 ? "-" : String.valueOf(levels[i]));
        }
        source.sendMessage("§6[DragonBackup] Minecraft op level needed for each level: " + mapping);
        List<DragonBackupPermissions.Entry> entries = DragonBackupPermissions.list();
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
        source.sendMessage("§ePrerequisites not ready: " + envIssue);
        DragonBackupConfig cfg = DragonBackupConfig.load();
        if (cfg.autoSetupVenv || cfg.autoCloneRepo) {
            source.sendMessage("§eRun /dragonbackup setup twice to initialize prerequisites.");
        } else {
            source.sendMessage("§eEnable autoSetupVenv/autoCloneRepo or configure pythonPath/projectRoot.");
        }
    }

}
