package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.ChatCompat;
import io.github.dcc5480.dragonbackup.compat.PermissionCompat;
import io.github.dcc5480.dragonbackup.compat.VersionCompat;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * {@link ServerPlatform} for Fabric. Minecraft calls are direct (Loom remaps them per
 * version); calls whose names changed between versions live in src/compat.
 */
final class FabricServerPlatform implements ServerPlatform {
    private static final Map<MinecraftServer, FabricServerPlatform> INSTANCES =
        Collections.synchronizedMap(new WeakHashMap<MinecraftServer, FabricServerPlatform>());

    private final MinecraftServer server;

    private FabricServerPlatform(MinecraftServer server) {
        this.server = server;
    }

    static FabricServerPlatform of(MinecraftServer server) {
        if (server == null) {
            return null;
        }
        synchronized (INSTANCES) {
            FabricServerPlatform platform = INSTANCES.get(server);
            if (platform == null) {
                platform = new FabricServerPlatform(server);
                INSTANCES.put(server, platform);
            }
            return platform;
        }
    }

    MinecraftServer server() {
        return server;
    }

    @Override
    public String loaderName() {
        return "fabric";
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
        return FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT;
    }

    @Override
    public boolean isHardcore() {
        return server.isHardcore();
    }

    @Override
    public void execute(Runnable task) {
        server.execute(task);
    }

    @Override
    public void broadcast(String message, boolean opsOnly) {
        Log.info("[chat] {}", message.replaceAll("\u00a7.", ""));
        for (ServerPlayer player : new ArrayList<ServerPlayer>(server.getPlayerList().getPlayers())) {
            if (!opsOnly || isOperator(player)) {
                ChatCompat.sendToPlayer(player, message);
            }
        }
    }

    @Override
    public boolean hasRecipients(boolean opsOnly) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!opsOnly || isOperator(player)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOperator(ServerPlayer player) {
        try {
            return PermissionCompat.hasPermissionLevel(player.createCommandSourceStack(), 4);
        } catch (Exception e) {
            Log.warn("Could not check operator status: {}", e.toString());
            return false;
        }
    }

    @Override
    public void flushAndPauseSaving() {
        // Equivalent to /save-all flush, then /save-off.
        server.getPlayerList().saveAll();
        boolean saved = server.saveAllChunks(true, true, true);
        Log.info("Flushed player data and worlds (save returned {})", saved);
        for (ServerLevel world : server.getAllLevels()) {
            world.noSave = true;
        }
    }

    @Override
    public void resumeSaving() {
        for (ServerLevel world : server.getAllLevels()) {
            world.noSave = false;
        }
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
        return isClient() && ClientShutdownCompat.requestStop();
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
