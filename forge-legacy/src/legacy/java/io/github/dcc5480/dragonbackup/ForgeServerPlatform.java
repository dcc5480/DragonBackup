package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import io.github.dcc5480.dragonbackup.platform.ServerTaskQueue;
import cpw.mods.fml.common.FMLCommonHandler;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import net.minecraft.world.storage.ThreadedFileIOBase;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** {@link ServerPlatform} for Forge 1.5.2 and 1.6.4 (MCP names; the build reobfuscates). */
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
        return DragonBackupMod.MINECRAFT_VERSION;
    }

    @Override
    public String modVersion() {
        return DragonBackupMod.modVersion();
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
        WorldServer overworld = server.worldServers == null || server.worldServers.length == 0 ? null : server.worldServers[0];
        if (overworld == null || overworld.getSaveHandler() == null) {
            return null;
        }
        // The save handler keeps the world folder to itself in these versions; map data
        // files live in <world>/data/<name>.dat.
        File mapFile = overworld.getSaveHandler().getMapFileFromName("dragonbackup");
        File world = mapFile == null || mapFile.getParentFile() == null ? null : mapFile.getParentFile().getParentFile();
        return world == null ? null : world.toPath().toAbsolutePath().normalize();
    }

    @Override
    public List<Path> additionalWorldRoots() {
        return Collections.emptyList();  // every dimension lives inside the world folder
    }

    @Override
    public List<Path> worldFoldersToExcludeFromEnvironment() {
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
    public void broadcast(String message, boolean opsOnly) {
        Log.info("[chat] {}", message.replaceAll("\\u00a7.", ""));
        if (server.getConfigurationManager() == null) {
            return;
        }
        for (Object entry : new ArrayList<Object>(server.getConfigurationManager().playerEntityList)) {
            if (entry instanceof EntityPlayerMP) {
                EntityPlayerMP player = (EntityPlayerMP) entry;
                if (!opsOnly || isOperator(player)) {
                    Chat.send(player, message);
                }
            }
        }
    }

    @Override
    public boolean hasRecipients(boolean opsOnly) {
        if (server.getConfigurationManager() == null) {
            return false;
        }
        for (Object entry : server.getConfigurationManager().playerEntityList) {
            if (entry instanceof EntityPlayerMP && (!opsOnly || isOperator((EntityPlayerMP) entry))) {
                return true;
            }
        }
        return false;
    }

    static boolean isOperator(EntityPlayerMP player) {
        return player.canCommandSenderUseCommand(4, "dragonbackup");
    }

    @Override
    public void flushAndPauseSaving() throws Exception {
        if (server.getConfigurationManager() != null) {
            server.getConfigurationManager().saveAllPlayerData();
        }
        // saveAllChunks queues chunk writes for Minecraft's file IO thread; wait for that
        // thread so the copy sees every change.
        for (WorldServer world : server.worldServers) {
            if (world != null) {
                world.saveAllChunks(true, null);
            }
        }
        ThreadedFileIOBase.threadedIOInstance.waitForFinish();
        for (WorldServer world : server.worldServers) {
            if (world != null) {
                world.canNotSave = true;  // what /save-off sets
            }
        }
    }

    @Override
    public void resumeSaving() {
        for (WorldServer world : server.worldServers) {
            if (world != null) {
                world.canNotSave = false;
            }
        }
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
        System.exit(0);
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
