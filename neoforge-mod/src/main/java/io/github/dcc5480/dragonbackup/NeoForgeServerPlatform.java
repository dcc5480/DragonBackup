package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.VersionCompat;
import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLEnvironment;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * {@link ServerPlatform} for NeoForge. Calls whose names changed between Minecraft versions
 * live in ../mojang-compat.
 */
final class NeoForgeServerPlatform implements ServerPlatform {
    /** The one running server's (a map keyed by server kept every world of the session in memory). */
    private static NeoForgeServerPlatform current;

    /** While a backup pauses saving: the worlds an admin had turned it off for already (/save-off), else null. */
    private java.util.Set<ServerLevel> savingOffBefore;
    private final MinecraftServer server;

    private NeoForgeServerPlatform(MinecraftServer server) {
        this.server = server;
    }

    static NeoForgeServerPlatform of(MinecraftServer server) {
        if (server == null) {
            return null;
        }
        synchronized (NeoForgeServerPlatform.class) {
            if (current == null || current.server != server) {
                current = new NeoForgeServerPlatform(server);
            }
            return current;
        }
    }

    /** The server has stopped: nothing here keeps it in memory. */
    static synchronized void forget() {
        current = null;
    }

    MinecraftServer server() {
        return server;
    }

    @Override
    public String loaderName() {
        return "neoforge";
    }

    @Override
    public String minecraftVersion() {
        return DragonBackupNeoForge.version("minecraft");
    }

    @Override
    public String modVersion() {
        return DragonBackupNeoForge.version(DragonBackupNeoForge.MODID);
    }

    @Override
    public Path gameRoot() {
        Path cwd = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        if (cwd.getFileName() != null && "bin".equals(cwd.getFileName().toString()) && cwd.getParent() != null) {
            return cwd.getParent();
        }
        return cwd;
    }

    @Override
    public Path worldRoot() {
        return VersionCompat.worldRoot(server);
    }

    @Override
    public java.util.List<Path> additionalWorldRoots() {
        return Collections.emptyList();  // every dimension lives inside the world folder
    }

    @Override
    public java.util.List<Path> worldFoldersToExcludeFromEnvironment() {
        return Collections.emptyList();
    }

    @Override
    public boolean isSingleplayer() {
        return !server.isDedicatedServer();
    }

    @Override
    public boolean isClient() {
        return runningOnClient();
    }

    /**
     * FML's side (FMLEnvironment.dist up to NeoForge 21.x, FMLEnvironment.getDist() from
     * 26.1). This is NeoForge's own API, never renamed at runtime, so reflection is safe.
     */
    static boolean runningOnClient() {
        try {
            Object dist;
            try {
                dist = FMLEnvironment.class.getMethod("getDist").invoke(null);
            } catch (NoSuchMethodException e) {
                dist = FMLEnvironment.class.getField("dist").get(null);
            }
            return dist == Dist.CLIENT;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot tell whether this is a client", e);
        }
    }

    @Override
    public boolean isHardcore() {
        return server.isHardcore();
    }

    @Override
    public void execute(Runnable task) {
        if (server.isStopped()) {
            // The server would run it here and now, on this thread, while it saves its worlds on its own.
            throw new IllegalStateException("The server has stopped");
        }
        server.execute(task);
    }

    @Override
    public List<CommandSender> onlinePlayers() {
        List<CommandSender> players = new ArrayList<CommandSender>();
        for (ServerPlayer player : new ArrayList<ServerPlayer>(server.getPlayerList().getPlayers())) {
            players.add(NeoForgeCommands.sender(player.createCommandSourceStack()));
        }
        return players;
    }

    /**
     * Notes which worlds had saving off, and turns it on for the save: with /save-off in
     * force, Minecraft before 1.16 saves no chunks at all, and the backup would hold old ones.
     */
    private void rememberSavingOff() {
        if (savingOffBefore != null) {
            return;  // paused already
        }
        savingOffBefore = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<ServerLevel, Boolean>());
        for (ServerLevel world : server.getAllLevels()) {
            if (world != null && world.noSave) {
                savingOffBefore.add(world);
                world.noSave = false;
            }
        }
    }

    @Override
    public void flushAndPauseSaving() {
        // Equivalent to /save-all flush, then /save-off.
        rememberSavingOff();
        server.getPlayerList().saveAll();
        boolean saved = server.saveAllChunks(true, true, true);
        Log.info("Flushed player data and worlds (save returned {})", saved);
        for (ServerLevel world : server.getAllLevels()) {
            world.noSave = true;
        }
    }

    @Override
    public void resumeSaving() {
        if (savingOffBefore == null) {
            return;  // not paused by a backup: an admin's /save-off stays as it is
        }
        for (ServerLevel world : server.getAllLevels()) {
            world.noSave = savingOffBefore.contains(world);
        }
        savingOffBefore = null;
    }

    @Override
    public long worldTime() {
        return server.overworld().getLevelData().getGameTime();
    }

    /**
     * Asks the server loop to exit; it then saves and shuts down on its own thread.
     * (MinecraftServer.shutdown() must not be called directly from a server task: it
     * saves and closes the worlds but leaves the loop running.)
     */
    @Override
    public boolean requestServerStop() {
        server.halt(false);
        return true;
    }

    @Override
    public boolean requestClientExit() {
        // Never System.exit here: this runs on the integrated server thread, and System.exit
        // blocks until shutdown hooks finish, which deadlocks any hook waiting for that thread.
        return isClient() && NeoForgeClient.requestStop();
    }

    @Override
    public boolean requestLeaveToTitle(String worldFolder, boolean reopen) {
        if (!isClient()) {
            return false;
        }
        SingleplayerRestoreFlow.requestLeave(worldFolder, reopen);
        return true;
    }
}
