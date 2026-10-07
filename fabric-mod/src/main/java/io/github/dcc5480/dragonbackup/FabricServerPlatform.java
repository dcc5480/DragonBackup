package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.ChatCompat;
import io.github.dcc5480.dragonbackup.compat.PermissionCompat;
import io.github.dcc5480.dragonbackup.compat.SaveCompat;
import io.github.dcc5480.dragonbackup.compat.VersionCompat;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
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
        return !server.isDedicated();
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
        for (ServerPlayerEntity player : new ArrayList<ServerPlayerEntity>(server.getPlayerManager().getPlayerList())) {
            if (!opsOnly || isOperator(player)) {
                ChatCompat.sendToPlayer(player, message);
            }
        }
    }

    @Override
    public boolean hasRecipients(boolean opsOnly) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            if (!opsOnly || isOperator(player)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOperator(ServerPlayerEntity player) {
        try {
            return PermissionCompat.hasPermissionLevel(player.getCommandSource(), 4);
        } catch (Exception e) {
            Log.warn("Could not check operator status: {}", e.toString());
            return false;
        }
    }

    @Override
    public void flushAndPauseSaving() throws Exception {
        // Equivalent to /save-all flush, then /save-off.
        server.getPlayerManager().saveAllPlayerData();
        boolean saved = SaveCompat.saveAndFlush(server);
        Log.info("Flushed player data and worlds (save returned {})", saved);
        for (ServerWorld world : server.getWorlds()) {
            world.savingDisabled = true;
        }
    }

    @Override
    public void resumeSaving() {
        for (ServerWorld world : server.getWorlds()) {
            world.savingDisabled = false;
        }
    }

    @Override
    public long worldTime() {
        return resolveWorldTick(server);
    }

    /**
     * Asks the server loop to exit; it then saves and shuts down on its own thread.
     * (MinecraftServer.shutdown() must not be called directly from a server task: it
     * saves and closes the worlds but leaves the loop running.)
     */
    @Override
    public boolean requestServerStop() {
        server.stop(false);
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

    // World time by reflection: the accessor moved between versions, and this lookup
    // has worked on every supported version.
    private static final String[] SERVER_OVERWORLD_METHOD_NAMES = new String[] {"getOverworld", "method_30002"};
    private static final String[] SERVER_WORLDS_METHOD_NAMES = new String[] {"getWorlds", "method_3738", "method_28304"};
    private static final String[] WORLD_TICK_METHOD_NAMES = new String[] {
        "getTime",
        "method_8510",
        "method_188",
        "method_11871",
        "getTimeOfDay",
        "method_8532",
        "method_217",
        "method_11873",
        "dayTime"
    };
    private static final String[] WORLD_TICK_FIELD_NAMES = new String[] {
        "time",
        "timeOfDay",
        "dayTime",
        "field_12620",
        "field_198",
        "field_24439",
        "comp_3220"
    };
    private static final String[] LEVEL_PROPERTIES_METHOD_NAMES = new String[] {"getLevelProperties", "method_8401", "method_9003"};


    private static long resolveWorldTick(MinecraftServer server) {
        if (server == null) {
            return -1L;
        }

        for (Object world : getWorlds(server)) {
            long tick = extractWorldTick(world);
            if (tick >= 0L) {
                return tick;
            }
        }

        Object world = invokeNoArg(server, "getOverworld");
        if (world == null) {
            return -1L;
        }

        return extractWorldTick(world);
    }

    private static Iterable<Object> getWorlds(MinecraftServer server) {
        List<Object> worlds = new ArrayList<Object>();

        Object directWorld = unwrapValue(invokeNoArg(server, SERVER_OVERWORLD_METHOD_NAMES));
        if (directWorld != null) {
            worlds.add(directWorld);
        }

        Object worldContainer = unwrapValue(invokeNoArg(server, SERVER_WORLDS_METHOD_NAMES));
        if (worldContainer instanceof Iterable) {
            for (Object world : (Iterable<?>) worldContainer) {
                if (world != null && !worlds.contains(world)) {
                    worlds.add(world);
                }
            }
            return worlds;
        }

        if (worldContainer != null && worldContainer.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(worldContainer);
            for (int i = 0; i < length; i++) {
                Object world = java.lang.reflect.Array.get(worldContainer, i);
                if (world != null && !worlds.contains(world)) {
                    worlds.add(world);
                }
            }
        }

        if (worldContainer instanceof Collection) {
            for (Object world : (Collection<?>) worldContainer) {
                if (world != null && !worlds.contains(world)) {
                    worlds.add(world);
                }
            }
        }

        return worlds;
    }

    private static long extractWorldTick(Object world) {
        if (world == null) {
            return -1L;
        }

        long time = extractLongMember(world, WORLD_TICK_METHOD_NAMES, WORLD_TICK_FIELD_NAMES);
        if (time >= 0L) {
            return time;
        }

        Object properties = unwrapValue(invokeNoArg(world, LEVEL_PROPERTIES_METHOD_NAMES));
        if (properties != null) {
            time = extractLongMember(properties, WORLD_TICK_METHOD_NAMES, WORLD_TICK_FIELD_NAMES);
            if (time >= 0L) {
                return time;
            }
        }

        return -1L;
    }

    private static long extractLongMember(Object target, String[] methodNames, String[] fieldNames) {
        if (target == null) {
            return -1L;
        }

        for (String methodName : methodNames) {
            Object value = unwrapValue(invokeNoArg(target, methodName));
            if (value instanceof Number) {
                return ((Number) value).longValue();
            }
        }

        for (String fieldName : fieldNames) {
            Object value = unwrapValue(readField(target, fieldName));
            if (value instanceof Number) {
                return ((Number) value).longValue();
            }
        }

        return -1L;
    }

    private static Object invokeNoArg(Object target, String... methodNames) {
        if (target == null) {
            return null;
        }

        for (String methodName : methodNames) {
            Method method = findNoArgMethod(target.getClass(), methodName);
            if (method == null) {
                continue;
            }
            try {
                method.setAccessible(true);
                return method.invoke(target);
            } catch (Exception ignored) {
            }
        }

        return null;
    }

    private static Method findNoArgMethod(Class<?> type, String methodName) {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredMethod(methodName);
            } catch (NoSuchMethodException ignored) {
            }
            current = current.getSuperclass();
        }

        try {
            return type.getMethod(methodName);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Object readField(Object target, String fieldName) {
        Class<?> current = target.getClass();
        while (current != null) {
            try {
                Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (Exception ignored) {
            }
            current = current.getSuperclass();
        }

        return null;
    }

    private static Object unwrapValue(Object value) {
        if (value instanceof java.util.Optional) {
            java.util.Optional<?> optional = (java.util.Optional<?>) value;
            return optional.isPresent() ? optional.get() : null;
        }
        return value;
    }
}
