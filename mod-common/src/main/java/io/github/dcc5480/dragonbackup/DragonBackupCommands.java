package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.Position;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The /dragonbackup command, shared by every loader. Each platform registers "dragonbackup" with
 * its own command system and passes the arguments here as words; {@link #complete}
 * provides tab completion.
 */
public final class DragonBackupCommands {
    /** The command and its short alias. */
    public static final String[] NAMES = {"dragonbackup", "dbackup"};
    private static final long RESTORE_CONFIRM_WINDOW_MS = 600000L;
    private static final long START_ALL_CONFIRM_WINDOW_MS = 60000L;
    private static volatile long startAllConfirmUntilMs = 0L;
    private static volatile PendingRestoreRequest pendingRestoreRequest = null;
    /** Chunk range commands waiting for their player to mark the corners, by player. */
    private static final Map<String, MarkSession> markSessions = new ConcurrentHashMap<String, MarkSession>();

    private static final List<String> SUBCOMMANDS = Arrays.asList("start", "status", "problems", "progress", "list", "info", "note", "restore",
        "schedule", "quiet", "cancel", "mark", "prune", "op", "deop", "help");
    private static final List<String> ENVIRONMENT_WORDS = Arrays.asList("environment", "env", "envs", "environments");

    private DragonBackupCommands() {
    }

    /** The subcommands, as tab completion offers them. */
    static List<String> subcommands() {
        return SUBCOMMANDS;
    }

    /**
     * Forgets restore and start-all requests waiting for confirmation (when a world starts:
     * a request made before a singleplayer world was closed and opened again, or before a
     * server restart, is not confirmed by accident).
     */
    static void forgetPendingConfirmations() {
        pendingRestoreRequest = null;
        startAllConfirmUntilMs = 0L;
        markSessions.clear();
    }

    /**
     * Who may use /dragonbackup at all: anyone with Dragon Backup permission level 0 or more
     * (see {@link DragonBackupPermissions}). Each subcommand then needs its own level.
     */
    public static boolean canUse(ServerPlatform server, CommandSender source) {
        return DragonBackupPermissions.level(server, source) >= DragonBackupPermissions.INFO;
    }

    /** The same for loaders that tell only the op level of who is asking (see {@link DragonBackupPermissions#offered}). */
    public static boolean offered(ServerPlatform server, java.util.function.IntPredicate hasOpLevel) {
        return DragonBackupPermissions.offered(server, hasOpLevel);
    }

    /** /dragonbackup <command> help [page]: longer, "help" is the first word of a note (start help me find it). */
    private static boolean asksForHelp(String[] args) {
        return args.length >= 2 && args.length <= 3 && args[1].equalsIgnoreCase("help") && !args[0].equalsIgnoreCase("help");
    }

    /** The Dragon Backup permission level a command needs (restore confirm checks the request's own level). */
    static int requiredLevel(String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "help";
        String second = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        if (asksForHelp(args)) {
            return DragonBackupPermissions.INFO;
        }
        switch (sub) {
            case "start":
                return second.equals("chunks") ? DragonBackupPermissions.CHUNK_BACKUP : DragonBackupPermissions.BACKUP;
            case "restore":
                if (second.equals("help") || second.equals("confirm") || second.equals("cancel")) {
                    return DragonBackupPermissions.INFO;
                }
                return second.equals("chunks") ? DragonBackupPermissions.CHUNK_RESTORE : DragonBackupPermissions.RESTORE;
            case "schedule":
            case "quiet":
                // Changing them affects every backup to come, so they need more than one backup does.
                return args.length == 1 ? DragonBackupPermissions.INFO : DragonBackupPermissions.CHUNK_RESTORE;
            case "note":
                return DragonBackupPermissions.BACKUP;
            case "mark":
                return DragonBackupPermissions.CHUNK_BACKUP;  // the command it completes checks its own level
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
    public static int execute(ServerPlatform server, CommandSender sender, String[] args) {
        // Players see paths shortened (ChatPaths); the console sees them whole.
        CommandSender source = ChatPaths.forPlayers(sender);
        if (server == null) {
            source.sendMessage("§cDragon Backup: the server is not available.");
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
            if (asksForHelp(args)) {
                // /dragonbackup <command> help [page]
                return sendCommandHelp(server, source, sub, args.length == 3 ? integer(args[2], 1, Integer.MAX_VALUE) : 1);
            }
            if (readsBackups(args)) {
                String storeMissing = StoreLocation.unavailable();
                if (storeMissing != null) {
                    source.sendMessage("§c" + storeMissing);
                    return 0;
                }
            }
            switch (sub) {
                case "start": {
                    if (args.length > 1 && args[1].equalsIgnoreCase("chunks")) {
                        if (args.length > 2 && args[2].equalsIgnoreCase("mark")) {
                            return beginMarking(source, args, 2);
                        }
                        return startChunkBackup(server, source, args, level);
                    }
                    boolean environment = args.length > 1 && isEnvironmentWord(args[1]);
                    boolean all = args.length > 1 && args[1].equalsIgnoreCase("all");
                    int next = environment || all ? 2 : 1;
                    boolean force = args.length > next && args[next].equalsIgnoreCase("force");
                    BackupRequest request = BackupRequest.from(source, note(args, force ? next + 1 : next));
                    request.force = force;
                    if (environment) {
                        return startEnvironmentBackup(server, source, request);
                    }
                    return all ? startAllBackups(server, source, request) : startBackup(server, source, request);
                }
                case "status":
                    return showStatus(server, source, level);
                case "problems":
                    if (args.length > 2) {
                        return usage(source, "/dragonbackup problems [page]");
                    }
                    return showProblems(server, source, args.length == 2 ? integer(args[1], 1, Integer.MAX_VALUE) : 1);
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
                case "mark":
                    if (args.length > 1) {
                        return usage(source, "/dragonbackup mark");
                    }
                    return mark(server, source);
                case "cancel":
                    if (args.length > 1) {
                        return usage(source, "/dragonbackup cancel");
                    }
                    return cancel(server, source, level, false);
                case "help":
                    if (args.length > 1 && !isInteger(args[1])) {
                        if (args.length > 3) {
                            return usage(source, "/dragonbackup help [<command>] [page]");
                        }
                        return sendCommandHelp(server, source, args[1].toLowerCase(Locale.ROOT),
                            args.length == 3 ? integer(args[2], 1, Integer.MAX_VALUE) : 1);
                    }
                    return sendHelp(source, level, args.length > 1 ? integer(args[1], 1, Integer.MAX_VALUE) : 1);
                case "restore":
                    if (args.length == 2 && args[1].equalsIgnoreCase("cancel")) {
                        return cancel(server, source, level, true);
                    }
                    if (args.length == 2 && args[1].equalsIgnoreCase("confirm")) {
                        return confirmRestore(server, source, level);
                    }
                    if (args.length >= 4 && args[1].equalsIgnoreCase("chunks") && args[3].equalsIgnoreCase("mark")) {
                        integer(args[2], 0, Integer.MAX_VALUE);
                        return beginMarking(source, args, 3);
                    }
                    if (args.length >= 2 && args[1].equalsIgnoreCase("chunks")) {
                        return prepareChunkRestore(server, source, args, level);
                    }
                    if (args.length >= 3 && isEnvironmentWord(args[1])) {
                        boolean force = isForce(args, 3);
                        return prepareRestoreRequest(server, source, null, Integer.valueOf(integer(args[2], 0, Integer.MAX_VALUE)), force,
                            note(args, force ? 4 : 3));
                    }
                    if (args.length >= 2 && !isEnvironmentWord(args[1])) {
                        // A number after the snapshot is the environment snapshot, with or without the word
                        // environment before it (restore 42 17, restore 42 env 17); then force; other words are a note.
                        int envAt = args.length >= 3 && isInteger(args[2]) ? 2
                            : args.length >= 4 && isEnvironmentWord(args[2]) && isInteger(args[3]) ? 3 : -1;
                        int at = envAt < 0 ? 2 : envAt + 1;
                        boolean force = isForce(args, at);
                        return prepareRestoreRequest(server, source, Integer.valueOf(integer(args[1], 0, Integer.MAX_VALUE)),
                            envAt < 0 ? null : Integer.valueOf(integer(args[envAt], 0, Integer.MAX_VALUE)), force,
                            note(args, force ? at + 1 : at));
                    }
                    return usage(source, "/dragonbackup restore help [page] | <world snapshot> [environment snapshot] [note] | "
                        + "environment <snapshot> [note] | " + CHUNKS_USAGE + " | confirm | cancel");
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
                    return sendHelp(source, level, 1);
            }
        } catch (NumberFormatException e) {
            source.sendMessage("§c" + e.getMessage());
            return 0;
        }
    }

    /**
     * Whether a command reads or writes backups (and so needs their folder): not status,
     * help, settings, cancelling, or marking corners.
     */
    static boolean readsBackups(String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "help";
        boolean chunks = args.length > 1 && args[1].equalsIgnoreCase("chunks");
        if (chunks && ((sub.equals("start") && args.length > 2 && args[2].equalsIgnoreCase("mark"))
                || (sub.equals("restore") && args.length > 3 && args[3].equalsIgnoreCase("mark")))) {
            return false;
        }
        if (sub.equals("restore") && args.length == 2 && args[1].equalsIgnoreCase("cancel")) {
            return false;
        }
        return Arrays.asList("start", "list", "info", "note", "restore", "prune").contains(sub);
    }

    /** Who a command came from, for a restore's confirmation: a player's UUID, else the console, else a name. */
    static String requester(CommandSender source) {
        if (source.uuid() != null && !source.uuid().isEmpty()) {
            return "uuid:" + source.uuid();
        }
        return source.isConsole() ? "console" : "name:" + source.name();
    }

    /** Tab completion for the word being typed ({@code args} includes it, possibly empty). */
    public static List<String> complete(String[] args) {
        List<String> options;
        if (args.length <= 1) {
            options = SUBCOMMANDS;
        } else {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (args.length == 2 && sub.equals("start")) {
                options = Arrays.asList("environment", "all", "chunks", "force");
            } else if (args.length == 3 && sub.equals("start") && (isEnvironmentWord(args[1]) || args[1].equalsIgnoreCase("all"))) {
                options = Collections.singletonList("force");
            } else if (args.length == 3 && sub.equals("start") && args[1].equalsIgnoreCase("chunks")) {
                options = Collections.singletonList("mark");
            } else if (args.length == 4 && sub.equals("start") && args[1].equalsIgnoreCase("chunks") && args[2].equalsIgnoreCase("mark")) {
                options = Collections.singletonList("force");
            } else if (args.length == 4 && sub.equals("restore") && args[1].equalsIgnoreCase("chunks")) {
                options = Collections.singletonList("mark");
            } else if (args.length == 7 && sub.equals("start") && args[1].equalsIgnoreCase("chunks")) {
                options = Arrays.asList("overworld", "the_nether", "the_end", "force");
            } else if (args.length == 8 && sub.equals("start") && args[1].equalsIgnoreCase("chunks") && isDimensionWord(args[6])) {
                options = Collections.singletonList("force");
            } else if (args.length == 2 && (sub.equals("list") || sub.equals("info") || sub.equals("note"))) {
                options = Collections.singletonList("environment");
            } else if (args.length == 2 && sub.equals("restore")) {
                options = Arrays.asList("help", "confirm", "cancel", "environment", "chunks");
            } else if (sub.equals("restore") && args.length >= 3 && !args[1].equalsIgnoreCase("chunks") && isRestoreForceSpot(args)) {
                options = Collections.singletonList("force");
            } else if (args.length >= 8 && sub.equals("restore") && args[1].equalsIgnoreCase("chunks")) {
                options = Arrays.asList("overworld", "the_nether", "the_end", "force");
            } else if (args.length == 2 && sub.equals("help")) {
                options = new ArrayList<String>(SUBCOMMANDS);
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

    /** Whether the word being typed (the last) is where restore's force goes. */
    private static boolean isRestoreForceSpot(String[] args) {
        int last = args.length - 1;
        if (isEnvironmentWord(args[1])) {
            return last == 3 && isInteger(args[2]);
        }
        return isInteger(args[1]) && (last == 2 || (last == 3 && isInteger(args[2])));
    }

    private static boolean isForce(String[] args, int at) {
        return args.length > at && args[at].equalsIgnoreCase("force");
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

    /** Why a command that starts something is refused: label is what runs (getRunningOperationLabel). */
    private static String busy(String label) {
        return "§eWait for the running " + (label != null ? label : "backup") + " to end (/dragonbackup status shows how far it is).";
    }

    private static int usage(CommandSender source, String usage) {
        source.sendMessage("§eUsage: " + usage);
        return 0;
    }

    /** The commands the sender's level allows, a page at a time for players. */
    private static int sendHelp(CommandSender source, int level, int page) {
        List<String> lines = new ArrayList<String>();
        lines.add("/dragonbackup status");
        lines.add("/dragonbackup problems [page]");
        lines.add(PROGRESS_USAGE);
        lines.add("/dragonbackup list [environment] [page]");
        lines.add(INFO_USAGE);
        if (level >= DragonBackupPermissions.BACKUP) {
            lines.add("/dragonbackup start [environment|all] [note]");
            lines.add(NOTE_USAGE);
        }
        if (level >= DragonBackupPermissions.CHUNK_BACKUP) {
            lines.add(CHUNK_BACKUP_USAGE);
            lines.add(MARK_BACKUP_USAGE);
        }
        if (level >= DragonBackupPermissions.RESTORE) {
            lines.add(RESTORE_USAGE);
            lines.add(ENVIRONMENT_RESTORE_USAGE);
        }
        if (level >= DragonBackupPermissions.CHUNK_RESTORE) {
            lines.add(CHUNKS_USAGE);
            lines.add(MARK_RESTORE_USAGE);
            lines.add("/dragonbackup restore confirm | cancel");
            lines.add("/dragonbackup restore help [page]");
        }
        if (level >= DragonBackupPermissions.CHUNK_BACKUP) {
            lines.add("/dragonbackup mark (a corner, for the two commands with mark)");
            lines.add("/dragonbackup cancel (a running backup or restore)");
        }
        lines.add(level >= DragonBackupPermissions.CHUNK_RESTORE ? "/dragonbackup schedule [off | <hours> [minutes]]" : "/dragonbackup schedule");
        lines.add(level >= DragonBackupPermissions.CHUNK_RESTORE ? QUIET_USAGE : "/dragonbackup quiet");
        if (level >= DragonBackupPermissions.RESTORE) {
            lines.add("/dragonbackup prune orphaned <tempcopies|all>");
        }
        if (level >= DragonBackupPermissions.CHUNK_BACKUP) {
            lines.add(OP_USAGE);
            lines.add(DEOP_USAGE);
        }
        List<String> colored = new ArrayList<String>();
        for (String line : lines) {
            colored.add("§e" + line);
        }
        colored.add("§7/dragonbackup help <command>: what one command does");
        ChatPages.send(source, "Commands", colored, page, "/dragonbackup help");
        return 1;
    }

    /** /dragonbackup help <command> [page], or /dragonbackup <command> help [page]. */
    private static int sendCommandHelp(ServerPlatform server, CommandSender source, String command, int page) {
        if (command.equals("restore")) {
            return sendRestoreHelp(server, source, page);
        }
        List<String> lines = CommandHelp.lines(command);
        if (lines == null) {
            source.sendMessage("§eThere is no /dragonbackup " + command + "; /dragonbackup help lists the commands.");
            return 0;
        }
        List<String> colored = new ArrayList<String>();
        for (String line : lines) {
            colored.add("§e" + line);
        }
        ChatPages.send(source, "/dragonbackup " + command, colored, page, "/dragonbackup help " + command);
        return 1;
    }

    private static int startBackup(ServerPlatform server, CommandSender source, BackupRequest request) {
        Log.info("Start command received from: {}", source.name());

        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).");
            return 0;
        }

        if (!DragonBackupConfig.isEnabled()) {
            source.sendMessage("§cBackups are turned off (backupEnabled is false in Dragon Backup's settings).");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage(busy(label));
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        Log.info("Backup triggered by: {}", source.name());

        BackupProcess.startBackup(server, "Manual backup", request);

        return 1;
    }

    /**
     * A backup of a rectangle of chunks (block coordinates, as on the F3 screen): saving
     * pauses only while those chunks are copied, and the snapshot lists the rest of the
     * world as the one before it.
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
        boolean force = i < args.length && args[i].equalsIgnoreCase("force");
        if (force) {
            i++;
        }
        BackupProcess.ChunkRestoreRequest range = new BackupProcess.ChunkRestoreRequest(-1, x1, z1, x2, z2, dimension, false);
        if (!withinChunkLimit(source, level, range.sideX(), range.sideZ(), false)) {
            return 0;
        }
        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).");
            return 0;
        }
        if (!DragonBackupConfig.isEnabled()) {
            source.sendMessage("§cBackups are turned off (backupEnabled is false in Dragon Backup's settings).");
            return 0;
        }
        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }
        BackupRequest request = BackupRequest.from(source, note(args, i));
        request.force = force;
        if (!BackupProcess.startChunkBackup(server, range, request)) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage(busy(label));
            return 0;
        }
        source.sendMessage("§a[DragonBackup] Backing up " + range.describe() + "...");
        if (range.roundingNote() != null) {
            source.sendMessage("§7" + range.roundingNote());
        }
        return 1;
    }

    /** DIM7 (an old Forge dimension) means its folder DIM7/region; other dimension words as given. */
    private static String dimensionArgument(String word) {
        return word.matches("(?i)dim-?\\d+") ? "DIM" + word.substring(3) + "/region" : word;
    }

    private static int startAllBackups(ServerPlatform server, CommandSender source, BackupRequest request) {

        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).");
            return 0;
        }

        if (!DragonBackupConfig.isEnabled()) {
            source.sendMessage("§cBackups are turned off (backupEnabled is false in Dragon Backup's settings).");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage(busy(label));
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
            source.sendMessage("§6[DragonBackup] Run /dragonbackup start all again within 60s to proceed (/dragonbackup cancel: don't).");
            // The estimates walk every world: not on the server thread, which would stand still.
            Thread estimate = new Thread(() -> {
                List<String> warnings = BackupProcess.getAllWorldBackupSpaceWarnings(server);
                try {
                    server.execute(() -> {
                        for (String warning : warnings) {
                            source.sendMessage("§e" + warning);
                        }
                    });
                } catch (IllegalStateException e) {
                    Log.info("The server stopped before the space estimate was done");
                }
            }, "DragonBackup-SpaceEstimate");
            estimate.setDaemon(true);
            estimate.start();
            return 1;
        }

        startAllConfirmUntilMs = 0L;
        if (!BackupProcess.startAllWorldBackups(server, "All-world backup", request)) {
            source.sendMessage("§eCould not start the all-world backup: another backup or restore was started just before.");
            return 0;
        }
        return 1;
    }

    private static int startEnvironmentBackup(ServerPlatform server, CommandSender source, BackupRequest request) {

        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).");
            return 0;
        }

        if (!DragonBackupConfig.isEnabled()) {
            source.sendMessage("§cBackups are turned off (backupEnabled is false in Dragon Backup's settings).");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage(busy(label));
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        if (!BackupProcess.startEnvironmentBackup(server, "Manual environment backup", request)) {
            source.sendMessage("§eCould not start the environment backup: another backup or restore was started just before.");
            return 0;
        }
        return 1;
    }

    private static int showStatus(ServerPlatform server, CommandSender source, int level) {
        if (server != null && !DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§eBackups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).");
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
            source.sendMessage("§eNo backup or restore is running.");
            String envIssue = BackupProcess.getEnvironmentIssue();
            if (envIssue != null) {
                sendEnvironmentIssueMessages(source, envIssue);
            }
        }
        String storeMissing = StoreLocation.unavailable();
        if (storeMissing != null) {
            source.sendMessage("§c" + storeMissing);
        }
        long sinceLastBackupTicks = BackupProcess.getTimeSinceLastSuccessfulBackupTicks(server);
        if (sinceLastBackupTicks >= 0L) {
            source.sendMessage(
                "§aPrevious successful backup: " + BackupScheduler.formatGameplayDuration(sinceLastBackupTicks) + " of play ago."
            );
        } else {
            source.sendMessage("§eNo successful backups have been recorded in this world yet.");
        }
        source.sendMessage(BackupScheduler.describeSchedule(server));
        String problems = RecentProblems.notice(server, source);
        if (problems != null) {
            source.sendMessage(problems);
        }
        return 1;
    }

    private static int showProblems(ServerPlatform server, CommandSender source, int page) {
        List<String> lines = RecentProblems.lines(server, source);
        if (lines.isEmpty()) {
            source.sendMessage("§aNo errors or warnings from this world's backups and restores.");
            return 1;
        }
        ChatPages.send(source, "Recent problems (UTC)", lines, page, "/dragonbackup problems");
        return 1;
    }

    /**
     * A first line for the console and RCON before a reply that comes later, from another
     * thread: an RCON client waits for a reply to each command, and some servers (Forge
     * 1.20.6) send none for a command that wrote nothing while it ran. Players get none, as
     * the answer follows within moments.
     */
    private static void acknowledge(CommandSender source, String what) {
        if (source.isConsole()) {
            source.sendMessage("§7[DragonBackup] " + what);
        }
    }

    private static int listSnapshots(ServerPlatform server, CommandSender source, boolean environment, int requestedPage) {

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        String title = (environment ? "Environment backups" : "Backups") + " (UTC)";
        String pageCommand = "/dragonbackup list" + (environment ? " environment" : "");
        acknowledge(source, "Reading the backups...");
        Thread worker = new Thread(() -> {
            List<String> lines = new ArrayList<String>();
            String failure = null;
            int count = 0;
            try {
                // A player sees one page, so only its snapshots are read; the console sees all.
                List<Integer> versions = BackupProcess.snapshotNumbers(server, environment);
                count = versions.size();
                boolean page = source.isPlayer();
                int size = ChatPages.pageSize(count, title, pageCommand);
                for (BackupProcess.SnapshotListEntry entry : versions.isEmpty() ? Collections.<BackupProcess.SnapshotListEntry>emptyList()
                        : BackupProcess.readSnapshots(server, environment, page ? ChatPages.pageOf(versions, size, requestedPage) : null)) {
                    String line = listLine(entry);
                    lines.add(page ? ChatPages.oneRow(line) : line);
                }
            } catch (Exception e) {
                Log.error("Failed to list snapshots", e);
                failure = "§cFailed to list backups: " + e.getMessage();
            }
            String error = failure;
            int total = count;
            server.execute(() -> {
                if (error != null) {
                    source.sendMessage(error);
                } else if (total == 0) {
                    source.sendMessage(noBackupsYet(environment));
                } else {
                    int size = ChatPages.pageSize(total, title, pageCommand);
                    source.sendMessage(source.isPlayer() ? ChatPages.header(title, ChatPages.pageNumber(total, size, requestedPage),
                        ChatPages.pageCount(total, size), pageCommand) : "§6[DragonBackup] " + title);
                    for (String line : lines) {
                        source.sendMessage(line);
                    }
                }
            });
        }, "DragonBackup-List");
        worker.setDaemon(true);
        worker.start();
        return 1;
    }

    /** A line of list: number, time and name (what kind of backup it is). The note, often longer than a line, is info's. */
    static String listLine(BackupProcess.SnapshotListEntry entry) {
        String error = entry.text("error");
        if (error != null) {
            return "§a#" + entry.version + "  §ccannot be read: " + error;
        }
        String[] time = splitTimestamp(entry.createdAt);
        return "§a#" + entry.version + "  §7" + time[0] + " " + time[1] + "  §f" + displaySnapshotName(entry.name);
    }

    static String noBackupsYet(boolean environment) {
        return environment ? "§eNo environment backups have been made yet; /dragonbackup start makes one."
            : "§eNo backups of this world have been made yet; /dragonbackup start makes one.";
    }

    /** Why a snapshot cannot be used (with § colour), or null if it is one of these. */
    static String missingSnapshot(List<Integer> versions, int version, boolean environment) {
        if (versions.isEmpty()) {
            return noBackupsYet(environment);
        }
        return versions.contains(version) ? null
            : "§cThere is no " + (environment ? "environment" : "world") + " snapshot #" + version + "; /dragonbackup list"
                + (environment ? " environment" : "") + " shows them.";
    }

    /** A snapshot of the world's (or its environment's), or null if it is not there. */
    private static BackupProcess.SnapshotListEntry readSnapshot(ServerPlatform server, boolean environment, int version)
        throws IOException, InterruptedException {
        List<BackupProcess.SnapshotListEntry> found =
            BackupProcess.readSnapshots(server, environment, Collections.singletonList(version));
        return found.isEmpty() ? null : found.get(0);
    }

    /** Why a snapshot cannot be restored in game (with § colour), or null: not there, or as unrestorable(entry) says. */
    private static String unrestorable(ServerPlatform server, int version, boolean environment) throws IOException, InterruptedException {
        String missing = missingSnapshot(BackupProcess.snapshotNumbers(server, environment), version, environment);
        return missing != null ? missing : unrestorable(readSnapshot(server, environment, version));
    }

    /**
     * Why a snapshot that is there cannot be restored in game, or null: its file is damaged,
     * or it is partial (from a zip or backup cut off before its end), which only the command
     * line restores.
     */
    static String unrestorable(BackupProcess.SnapshotListEntry entry) {
        if (entry == null) {
            return null;  // the engine says what is wrong
        }
        String error = entry.text("error");
        if (error != null) {
            return "§cSnapshot #" + entry.version + " cannot be read: " + error;
        }
        com.google.gson.JsonObject partial = entry.object("partial");
        if (partial == null) {
            return null;
        }
        com.google.gson.JsonElement reason = partial.get("reason");
        return "§cSnapshot #" + entry.version + " is partial (" + (reason != null && reason.isJsonPrimitive() ? reason.getAsString()
            : "cut off") + "): what it lost is listed as in the snapshot before, so it is not restored in game."
            + " The command line's restore --allow-partial restores it.";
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
        acknowledge(source, "Reading the backups...");
        Thread worker = new Thread(() -> {
            List<String> lines = new ArrayList<String>();
            try {
                List<Integer> versions = BackupProcess.snapshotNumbers(server, environment);
                int wanted = version < 0 && !versions.isEmpty() ? versions.get(0) : version;
                String missing = missingSnapshot(versions, wanted, environment);
                BackupProcess.SnapshotListEntry entry = missing == null ? readSnapshot(server, environment, wanted) : null;
                if (missing != null) {
                    lines.add(missing);
                } else if (entry == null || entry.text("error") != null) {
                    lines.add("§cSnapshot #" + wanted + " cannot be read" + (entry == null ? "." : ": " + entry.text("error")));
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
            sizes.append("Added to the store: ").append(BackupProcess.formatBytes(added.longValue())).append(". ");
        }
        Long total = entry.number("store_total_size");
        if (total != null) {
            sizes.append("Store total after it: ").append(BackupProcess.formatBytes(total.longValue())).append(".");
        }
        if (sizes.length() > 0) {
            lines.add("§a" + sizes.toString().trim());
        }
    }

    /** "Alex (UUID stored)", "the server console", "the schedule", or null if not recorded. */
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
        if (kind.equals("check")) {
            return "the check of the stored backups";
        }
        if (kind.equals("console")) {
            return "the server console";
        }
        if (name == null || !DragonBackupConfig.load().showInitiator) {
            return kind.equals("player") ? "a player" : null;
        }
        return name + (uuid != null ? " (UUID stored)" : "");
    }

    private static int setNote(ServerPlatform server, CommandSender source, boolean environment, int version, String note) {
        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }
        acknowledge(source, "Changing the note...");
        Thread worker = new Thread(() -> {
            String message;
            try {
                String missing = missingSnapshot(BackupProcess.snapshotNumbers(server, environment), version, environment);
                if (missing != null) {
                    server.execute(() -> source.sendMessage(missing));
                    return;
                }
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
                                             Integer environmentSnapshotVersion, boolean force, String note) {

        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            source.sendMessage("§cBackups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage(busy(label));
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        String linked = BackupProcess.linkedWorldRefusal(server, snapshotVersion != null, environmentSnapshotVersion != null);
        if (linked != null) {
            source.sendMessage("§c" + linked);
            return 0;
        }

        // The request counts at once, so a restore confirm sent right after it (by a script, or
        // a quick hand) waits for the check below rather than finding nothing to confirm.
        final PendingRestoreRequest request = new PendingRestoreRequest(snapshotVersion, environmentSnapshotVersion, source,
            System.currentTimeMillis() + RESTORE_CONFIRM_WINDOW_MS);
        request.note = note;
        request.force = force;
        request.checking = true;
        pendingRestoreRequest = request;
        acknowledge(source, "Checking the snapshot...");
        Thread check = new Thread(() -> {
            String missing;
            try {
                missing = snapshotVersion != null
                    ? unrestorable(server, snapshotVersion.intValue(), false) : null;
                if (missing == null && environmentSnapshotVersion != null) {
                    missing = unrestorable(server, environmentSnapshotVersion.intValue(), true);
                }
            } catch (Exception e) {
                missing = "§cFailed to read the backups: " + e.getMessage();
            }
            String problem = missing;
            server.execute(() -> {
                try {
                    if (pendingRestoreRequest != request) {
                        return;  // cancelled, or replaced by another request, meanwhile
                    }
                    if (problem != null) {
                        pendingRestoreRequest = null;
                        source.sendMessage(problem);
                    } else {
                        awaitRestoreConfirmation(server, source, request);
                    }
                } finally {
                    request.checking = false;
                    request.checked.countDown();
                }
            });
        }, "DragonBackup-RestoreCheck");
        check.setDaemon(true);
        check.start();
        return 1;
    }

    private static void awaitRestoreConfirmation(ServerPlatform server, CommandSender source, PendingRestoreRequest request) {
        if (BackupProcess.isOperationRunning()) {
            // Started while the snapshots were being looked up.
            pendingRestoreRequest = null;
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage(busy(label));
            return;
        }
        Integer snapshotVersion = request.snapshotVersion;
        Integer environmentSnapshotVersion = request.environmentSnapshotVersion;
        if (snapshotVersion != null) {
            source.sendMessage("§6[DragonBackup] You asked to restore world snapshot #" + snapshotVersion + ".");
            if (environmentSnapshotVersion != null) {
                source.sendMessage("§6[DragonBackup] Environment snapshot #" + environmentSnapshotVersion + " will also be restored.");
            }
        } else {
            source.sendMessage("§6[DragonBackup] You asked to restore environment snapshot #" + environmentSnapshotVersion + ".");
        }
        if (environmentSnapshotVersion != null) {
            source.sendMessage(ENVIRONMENT_TRUST_WARNING);
        }
        source.sendMessage("§6[DragonBackup] What happens next: /dragonbackup restore help.");
        // Alone in a singleplayer world, the restore screen covers the world from the confirm on.
        if (snapshotVersion != null && (!(server.isSingleplayer() && server.isClient()) || server.onlinePlayers().size() > 1)) {
            source.sendMessage("§6[DragonBackup] What is done in the world after you confirm is lost: the restore replaces it.");
        }
        source.sendMessage("§6[DragonBackup] Run /dragonbackup restore confirm within 10m to begin (/dragonbackup restore cancel: don't).");
    }

    /** Mods and scripts are code: a store from elsewhere deserves the trust a modpack download does. */
    static final String ENVIRONMENT_TRUST_WARNING = "§e[DragonBackup] An environment snapshot brings back mods and scripts, "
        + "which run when the game starts: restore one only from your own backups, or from a source you would trust "
        + "with a modpack.";

    static final String RESTORE_USAGE = "/dragonbackup restore <world snapshot> [environment snapshot] [force] [note]";
    static final String ENVIRONMENT_RESTORE_USAGE = "/dragonbackup restore environment <snapshot> [force] [note]";
    static final String CHUNKS_USAGE = "/dragonbackup restore chunks <snapshot> [<x1> <z1> <x2> <z2> [dimension]] [force] [note]";
    static final String CHUNK_BACKUP_USAGE = "/dragonbackup start chunks <x1> <z1> <x2> <z2> [dimension] [force] [note]";
    static final String MARK_BACKUP_USAGE = "/dragonbackup start chunks mark [force] [note]";
    static final String MARK_RESTORE_USAGE = "/dragonbackup restore chunks <snapshot> mark [force] [note]";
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
            source.sendMessage("§cBackups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).");
            return 0;
        }
        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage(busy(label));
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
        String rounding = request.roundingNote();
        if (rounding != null) {
            source.sendMessage("§7" + rounding);
        }
        Thread check = new Thread(() -> {
            String missing;
            try {
                missing = unrestorable(server, snapshot, false);
            } catch (Exception e) {
                missing = "§cFailed to read the backups: " + e.getMessage();
            }
            if (missing != null) {
                String problem = missing;
                server.execute(() -> source.sendMessage(problem));
                return;
            }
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
            source.sendMessage("§cBackups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).");
            return 0;
        }
        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            source.sendMessage(busy(label));
            return 0;
        }
        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }
        final boolean forced = force;
        acknowledge(source, "Checking snapshot #" + snapshot + "...");
        Thread check = new Thread(() -> {
            com.google.gson.JsonObject range = null;
            String problem = null;
            try {
                problem = missingSnapshot(BackupProcess.snapshotNumbers(server, false), snapshot, false);
                BackupProcess.SnapshotListEntry entry = problem == null ? readSnapshot(server, false, snapshot) : null;
                if (problem == null) {
                    problem = unrestorable(entry);
                }
                if (problem == null) {
                    range = entry == null ? null : entry.object("chunk_range");
                    problem = range == null ? "Snapshot #" + snapshot + " is a backup of the whole world; give the blocks to restore: "
                        + CHUNKS_USAGE : null;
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
                    source.sendMessage(error.startsWith("§") ? error : "§c" + error);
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
            source.sendMessage("§e[DragonBackup] To restore anyway, add force at the end of the command. Chunks from a newer Minecraft may "
                + "fail to load or be made anew, and conflicting block ids turn blocks into others; the backup made first can undo it.");
            return;
        }
        if (!result.ok) {
            return;
        }
        PendingRestoreRequest pending = new PendingRestoreRequest(Integer.valueOf(request.snapshotVersion), null, source,
            System.currentTimeMillis() + RESTORE_CONFIRM_WINDOW_MS);
        pending.chunks = request;
        pending.note = note;
        pendingRestoreRequest = pending;
        source.sendMessage("§6[DragonBackup] This backs up these chunks first, then closes the world to put them back; the rest "
            + "of the world keeps everything until it closes.");
        source.sendMessage("§6[DragonBackup] Run /dragonbackup restore confirm within 10m to begin (/dragonbackup restore cancel: don't).");
    }

    private static int confirmRestore(ServerPlatform server, CommandSender source, int level) {
        return confirmRestore(server, source, level, null);
    }

    /** confirmed: the request this confirm was given for, when it had to wait (null: the one there now). */
    private static int confirmRestore(ServerPlatform server, CommandSender source, int level, PendingRestoreRequest confirmed) {
        PendingRestoreRequest request = pendingRestoreRequest;
        if (confirmed != null && request != null && request != confirmed) {
            source.sendMessage("§eAnother restore was asked for since the one you confirmed: confirm that one if you want it.");
            return 0;
        }
        if (request == null || System.currentTimeMillis() > request.expiresAtMs) {
            pendingRestoreRequest = null;
            source.sendMessage("§eNo restore is waiting for confirmation. Run /dragonbackup restore <snapshot> first.");
            return 0;
        }
        if (request.checking) {
            // Its snapshots are still being looked up: confirm once that is done.
            final PendingRestoreRequest waiting = request;
            acknowledge(source, "Confirming once the snapshot check is done...");
            Thread wait = new Thread(() -> {
                try {
                    waiting.checked.await(2, java.util.concurrent.TimeUnit.MINUTES);
                } catch (InterruptedException e) {
                    return;
                }
                server.execute(() -> confirmRestore(server, source, level, waiting));
            }, "DragonBackup-ConfirmWait");
            wait.setDaemon(true);
            wait.start();
            return 1;
        }
        if (!request.requester.equals(requester(source))) {
            source.sendMessage("§eOnly " + request.requesterName + ", who asked for this restore, can confirm it. "
                + "/dragonbackup restore cancel cancels it.");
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
            source.sendMessage(busy(label));
            return 0;
        }

        pendingRestoreRequest = null;
        BackupRequest initiator = BackupRequest.from(source, request.note);
        initiator.force = request.force || (request.chunks != null && request.chunks.force);
        if (request.chunks != null) {
            if (!BackupProcess.startChunkRestore(server, request.chunks, initiator)) {
                source.sendMessage("§eCould not start the restore: another backup or restore was started just before.");
                return 0;
            }
            source.sendMessage("§a[DragonBackup] Starting restore of " + request.chunks.describe() + " from snapshot #"
                + request.chunks.snapshotVersion + "...");
            return 1;
        }
        boolean started = request.snapshotVersion != null
            ? BackupProcess.startRestore(server, request.snapshotVersion.intValue(), request.environmentSnapshotVersion, initiator)
            : BackupProcess.startEnvironmentRestore(server, request.environmentSnapshotVersion.intValue(), initiator);
        if (!started) {
            source.sendMessage("§eCould not start the restore: another backup or restore was started just before.");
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

    /**
     * A chunk range command with "mark" in place of its corners (start chunks mark, restore
     * chunks N mark): the player then stands at each corner and runs /dragonbackup mark,
     * and the second mark runs the command with those corners and their dimension. A new
     * such command replaces one still waiting, so corners never carry over to another.
     */
    private static int beginMarking(CommandSender source, String[] args, int markIndex) {
        if (source.position() == null) {
            source.sendMessage("§eOnly a player can mark corners; give the corners' coordinates instead.");
            return 0;
        }
        markSessions.put(markKey(source), new MarkSession(args, markIndex));
        source.sendMessage("§6[DragonBackup] Stand at one corner of the area and run /dragonbackup mark, then at the opposite corner "
            + "and run it again.");
        source.sendMessage("§7Ranges are whole chunks: every chunk the area touches is included.");
        return 1;
    }

    private static int mark(ServerPlatform server, CommandSender source) {
        Position here = source.position();
        if (here == null) {
            source.sendMessage("§eOnly a player can mark corners.");
            return 0;
        }
        String key = markKey(source);
        MarkSession session = markSessions.get(key);
        if (session == null) {
            source.sendMessage("§eNo chunk range command is waiting for corners; start one with " + MARK_BACKUP_USAGE + " or "
                + MARK_RESTORE_USAGE + ".");
            return 0;
        }
        Position first = session.first;
        if (first == null) {
            session.first = here;
            source.sendMessage("§a[DragonBackup] First corner: " + here.x + ", " + here.z + " in " + here.dimensionName()
                + ". Now stand at the opposite corner and run /dragonbackup mark.");
            return 1;
        }
        if (!first.dimension.equals(here.dimension)) {
            source.sendMessage("§cThe first corner is in " + first.dimensionName() + " and you are in " + here.dimensionName()
                + "; mark the second corner in " + first.dimensionName() + ".");
            return 0;
        }
        markSessions.remove(key);
        source.sendMessage("§a[DragonBackup] Second corner: " + here.x + ", " + here.z + ".");
        List<String> words = new ArrayList<String>(Arrays.asList(session.words).subList(0, session.at));
        Collections.addAll(words, String.valueOf(first.x), String.valueOf(first.z), String.valueOf(here.x), String.valueOf(here.z),
            first.dimension);
        words.addAll(Arrays.asList(session.words).subList(session.at + 1, session.words.length));
        return execute(server, source, words.toArray(new String[0]));
    }

    private static String markKey(CommandSender source) {
        return source.uuid() != null ? source.uuid() : source.name();
    }

    private static final class MarkSession {
        /** The command's words, with "mark" (at {@code at}) where the corners and dimension go. */
        final String[] words;
        final int at;
        Position first;

        MarkSession(String[] words, int at) {
            this.words = words.clone();
            this.at = at;
        }
    }

    /**
     * /dragonbackup cancel (and restore cancel, for restores only): stops the running backup
     * or restore, which needs the level that starting it needs; otherwise drops the restore
     * waiting for confirmation, which its requester may always do (or, for cancel only, the
     * start all waiting for confirmation, or the corners being marked).
     */
    private static int cancel(ServerPlatform server, CommandSender source, int level, boolean restoreOnly) {
        BackupProcess.Running running = BackupProcess.running();
        if (running != null && (running.restore || !restoreOnly)) {
            if (level < running.level) {
                source.sendMessage(DragonBackupPermissions.missing(running.level, level));
                return 0;
            }
            String problem = running.cancel(source.name());
            if (problem != null) {
                source.sendMessage("§e" + problem);
                return 0;
            }
            Log.info("{} cancelled the {}", source.name(), running.label);
            source.sendMessage("§e[DragonBackup] Cancelling the " + running.label + "...");
            return 1;
        }
        PendingRestoreRequest pending = pendingRestoreRequest;
        if (pending != null && System.currentTimeMillis() <= pending.expiresAtMs) {
            int required = pending.chunks != null ? DragonBackupPermissions.CHUNK_RESTORE : DragonBackupPermissions.RESTORE;
            if (level < required && !source.name().equals(pending.requesterName)) {
                source.sendMessage(DragonBackupPermissions.missing(required, level));
                return 0;
            }
            pendingRestoreRequest = null;
            source.sendMessage("§a[DragonBackup] Cancelled the restore that was waiting for confirmation.");
            return 1;
        }
        if (!restoreOnly && System.currentTimeMillis() <= startAllConfirmUntilMs) {
            if (level < DragonBackupPermissions.BACKUP) {
                source.sendMessage(DragonBackupPermissions.missing(DragonBackupPermissions.BACKUP, level));
                return 0;
            }
            startAllConfirmUntilMs = 0L;
            source.sendMessage("§a[DragonBackup] Cancelled the backup of every world that was waiting for confirmation.");
            return 1;
        }
        if (!restoreOnly && markSessions.remove(markKey(source)) != null) {
            source.sendMessage("§a[DragonBackup] Stopped marking corners.");
            return 1;
        }
        if (restoreOnly && running != null) {
            source.sendMessage("§eNo restore is running or waiting for confirmation; /dragonbackup cancel stops the " + running.label + ".");
        } else {
            source.sendMessage(restoreOnly ? "§eNo restore is running or waiting for confirmation."
                : "§eNothing to cancel: no backup or restore is running or waiting for confirmation.");
        }
        return 0;
    }

    private static int sendRestoreHelp(ServerPlatform server, CommandSender source, int requestedPage) {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        List<String> lines = new java.util.ArrayList<String>();
        // What happens next comes first: this is read after asking for a restore.
        lines.add("/dragonbackup restore confirm runs the restore you asked for, within 10 minutes; /dragonbackup restore cancel "
            + "drops it, or stops it while it is being prepared.");
        lines.add("Every restore first backs up what it replaces, so restoring that backup undoes it. Nothing done after you "
            + "confirm is kept.");
        lines.add("Singleplayer: the world closes and opens again, restored. Server: it stops once the restore is ready; start "
            + "it again.");
        lines.add("What a restore replaced is kept until the second backup after it; chat says where.");
        lines.add("Before an environment restore, every world in saves/ is backed up too ("
            + (cfg.backupAllWorldsBeforeEnvironmentRestore ? "on" : "off") + ": setting backupAllWorldsBeforeEnvironmentRestore).");
        lines.add(RESTORE_USAGE + ": the whole world, and the game folder too if you name an environment snapshot.");
        lines.add(ENVIRONMENT_RESTORE_USAGE + ": only the game folder (mods, configs); the game or server closes to finish it.");
        lines.add(CHUNKS_USAGE + ": only the chunks between two corners (block coordinates); the rest of the world stays as it "
            + "is. Without corners: the chunks a chunk backup holds. Corners can be marked too: /dragonbackup help mark.");
        lines.add("force: restore even with less than 1 GB (or a tenth of the restore) left free, or chunks a newer Minecraft "
            + "saved. Words at the end are a note for the pre-restore backup.");
        List<String> colored = new ArrayList<String>();
        for (String line : lines) {
            colored.add("§e" + line);
        }
        ChatPages.send(source, "Restore help", colored, requestedPage, "/dragonbackup restore help");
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
        /** Who asked (see requester): only they can confirm it. */
        private final String requester;
        private final long expiresAtMs;
        private BackupProcess.ChunkRestoreRequest chunks;
        /** Recorded with the pre-restore backup. */
        private String note;
        /** Restore (and back up first) even with less than the usual space left free. */
        private boolean force;
        /** Whether its snapshots are still being looked up (checked counts down when they are). */
        private volatile boolean checking;
        private final java.util.concurrent.CountDownLatch checked = new java.util.concurrent.CountDownLatch(1);

        private PendingRestoreRequest(Integer snapshotVersion, Integer environmentSnapshotVersion, CommandSender source, long expiresAtMs) {
            this.snapshotVersion = snapshotVersion;
            this.environmentSnapshotVersion = environmentSnapshotVersion;
            this.requesterName = source.name();
            this.requester = requester(source);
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
            source.sendMessage("§cThe schedule needs at least 1 minute, and minutes from 0 to 59: /dragonbackup schedule <hours> [minutes], such as schedule 2 30.");
            return 0;
        }

        Integer previous = BackupScheduler.setSchedule(server, hours, minutes);
        if (previous != null) {
            source.sendMessage("§eReplacing the schedule of every " + BackupScheduler.formatScheduleInterval(previous.intValue()) + ".");
        }
        source.sendMessage(BackupScheduler.describeSchedule(server));
        return 1;
    }

    private static int clearSchedule(ServerPlatform server, CommandSender source) {
        if (BackupScheduler.clearSchedule(server)) {
            source.sendMessage("§aScheduled backups are off.");
        } else {
            source.sendMessage("§eScheduled backups were already off.");
        }
        return 1;
    }

    private static int pruneOrphaned(ServerPlatform server, CommandSender source, boolean includeAll) {

        if (BackupProcess.isBackupRunning()) {
            source.sendMessage("§eCannot delete leftovers while a backup or restore is running.");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        source.sendMessage(
            includeAll
                ? "§aDeleting leftovers and what restores replaced, in the background..."
                : "§aDeleting leftover temporary copies, in the background..."
        );

        new Thread(() -> {
            try {
                List<String> lines = BackupProcess.pruneOrphanedArtifacts(server, includeAll);
                server.execute(() -> {
                    if (lines.isEmpty()) {
                        source.sendMessage("§aLeftovers deleted.");
                        return;
                    }
                    for (String line : lines) {
                        source.sendMessage("§a" + line);
                    }
                });
            } catch (Exception e) {
                Log.error("DragonBackup prune failed", e);
                server.execute(() -> source.sendMessage("§cCould not delete the leftovers: " + e.getMessage()));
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
