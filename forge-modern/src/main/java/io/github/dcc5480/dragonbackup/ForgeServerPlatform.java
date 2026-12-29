package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.VersionCompat;
import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * {@link ServerPlatform} for Forge 1.14.4+ (../forge-1165 builds this code for 1.14.4-1.16.5).
 * Calls whose names changed between Minecraft versions live in ../mojang-compat (and for
 * 1.15, ../forge-1165's compat-v115).
 */
final class ForgeServerPlatform implements ServerPlatform {
    /** The one running server's (a map keyed by server kept every world of the session in memory). */
    private static ForgeServerPlatform current;

    /** While a backup pauses saving: the worlds an admin had turned it off for already (/save-off), else null. */
    private java.util.Set<ServerLevel> savingOffBefore;
    private final MinecraftServer server;

    private ForgeServerPlatform(MinecraftServer server) {
        this.server = server;
    }

    static ForgeServerPlatform of(MinecraftServer server) {
        if (server == null) {
            return null;
        }
        synchronized (ForgeServerPlatform.class) {
            if (current == null || current.server != server) {
                current = new ForgeServerPlatform(server);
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
        return "forge";
    }

    @Override
    public String minecraftVersion() {
        return DragonBackupForge.version("minecraft");
    }

    @Override
    public String modVersion() {
        return DragonBackupForge.version(DragonBackupForge.MODID);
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

    static boolean runningOnClient() {
        return FMLEnvironment.dist == Dist.CLIENT;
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
            players.add(ForgeCommands.sender(player.createCommandSourceStack()));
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
        boolean saved;
        // Vanilla's watchdog reads the next tick time: its name at run time on Forge 1.14-1.16
        // (SRG), then in Mojang's names (the development run). Later versions do not wait here,
        // and the integrated server has no watchdog.
        try (SaveKeepAlive keepAlive = server.isDedicatedServer()
                ? SaveKeepAlive.begin(server, "field_211151_aa", "nextTickTime") : SaveKeepAlive.begin()) {
            saved = server.saveAllChunks(true, true, true);
        }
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
        return VersionCompat.gameTime(server);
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
        return isClient() && ForgeClient.requestStop();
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
