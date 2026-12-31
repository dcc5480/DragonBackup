package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import io.github.dcc5480.dragonbackup.platform.ServerTaskQueue;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * {@link ServerPlatform} for Bukkit servers (Spigot, Paper and forks).
 *
 * <p>Bukkit keeps each dimension, and each world added by plugins such as Multiverse, in its
 * own folder. All of them come from the server ({@code Bukkit.getWorlds()} and each world's
 * folder), never from names: {@code level-name} can be anything, and the world container
 * can be moved with {@code --world-container}.
 */
final class BukkitServerPlatform implements ServerPlatform {
    private final Plugin plugin;
    final ServerTaskQueue tasks = new ServerTaskQueue();

    BukkitServerPlatform(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String loaderName() {
        return "bukkit";
    }

    @Override
    public String minecraftVersion() {
        String version = Bukkit.getBukkitVersion();  // e.g. 1.21.1-R0.1-SNAPSHOT
        int dash = version.indexOf('-');
        return dash > 0 ? version.substring(0, dash) : version;
    }

    @Override
    public String modVersion() {
        return plugin.getDescription().getVersion();
    }

    @Override
    public Path gameRoot() {
        return Paths.get("").toAbsolutePath().normalize();
    }

    /** The default world: the one named by level-name, loaded first. */
    @Override
    public Path worldRoot() {
        List<World> worlds = Bukkit.getWorlds();
        return worlds.isEmpty() ? null : folder(worlds.get(0));
    }

    /** Every other loaded world: the nether and the end, and worlds that plugins load. */
    @Override
    public List<Path> additionalWorldRoots() {
        Set<Path> roots = new LinkedHashSet<Path>();
        Path main = worldRoot();
        for (World world : Bukkit.getWorlds()) {
            Path folder = folder(world);
            if (!folder.equals(main)) {
                roots.add(folder);
            }
        }
        return new ArrayList<Path>(roots);
    }

    /**
     * Loaded worlds, plus world folders the server is not using right now (worlds a plugin
     * such as Multiverse loads later): any folder in the world container with a level.dat.
     */
    @Override
    public List<Path> worldFoldersToExcludeFromEnvironment() {
        Set<Path> folders = new LinkedHashSet<Path>();
        for (World world : Bukkit.getWorlds()) {
            folders.add(folder(world));
        }
        File container = Bukkit.getWorldContainer();
        File[] children = container == null ? null : container.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory() && new File(child, "level.dat").isFile()) {
                    folders.add(child.toPath().toAbsolutePath().normalize());
                }
            }
        }
        return new ArrayList<Path>(folders);
    }

    /**
     * The save folder holding a world: the nearest folder with a level.dat at or above the
     * world's own folder. Before Minecraft 26.1 that is the world folder itself (Bukkit keeps
     * the nether and the end in folders of their own); from 26.1 every dimension lives
     * inside its save, in dimensions/minecraft/<dimension>, which Bukkit reports as the
     * world folder.
     */
    private static Path folder(World world) {
        Path own = world.getWorldFolder().toPath().toAbsolutePath().normalize();
        File container = Bukkit.getWorldContainer();
        Path stop = container == null ? null : container.toPath().toAbsolutePath().normalize();
        for (Path p = own; p != null && !p.equals(stop); p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("level.dat"))) {
                return p;
            }
        }
        return own;
    }

    @Override
    public boolean isSingleplayer() {
        return false;
    }

    @Override
    public boolean isClient() {
        return false;
    }

    @Override
    public boolean isHardcore() {
        return false;  // only singleplayer hardcore worlds restrict backups
    }

    @Override
    public void execute(Runnable task) {
        tasks.add(task);
    }

    @Override
    public List<CommandSender> onlinePlayers() {
        List<CommandSender> players = new ArrayList<CommandSender>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            players.add(DragonBackupPlugin.wrap(player));
        }
        return players;
    }

    /**
     * Bukkit has no op levels: operators (and the legacy dragonbackup.use permission) count
     * as level 4, and dragonbackup.oplevel.1 to .4 give a player that op level for Dragon
     * Backup, for permission plugins.
     */
    static int permissionLevel(org.bukkit.command.CommandSender sender) {
        if (sender.isOp() || sender.hasPermission("dragonbackup.use")) {
            return 4;
        }
        for (int level = 4; level > 0; level--) {
            if (sender.hasPermission("dragonbackup.oplevel." + level)) {
                return level;
            }
        }
        return 0;
    }

    /**
     * The commands an administrator runs before copying a server's worlds by hand.
     * "save-all flush" writes every world and waits for the chunk writes to finish
     * (World.save() does not wait on recent servers); "save-off" stops saving for every
     * world until "save-on".
     */
    @Override
    public void flushAndPauseSaving() throws Exception {
        try (WatchdogKeepAlive keepAlive = WatchdogKeepAlive.start(); SaveKeepAlive delay = SaveKeepAlive.begin()) {
            saveAndPause();
        }
    }

    /** While a backup pauses saving: the worlds an admin had turned it off for already (/save-off), else null. */
    private Set<World> savingOffBefore;

    private void saveAndPause() throws Exception {
        if (savingOffBefore == null) {
            // With /save-off in force, servers before 1.16 save no chunks at all, and the backup would hold old ones.
            savingOffBefore = new LinkedHashSet<World>();
            for (World world : Bukkit.getWorlds()) {
                if (!world.isAutoSave()) {
                    savingOffBefore.add(world);
                    world.setAutoSave(true);
                }
            }
        }
        Bukkit.savePlayers();
        Runnable storageWait = paperStorageWait();
        VanillaStorage vanilla = storageWait == null && UnforcedSave.deferring() ? VanillaStorage.find(Bukkit.getWorlds(), minorVersion()) : null;
        if (flushLoopsForever()) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all");
            waitForLegacyChunkWrites();
        } else if (storageWait != null && UnforcedSave.deferring()) {
            // Paper's chunk system: "save-all" saves every chunk, its entities and points of
            // interest, queued to Paper's storage threads; "flush" would then wait for them on
            // the server thread and force every open region file to the disk. The backup
            // waits for them on its own thread instead, without the force (UnforcedSave).
            if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all")) {
                throw new IllegalStateException("The server did not run save-all");
            }
            PaperUnloads unloading = PaperUnloads.pending(Bukkit.getWorlds());  // which the save leaves out
            UnforcedSave.defer(() -> CompletableFuture.runAsync(() -> {
                unloading.await();
                storageWait.run();
            }));
        } else if (vanilla != null && vanilla.settle()) {
            // Minecraft's own chunk storage (Spigot, older Paper): see VanillaStorage.
            vanilla.clearSaveCooldowns();
            if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all")) {
                throw new IllegalStateException("The server did not run save-all");
            }
            vanilla.deferWrites();
        } else {
            // Spigot 1.16-1.17: their own full save, its writes waited for on the server thread,
            // but region files not forced to the disk (UnforcedRegionFiles). Paper before 1.19.4
            // forces none on a save unless its flush-regions-on-save option asks.
            int minor = minorVersion();
            boolean unforced = UnforcedSave.deferring() && (minor == 16 || minor == 17) && !UnforcedRegionFiles.paper()
                && UnforcedRegionFiles.wrap(Bukkit.getWorlds()) > 0;
            long skippedBefore = UnforcedChannel.skipped();
            long unsyncedBefore = UnforcedChannel.unsyncedWrites();
            if (unforced) {
                UnforcedChannel.beginSave();
            }
            try {
                if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush")) {
                    throw new IllegalStateException("The server did not run save-all flush");
                }
            } finally {
                if (unforced) {
                    UnforcedChannel.endSave();
                    UnforcedChannel.forceUnsyncedInBackground();
                }
            }
            long skipped = UnforcedChannel.skipped() - skippedBefore;
            long unsynced = UnforcedChannel.unsyncedWrites() - unsyncedBefore;
            if (skipped > 0 || unsynced > 0) {
                Log.info("The game's save waited for its writes, without the disk flush ({} region file force(s) left out,"
                    + " {} write(s) not waiting for the disk)", skipped, unsynced);
            }
        }
        DataWrites.await(Bukkit.getWorlds());
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-off");
    }

    /**
     * On Paper 1.19.4 and later (and the servers built on it), a wait until its storage
     * threads have written everything queued, without forcing it to the disk: 26.x's
     * MoonriseRegionFileIO.flush(MinecraftServer), RegionFileIOThread.flush() before (in
     * io.papermc.paper.chunk.system.io until 1.20.6). Paper's own classes keep their names at
     * runtime, and its save without flush saves every chunk. Null elsewhere (VanillaStorage).
     */
    private static Runnable paperStorageWait() {
        String io = "ca.spottedleaf.moonrise.patches.chunk_system.io.";
        try {
            Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            for (Method m : Class.forName(io + "MoonriseRegionFileIO").getMethods()) {
                if (m.getName().equals("flush") && m.getParameterTypes().length == 1 && m.getParameterTypes()[0].isInstance(server)) {
                    return () -> invokeStatic(m, server);
                }
            }
        } catch (ReflectiveOperationException | LinkageError e) {
            // not 26.x's chunk system
        }
        for (String pkg : new String[]{io, "io.papermc.paper.chunk.system.io."}) {
            try {
                Method flush = Class.forName(pkg + "RegionFileIOThread").getMethod("flush");
                return () -> invokeStatic(flush);
            } catch (ReflectiveOperationException | LinkageError e) {
                // not this version's chunk system
            }
        }
        return null;
    }

    private static void invokeStatic(Method m, Object... args) {
        try {
            m.invoke(null, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not wait for the server's chunk writes", e);
        }
    }

    /** The Minecraft version's second number (21 for 1.21.11; 26.x counts as after 1.21), 0 if unknown. */
    private int minorVersion() {
        String[] parts = minecraftVersion().split("\\.");
        try {
            return Integer.parseInt(parts[0]) > 1 ? Integer.MAX_VALUE : parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** On 1.8 servers "save-all flush" never returns (it logs "All chunks are saved" forever). */
    private boolean flushLoopsForever() {
        String[] parts = minecraftVersion().split("\\.");
        try {
            return parts.length > 1 && Integer.parseInt(parts[0]) == 1 && Integer.parseInt(parts[1]) < 9;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * "save-all" only queues chunk writes for Minecraft's file IO thread; wait for it
     * (FileIOThread.a().b() on 1.8, i.e. getThreadedIOInstance().waitForFinish()).
     */
    private static void waitForLegacyChunkWrites() {
        try {
            String craftPackage = Bukkit.getServer().getClass().getPackage().getName();  // org.bukkit.craftbukkit.v1_8_R3
            String nms = "net.minecraft.server." + craftPackage.substring(craftPackage.lastIndexOf('.') + 1);
            Class<?> io = Class.forName(nms + ".FileIOThread");
            Object instance = io.getMethod("a").invoke(null);
            io.getMethod("b").invoke(instance);
        } catch (Exception e) {
            Log.warn("Could not wait for chunk writes ({}); waiting 3 seconds instead", e.toString());
            try {
                Thread.sleep(3000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void resumeSaving() {
        if (savingOffBefore == null) {
            return;  // not paused by a backup: an admin's /save-off stays as it is
        }
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-on");
        for (World world : savingOffBefore) {
            world.setAutoSave(false);
        }
        savingOffBefore = null;
    }

    @Override
    public long worldTime() {
        List<World> worlds = Bukkit.getWorlds();
        return worlds.isEmpty() ? -1L : gameTime(worlds.get(0));
    }

    private static Method gameTime;
    private static boolean gameTimeOfHandle;

    /**
     * The ticks a world has run (World.getGameTime, in newer servers' API; Minecraft's own
     * World.getTime before). Not Bukkit's getFullTime, which is the time of day: it stands
     * still with doDaylightCycle off, and /time set moves it, and schedules with it.
     */
    private static long gameTime(World world) {
        try {
            if (gameTime == null) {
                try {
                    gameTime = World.class.getMethod("getGameTime");
                } catch (NoSuchMethodException e) {
                    Object handle = world.getClass().getMethod("getHandle").invoke(world);
                    gameTime = handle.getClass().getMethod("getTime");
                    gameTimeOfHandle = true;
                }
            }
            Object on = gameTimeOfHandle ? world.getClass().getMethod("getHandle").invoke(world) : world;
            return ((Number) gameTime.invoke(on)).longValue();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return world.getFullTime();
        }
    }

    @Override
    public boolean requestServerStop() {
        Bukkit.shutdown();
        return true;
    }

    @Override
    public boolean requestClientExit() {
        return false;
    }

    @Override
    public boolean requestLeaveToTitle(String worldFolder, boolean reopen) {
        return false;
    }

}
