package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntPredicate;

/**
 * Who may use which /dragonbackup commands. Dragon Backup has its own permission levels:
 * <ol start="0">
 *   <li>help, status, list, info, and backup notifications in chat;</li>
 *   <li>chunk range backups (of at most {@code chunkRangeBackupLimit} chunks a side);</li>
 *   <li>world and game folder backups and notes;</li>
 *   <li>chunk range restores (of at most {@code chunkRangeRestoreLimit} chunks a side), the schedule
 *   and quiet scheduled backups;</li>
 *   <li>world and game folder restores, pruning and setup.</li>
 * </ol>
 * A player's level comes from their Minecraft permission (op) level through the config's
 * {@code minecraftOpLevels}, the lowest op level each Dragon Backup level needs (default
 * 2, 3, 3, 4, 4; -1 or 5 for a level no op level reaches), unless dragonbackup-ops.json
 * lists them: an entry there sets their level, higher or lower, and -1 takes every command
 * away. The server console and a singleplayer world's host have every level, and only they
 * can give or take level 4.
 *
 * <p>On a singleplayer world opened to LAN, minecraftOpLevels does not apply: opening it with
 * cheats allowed makes every guest op level 4, so guests get {@code lanGuestLevel} (default
 * 0, info and notifications) with cheats and nothing without, unless the host gives them a level.
 */
public final class DragonBackupPermissions {
    public static final int NONE = -1;
    public static final int INFO = 0;
    public static final int CHUNK_BACKUP = 1;
    public static final int BACKUP = 2;
    public static final int CHUNK_RESTORE = 3;
    public static final int RESTORE = 4;
    /** The console and a singleplayer host: every level, and they can give or take level 4. */
    public static final int OWNER = 5;
    static final int[] DEFAULT_OP_LEVELS = {2, 3, 3, 4, 4};
    static final String OPS_FILE_NAME = "dragonbackup-ops.json";
    private static final String[] LEVEL_NAMES = {"info and notifications", "chunk backups", "backups",
        "chunk restores and the schedule", "restores and pruning"};
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static Entry[] cachedEntries = new Entry[0];
    private static Path cachedPath;
    private static long cachedModified = Long.MIN_VALUE;
    /** dragonbackup-ops.json could not be read: only the console and a host may use commands until it is fixed. */
    private static boolean opsFileBroken;

    private DragonBackupPermissions() {
    }

    /** One line of dragonbackup-ops.json. A name without a UUID matches any player of that name. */
    static final class Entry {
        String uuid;
        String name;
        int level;

        Entry(String uuid, String name, int level) {
            this.uuid = uuid;
            this.name = name;
            this.level = level;
        }
    }

    /** The sender's Dragon Backup level: {@link #NONE} to {@link #OWNER}. */
    public static int level(ServerPlatform server, CommandSender sender) {
        if (server != null && server.isSingleplayer() && !DragonBackupWorldSettings.areBackupsAllowed(server)) {
            return NONE;  // a hardcore world, unless the config allows backups there
        }
        if (sender.isConsole() || sender.isWorldHost()) {
            return OWNER;
        }
        Entry entry = find(server, sender.uuid(), sender.name());
        if (opsFileBroken) {
            return NONE;
        }
        if (entry != null) {
            return Math.max(NONE, Math.min(RESTORE, entry.level));
        }
        return withoutEntry(server, sender);
    }

    /** The level a player has when dragonbackup-ops.json does not list them. */
    static int withoutEntry(ServerPlatform server, CommandSender sender) {
        if (server != null && server.isSingleplayer() && sender.isPlayer()) {
            return sender.permissionLevel() >= 2
                ? Math.max(NONE, Math.min(RESTORE, DragonBackupConfig.load().lanGuestLevel)) : NONE;
        }
        return fromOpLevel(sender.permissionLevel());
    }

    /**
     * Whether to offer /dragonbackup to someone of whom only the op level is known (Forge from
     * Minecraft 26.4): those whose op level gives level 0, and everyone once dragonbackup-ops.json
     * gives any player a level, or in singleplayer, whose host needs no op level. Whoever runs it
     * is asked for as usual.
     */
    static boolean offered(ServerPlatform server, IntPredicate hasOpLevel) {
        if (server == null || server.isSingleplayer()) {
            return true;
        }
        for (Entry e : entries(server)) {
            if (e.level >= INFO) {
                return true;
            }
        }
        return hasOpLevel.test(Math.min(4, opLevels()[INFO]));  // 4 when no op level reaches it: the console has that
    }

    /** The highest Dragon Backup level the Minecraft op level reaches through the config, or NONE. */
    static int fromOpLevel(int opLevel) {
        int[] required = opLevels();
        int level = NONE;
        for (int i = 0; i < required.length && opLevel >= required[i]; i++) {
            level = i;
        }
        return level;
    }

    /**
     * The config's minecraftOpLevels, each raised to at least the one before it (a level
     * includes those below it). A value below 0 or above 4 (such as -1 or 5) means no op level
     * reaches it, nor the levels above it: only dragonbackup-ops.json grants them.
     */
    static int[] opLevels() {
        int[] configured = DragonBackupConfig.load().minecraftOpLevels;
        int[] levels = configured != null && configured.length == DEFAULT_OP_LEVELS.length
            ? configured.clone() : DEFAULT_OP_LEVELS.clone();
        for (int i = 0; i < levels.length; i++) {
            int required = levels[i] < 0 ? Integer.MAX_VALUE : levels[i];
            levels[i] = Math.max(i > 0 ? levels[i - 1] : 0, required);
        }
        return levels;
    }

    public static String describe(int level) {
        if (level >= OWNER) {
            return "every command";
        }
        if (level <= NONE) {
            return "no commands";
        }
        return LEVEL_NAMES[level];
    }

    /** Chat line for a command the sender's level does not reach. */
    static String missing(int required, int actual) {
        return "§cThis needs Dragon Backup permission level " + required + " (" + describe(required) + "); you have "
            + (actual >= OWNER ? "every level" : "level " + actual) + ".";
    }

    /** The largest side, in chunks, a range command may cover at this level (-1: any). */
    static int chunkRangeLimit(int level, boolean restore) {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        if (restore) {
            return level >= RESTORE ? -1 : cfg.chunkRangeRestoreLimit;
        }
        return level >= BACKUP ? -1 : cfg.chunkRangeBackupLimit;
    }

    /** Sends a notification to the online players who should see it (all, or only those with level 0 or more); returns them. */
    static List<CommandSender> broadcast(ServerPlatform server, String message, boolean opsOnly) {
        // The log keeps full paths; players see them shortened (ChatPaths).
        Log.info("[chat] {}", message.replaceAll("§.", ""));
        String shown = ChatPaths.redact(message);
        List<CommandSender> told = new ArrayList<CommandSender>();
        for (CommandSender player : server.onlinePlayers()) {
            if (!opsOnly || level(server, player) >= INFO) {
                player.sendMessage(shown);
                told.add(player);
            }
        }
        return told;
    }

    static boolean hasRecipients(ServerPlatform server, boolean opsOnly) {
        for (CommandSender player : server.onlinePlayers()) {
            if (!opsOnly || level(server, player) >= INFO) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------------------
    // dragonbackup-ops.json
    // ------------------------------------------------------------------------------

    /**
     * config/dragonbackup/dragonbackup-ops.json on servers (next to the config, for every
     * world of the server); in singleplayer, dragonbackup/dragonbackup-ops.json in the world
     * folder, so a level given to a LAN guest applies only in that world.
     */
    static Path opsFile(ServerPlatform server) {
        Path world = server != null && server.isSingleplayer() ? server.worldRoot() : null;
        return world != null ? world.resolve("dragonbackup").resolve(OPS_FILE_NAME)
            : DragonBackupConfig.getModDirectory().resolve(OPS_FILE_NAME);
    }

    /** The entry for this player: by UUID, or by name for an entry without one. */
    static synchronized Entry find(ServerPlatform server, String uuid, String name) {
        for (Entry e : entries(server)) {
            boolean match = e.uuid != null && !e.uuid.isEmpty()
                ? uuid != null && e.uuid.equalsIgnoreCase(uuid)
                : e.name != null && name != null && e.name.equalsIgnoreCase(name);
            if (match) {
                return e;
            }
        }
        return null;
    }

    static synchronized Entry findByName(ServerPlatform server, String name) {
        for (Entry e : entries(server)) {
            if (e.name != null && e.name.equalsIgnoreCase(name)) {
                return e;
            }
        }
        return null;
    }

    static synchronized List<Entry> list(ServerPlatform server) {
        return new ArrayList<Entry>(Arrays.asList(entries(server)));
    }

    /** Sets a player's level in dragonbackup-ops.json (replacing their entry), or with null removes it. */
    static synchronized void set(ServerPlatform server, String uuid, String name, Integer level) throws IOException {
        List<Entry> updated = new ArrayList<Entry>();
        Entry[] entries = entries(server);
        if (opsFileBroken) {
            throw new IOException(OPS_FILE_NAME + " cannot be read, so nothing was changed in it: mend it, or delete it to start again");
        }
        for (Entry e : entries) {
            boolean same = uuid != null && e.uuid != null ? e.uuid.equalsIgnoreCase(uuid)
                : e.name != null && e.name.equalsIgnoreCase(name);
            if (!same) {
                updated.add(e);
            }
        }
        if (level != null) {
            updated.add(new Entry(uuid, name, level.intValue()));
        }
        Path path = opsFile(server);
        Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling(OPS_FILE_NAME + ".tmp");
        try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            GSON.toJson(updated.toArray(new Entry[0]), writer);
        }
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        cachedModified = Long.MIN_VALUE;
    }

    /** The file's entries, read again whenever it changes (so hand edits apply at once). */
    private static Entry[] entries(ServerPlatform server) {
        Path path = opsFile(server);
        long modified;
        try {
            modified = Files.exists(path) ? Files.getLastModifiedTime(path).toMillis() : -1L;
        } catch (IOException e) {
            modified = -1L;
        }
        if (path.equals(cachedPath) && modified == cachedModified) {
            return cachedEntries;
        }
        Entry[] loaded = new Entry[0];
        boolean broken = false;
        if (modified != -1L) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                Entry[] parsed = GSON.fromJson(reader, Entry[].class);
                if (parsed != null) {
                    List<Entry> valid = new ArrayList<Entry>();
                    for (Entry e : parsed) {
                        if (e != null && ((e.uuid != null && !e.uuid.isEmpty()) || (e.name != null && !e.name.isEmpty()))) {
                            valid.add(e);
                        }
                    }
                    loaded = valid.toArray(new Entry[0]);
                }
            } catch (Exception e) {
                // An entry may take commands away from an operator, so ignoring the file
                // could give them back: only the console and a host keep access.
                Log.error("Could not read {}: {}; until it is fixed only the console and a singleplayer host can use /dragonbackup",
                    path, e.getMessage());
                broken = true;
            }
        }
        opsFileBroken = broken;
        cachedEntries = loaded;
        cachedPath = path;
        cachedModified = modified;
        return loaded;
    }
}
