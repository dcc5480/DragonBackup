package io.github.dcc5480.dragonbackup.platform;

/**
 * Whoever ran /dragonbackup: a player, the server console or a command block. Platforms
 * report Minecraft's view of the sender; {@code DragonBackupPermissions} turns that into a
 * Dragon Backup permission level.
 */
public interface CommandSender {
    /** Sends a chat line (legacy § formatting). */
    void sendMessage(String message);

    /**
     * Shows a line above the player's hotbar (the action bar, legacy § formatting), which
     * fades after a few seconds unless sent again. Returns false where there is none: the
     * console, and Minecraft before 1.8. (Not a default method: the Forge 1.5.2-1.6.4 build
     * turns classes into Java 7 class files, which cannot hold one.)
     */
    boolean sendActionBar(String message);

    /**
     * Where the player stands (for /dragonbackup mark), or null for the console and command
     * blocks. (Not a default method either, for the same reason.)
     */
    Position position();

    /** A player (as opposed to the console). */
    boolean isPlayer();

    /**
     * The player of a singleplayer world, who may have opened it to LAN (its host), as
     * opposed to players who joined over LAN.
     */
    boolean isWorldHost();

    /** The server console or RCON (not a player, command block or function). */
    boolean isConsole();

    /**
     * Minecraft's permission (op) level, 0 to 4: 4 for the console, a singleplayer host
     * and, on a world opened to LAN with cheats allowed, every player; a Bukkit
     * operator counts as 4.
     */
    int permissionLevel();

    String name();

    /** The player's UUID, or null for the console and on Minecraft before 1.7, which had none. */
    String uuid();

    /**
     * Sends a player the commands they may use again (Minecraft 1.13+ clients keep a list),
     * after their Dragon Backup level changed. Nothing to do for others.
     */
    void refreshCommands();

    /**
     * Disconnects a player from the server, showing them {@code reason}; nothing for the
     * console and command blocks. (Not a default method either.)
     */
    void disconnect(String reason);
}
