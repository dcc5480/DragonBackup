package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import io.github.dcc5480.dragonbackup.platform.ServerTaskQueue;
import cpw.mods.fml.common.FMLCommonHandler;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** {@link ServerPlatform} for Forge 1.7.10 (MCP names; RetroFuturaGradle reobfuscates). */
final class ForgeServerPlatform implements ServerPlatform {
    /** The one running server's (a map keyed by server kept every world of the session in memory). */
    private static ForgeServerPlatform current;

    /** While a backup pauses saving: the worlds an admin had turned it off for already (/save-off), else null. */
    private java.util.Set<WorldServer> savingOffBefore;
    private final MinecraftServer server;
    final ServerTaskQueue tasks = new ServerTaskQueue();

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

    @Override
    public String loaderName() {
        return "forge";
    }

    @Override
    public String minecraftVersion() {
        return DragonBackupMod.getMinecraftVersion();
    }

    @Override
    public String modVersion() {
        return DragonBackupMod.getModVersion();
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
        WorldServer overworld = server.worldServerForDimension(0);
        return overworld == null ? null : overworld.getSaveHandler().getWorldDirectory().toPath();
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
        return server.isSinglePlayer();
    }

    @Override
    public boolean isClient() {
        return FMLCommonHandler.instance().getSide().isClient();
    }

    @Override
    public boolean isHardcore() {
        WorldServer overworld = server.worldServers == null || server.worldServers.length == 0 ? null : server.worldServers[0];
        return overworld != null && overworld.getWorldInfo() != null && overworld.getWorldInfo().isHardcoreModeEnabled();
    }

    @Override
    public void execute(Runnable task) {
        tasks.add(task);
    }

    @Override
    public List<CommandSender> onlinePlayers() {
        List<CommandSender> players = new ArrayList<CommandSender>();
        if (server.getConfigurationManager() == null) {
            return players;
        }
        for (Object entry : new ArrayList<Object>(server.getConfigurationManager().playerEntityList)) {
            if (entry instanceof EntityPlayerMP) {
                players.add(BackupCommand.sender((EntityPlayerMP) entry));
            }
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
        savingOffBefore = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<WorldServer, Boolean>());
        for (WorldServer world : server.worldServers) {
            if (world != null && world.levelSaving) {
                savingOffBefore.add(world);
                world.levelSaving = false;
            }
        }
    }

    @Override
    public void flushAndPauseSaving() throws Exception {
        rememberSavingOff();
        if (server.getConfigurationManager() != null) {
            server.getConfigurationManager().saveAllPlayerData();
        }
        // saveAllChunks only queues chunk writes for Minecraft's file IO thread, so also
        // write the queue out (saveChunkData, as shutdown does) and wait for that thread;
        // otherwise the copy can miss recent changes.
        for (WorldServer world : server.worldServers) {
            if (world != null) {
                world.saveAllChunks(true, null);
                world.saveChunkData();
            }
        }
        net.minecraft.world.storage.ThreadedFileIOBase.threadedIOInstance.waitForFinish();
        for (WorldServer world : server.worldServers) {
            if (world != null) {
                setSavingDisabled(world, true);
            }
        }
    }

    @Override
    public void resumeSaving() {
        if (savingOffBefore == null) {
            return;  // not paused by a backup: an admin's /save-off stays as it is
        }
        for (WorldServer world : server.worldServers) {
            if (world != null) {
                setSavingDisabled(world, savingOffBefore.contains(world));
            }
        }
        savingOffBefore = null;
    }

    /**
     * WorldServer.levelSaving is what /save-off sets to true: true means saving is OFF
     * (MCP's description says the opposite). Earlier versions of this mod set it inverted,
     * which left autosave disabled after every backup.
     */
    private static void setSavingDisabled(WorldServer world, boolean disabled) {
        world.levelSaving = disabled;
    }

    @Override
    public long worldTime() {
        WorldServer overworld = server.worldServers == null || server.worldServers.length == 0 ? null : server.worldServers[0];
        return overworld != null ? overworld.getTotalWorldTime() : -1L;
    }

    @Override
    public boolean requestServerStop() {
        server.initiateShutdown();
        return true;
    }

    @Override
    public boolean requestClientExit() {
        FMLCommonHandler.instance().exitJava(0, false);
        return true;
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
