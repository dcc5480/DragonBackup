package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.SaveCompat;
import io.github.dcc5480.dragonbackup.compat.VersionCompat;
import io.github.dcc5480.dragonbackup.platform.CommandSender;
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
import java.util.Collections;
import java.util.Collection;
import java.util.List;

/**
 * {@link ServerPlatform} for Fabric. Minecraft calls are direct (Loom remaps them per
 * version); calls whose names changed between versions live in src/compat.
 */
final class FabricServerPlatform implements ServerPlatform {
    /** The one running server's (a map keyed by server kept every world of the session in memory). */
    private static FabricServerPlatform current;

    /** While a backup pauses saving: the worlds an admin had turned it off for already (/save-off), else null. */
    private java.util.Set<ServerWorld> savingOffBefore;
    private final MinecraftServer server;

    private FabricServerPlatform(MinecraftServer server) {
        this.server = server;
    }

    static FabricServerPlatform of(MinecraftServer server) {
        if (server == null) {
            return null;
        }
        synchronized (FabricServerPlatform.class) {
            if (current == null || current.server != server) {
                current = new FabricServerPlatform(server);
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
        if (server.isStopped()) {
            // The server would run it here and now, on this thread, while it saves its worlds on its own.
            throw new IllegalStateException("The server has stopped");
        }
        server.execute(task);
    }

    @Override
    public List<CommandSender> onlinePlayers() {
        List<CommandSender> players = new ArrayList<CommandSender>();
        for (ServerPlayerEntity player : new ArrayList<ServerPlayerEntity>(server.getPlayerManager().getPlayerList())) {
            players.add(FabricCommands.sender(player.getCommandSource()));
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
        savingOffBefore = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<ServerWorld, Boolean>());
        for (ServerWorld world : server.getWorlds()) {
            if (world != null && world.savingDisabled) {
                savingOffBefore.add(world);
                world.savingDisabled = false;
            }
        }
    }

    @Override
    public void flushAndPauseSaving() throws Exception {
        // Equivalent to /save-all flush, then /save-off.
        rememberSavingOff();
        server.getPlayerManager().saveAllPlayerData();
        boolean saved;
        try (SaveKeepAlive keepAlive = SaveKeepAlive.begin()) {  // vanilla's watchdog: DedicatedServerWatchdogMixin
            saved = SaveCompat.saveAndFlush(server);
        }
        Log.info("Flushed player data and worlds (save returned {})", saved);
        for (ServerWorld world : server.getWorlds()) {
            world.savingDisabled = true;
        }
    }

    @Override
    public void resumeSaving() {
        if (savingOffBefore == null) {
            return;  // not paused by a backup: an admin's /save-off stays as it is
        }
        for (ServerWorld world : server.getWorlds()) {
            world.savingDisabled = savingOffBefore.contains(world);
        }
        savingOffBefore = null;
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

    /** What the lookups below found, or that they found nothing: they run every tick, and a miss costs an exception per class. */
    private static final java.util.Map<String, java.util.Optional<Method>> METHODS = new java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<Method>>();
    private static final java.util.Map<String, java.util.Optional<Field>> FIELDS = new java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<Field>>();

    private static Method findNoArgMethod(Class<?> type, String methodName) {
        return METHODS.computeIfAbsent(type.getName() + "#" + methodName,
            k -> java.util.Optional.ofNullable(lookUpNoArgMethod(type, methodName))).orElse(null);
    }

    private static Method lookUpNoArgMethod(Class<?> type, String methodName) {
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
        Field field = FIELDS.computeIfAbsent(target.getClass().getName() + "#" + fieldName,
            k -> java.util.Optional.ofNullable(lookUpField(target.getClass(), fieldName))).orElse(null);
        try {
            return field == null ? null : field.get(target);
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static Field lookUpField(Class<?> type, String fieldName) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field;
            } catch (Exception ignored) {
                // not there, or closed: its superclass
            }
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
