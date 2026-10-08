package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import io.github.dcc5480.dragonbackup.platform.ServerTaskQueue;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/** {@link ServerPlatform} for Forge 1.12.2 (MCP names; RetroFuturaGradle reobfuscates). */
final class ForgeServerPlatform implements ServerPlatform {
    private static final Map<MinecraftServer, ForgeServerPlatform> INSTANCES =
        Collections.synchronizedMap(new WeakHashMap<MinecraftServer, ForgeServerPlatform>());

    private final MinecraftServer server;
    final ServerTaskQueue tasks = new ServerTaskQueue();

    private ForgeServerPlatform(MinecraftServer server) {
        this.server = server;
    }

    static ForgeServerPlatform of(MinecraftServer server) {
        if (server == null) {
            return null;
        }
        synchronized (INSTANCES) {
            ForgeServerPlatform platform = INSTANCES.get(server);
            if (platform == null) {
                platform = new ForgeServerPlatform(server);
                INSTANCES.put(server, platform);
            }
            return platform;
        }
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
        WorldServer overworld = VersionCalls.overworld(server);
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
        WorldServer overworld = server.worlds == null || server.worlds.length == 0 ? null : server.worlds[0];
        return overworld != null && overworld.getWorldInfo() != null && overworld.getWorldInfo().isHardcoreModeEnabled();
    }

    @Override
    public void execute(Runnable task) {
        tasks.add(task);
    }

    @Override
    public void broadcast(String message, boolean opsOnly) {
        Log.info("[chat] {}", message.replaceAll("\\u00a7.", ""));
        if (server.getPlayerList() == null) {
            return;
        }
        for (EntityPlayerMP player : new ArrayList<EntityPlayerMP>(server.getPlayerList().getPlayers())) {
            if (!opsOnly || isOperator(player)) {
                player.sendMessage(DragonBackupMod.formatChatMessage(message));
            }
        }
    }

    @Override
    public boolean hasRecipients(boolean opsOnly) {
        if (server.getPlayerList() == null) {
            return false;
        }
        for (EntityPlayerMP player : server.getPlayerList().getPlayers()) {
            if (!opsOnly || isOperator(player)) {
                return true;
            }
        }
        return false;
    }

    static boolean isOperator(EntityPlayerMP player) {
        return player.canUseCommand(4, "dragonbackup");
    }

    @Override
    public void flushAndPauseSaving() throws Exception {
        if (server.getPlayerList() != null) {
            server.getPlayerList().saveAllPlayerData();
        }
        // saveAllChunks only queues chunk writes for Minecraft's file IO thread, so also
        // write the queue out (flushToDisk, as /save-all flush does) and wait for that thread;
        // otherwise the copy can miss recent changes.
        for (WorldServer world : server.worlds) {
            if (world != null) {
                world.saveAllChunks(true, null);
                VersionCalls.flushToDisk(world);
            }
        }
        net.minecraft.world.storage.ThreadedFileIOBase.getThreadedIOInstance().waitForFinish();
        for (WorldServer world : server.worlds) {
            if (world != null) {
                setSavingDisabled(world, true);
            }
        }
    }

    @Override
    public void resumeSaving() {
        for (WorldServer world : server.worlds) {
            if (world != null) {
                setSavingDisabled(world, false);
            }
        }
    }

    /** WorldServer.disableLevelSaving is what /save-off sets to true. */
    private static void setSavingDisabled(WorldServer world, boolean disabled) {
        world.disableLevelSaving = disabled;
    }

    @Override
    public long worldTime() {
        WorldServer overworld = server.worlds == null || server.worlds.length == 0 ? null : server.worlds[0];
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
