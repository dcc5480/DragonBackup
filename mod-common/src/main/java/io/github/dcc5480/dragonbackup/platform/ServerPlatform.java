package io.github.dcc5480.dragonbackup.platform;

import java.nio.file.Path;
import java.util.List;

/**
 * What the shared backup code needs from one running server (dedicated or integrated),
 * implemented once per loader and Minecraft version range. Everything else (tasks, the
 * engine process, restore swaps, notifications, commands) is shared.
 *
 * <p>Methods documented "server thread" must be called on the server thread; use
 * {@link #execute} from other threads.
 */
public interface ServerPlatform {
    // No default methods: the Forge 1.5.2/1.6.4 builds turn these classes into Java 7 class files.
    /** "fabric", "forge", "neoforge", "bukkit": passed to the engine as --mod-loader. */
    String loaderName();

    String minecraftVersion();

    String modVersion();

    /** The game or server directory: holds mods/ (or plugins/), config/ and saves/. */
    Path gameRoot();

    /** The main world folder, as the server reports it (never guessed from names). */
    Path worldRoot();

    /**
     * Further folders that belong to the same world, for servers that split one world
     * across directories (Bukkit: each loaded world's own folder, e.g. the nether).
     * Empty for loaders that keep every dimension inside {@link #worldRoot()}.
     */
    List<Path> additionalWorldRoots();

    /** Folders to leave out of environment backups (all world folders the server uses). */
    List<Path> worldFoldersToExcludeFromEnvironment();

    /** Integrated (singleplayer or LAN) server, as opposed to a dedicated one. */
    boolean isSingleplayer();

    /** Running inside a game client (so a singleplayer world can return to the title screen). */
    boolean isClient();

    boolean isHardcore();

    /** Runs a task on the server thread. Throws IllegalStateException once the server has stopped. */
    void execute(Runnable task);

    /** Server thread: the players online, as command senders (for notifications and /dragonbackup op). */
    List<CommandSender> onlinePlayers();

    /**
     * Server thread: writes players, level data and every chunk to disk (like
     * /save-all flush), then stops further saving (/save-off). Throws on failure so the
     * backup aborts instead of copying stale files. Called inside UnforcedSave.begin/end:
     * where the loader can, the wait for the storage threads goes to UnforcedSave.defer.
     */
    void flushAndPauseSaving() throws Exception;

    /** Server thread: turns saving back on (/save-on). */
    void resumeSaving();

    /** Total game time of the main world in ticks, or -1 if unknown. */
    long worldTime();

    /** Asks the server to stop normally (dedicated servers). False if it cannot. */
    boolean requestServerStop();

    /** Asks the whole game client to close (environment restores in singleplayer). */
    boolean requestClientExit();

    /**
     * Singleplayer: leaves the world to the title screen, as "Save and Quit to Title"
     * does; the restore swap then runs from {@code BackupProcess.onServerShutdownComplete}
     * and the world is reopened if requested. False if unsupported.
     */
    boolean requestLeaveToTitle(String worldFolder, boolean reopen);
}
