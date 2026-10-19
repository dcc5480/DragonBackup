package io.github.dcc5480.dragonbackup;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Method;

public class DragonBackupMod implements ModInitializer {
    public static final String MODID = "dragonbackup";
    public static final Logger LOGGER = LogManager.getLogger("dragonbackup");

    public static String getModVersion() {
        try {
            return FabricLoader.getInstance()
                .getModContainer(MODID)
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
        } catch (Exception e) {
            LOGGER.warn("Could not resolve Fabric mod version", e);
            return "unknown";
        }
    }

    public static String getMinecraftVersion() {
        try {
            return FabricLoader.getInstance()
                .getModContainer("minecraft")
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
        } catch (Exception e) {
            LOGGER.warn("Could not resolve Minecraft version from Fabric Loader", e);
            return "unknown";
        }
    }

    @Override
    public void onInitialize() {
        LOGGER.info("DragonBackup mod initializing...");
        Log.setSink((level, message, error) -> {
            switch (level) {
                case ERROR:
                    LOGGER.error(message, error);
                    break;
                case WARN:
                    LOGGER.warn(message, error);
                    break;
                default:
                    LOGGER.info(message, error);
            }
        });
        DragonBackupConfig.setConfigDirectory(FabricLoader.getInstance().getConfigDir());
        // A restore helper still swapping in a restore (a server started again at once): wait before any world opens.
        BackupProcess.waitForRestoreHelper(StoreLocation.gameDirectory());
        DragonBackupConfig.load();
        FabricTicks.register();
        DragonBackupServerMod.registerCommandsCompat();
        registerServerLifecycleCallbacksCompat();
    }

    public static void onServerStarted(net.minecraft.server.MinecraftServer server) {
        BackupProcess.onServerStarted(FabricServerPlatform.of(server));
    }

    private void registerServerLifecycleCallbacksCompat() {
        try {
            Class<?> lifecycleClass = Class.forName("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents");
            registerLifecycleEvent(lifecycleClass, "SERVER_STARTED", "onServerStarted");
            LOGGER.info("Registered Fabric server lifecycle callbacks via lifecycle-v1");
            return;
        } catch (ClassNotFoundException ignored) {
        } catch (Exception e) {
            LOGGER.warn("Failed to register lifecycle-v1 server callbacks", e);
        }

        try {
            registerLegacyLifecycleEvent("net.fabricmc.fabric.api.event.server.ServerStartCallback", "EVENT", "onStartServer", "onServerStarted");
            LOGGER.info("Registered Fabric server lifecycle callbacks via lifecycle-v0");
            return;
        } catch (ClassNotFoundException ignored) {
        } catch (Exception e) {
            LOGGER.warn("Failed to register lifecycle-v0 server callbacks", e);
        }

        LOGGER.warn("No compatible Fabric server lifecycle event API found; deferred restore startup/shutdown hooks are disabled.");
    }

    private void registerLifecycleEvent(Class<?> lifecycleClass, String fieldName, String backupProcessMethodName) throws Exception {
        Object event = lifecycleClass.getField(fieldName).get(null);
        Method registerMethod = null;
        for (Method method : event.getClass().getMethods()) {
            if (method.getName().equals("register") && method.getParameterCount() == 1) {
                registerMethod = method;
                break;
            }
        }
        if (registerMethod == null) {
            throw new IllegalStateException("No register(callback) method found for Fabric lifecycle event " + fieldName);
        }

        // Event.register(T) erases to register(Object), so the callback interface has to come
        // from the field's generic type (Event<ServerStarted>), not the method parameter.
        Class<?> callbackType = null;
        java.lang.reflect.Type genericType = lifecycleClass.getField(fieldName).getGenericType();
        if (genericType instanceof java.lang.reflect.ParameterizedType) {
            java.lang.reflect.Type[] typeArgs = ((java.lang.reflect.ParameterizedType) genericType).getActualTypeArguments();
            if (typeArgs.length == 1 && typeArgs[0] instanceof Class) {
                callbackType = (Class<?>) typeArgs[0];
            }
        }
        if (callbackType == null || !callbackType.isInterface()) {
            throw new IllegalStateException("Could not resolve callback interface for Fabric lifecycle event " + fieldName);
        }
        Object callback = java.lang.reflect.Proxy.newProxyInstance(
            callbackType.getClassLoader(),
            new Class<?>[] { callbackType },
            (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    switch (method.getName()) {
                        case "equals": return proxy == args[0];
                        case "hashCode": return System.identityHashCode(proxy);
                        default: return "DragonBackupLifecycleCallback[" + fieldName + "]";
                    }
                }
                if (args != null && args.length > 0 && args[0] instanceof net.minecraft.server.MinecraftServer) {
                    Method target = DragonBackupMod.class.getMethod(backupProcessMethodName, net.minecraft.server.MinecraftServer.class);
                    target.invoke(null, args[0]);
                }
                return null;
            }
        );

        registerMethod.setAccessible(true);
        registerMethod.invoke(event, callback);
    }

    private void registerLegacyLifecycleEvent(String callbackClassName, String eventFieldName, String callbackMethodName, String backupProcessMethodName) throws Exception {
        Class<?> callbackClass = Class.forName(callbackClassName);
        Object event = callbackClass.getField(eventFieldName).get(null);
        Method registerMethod = null;
        for (Method method : event.getClass().getMethods()) {
            if (method.getName().equals("register") && method.getParameterCount() == 1) {
                registerMethod = method;
                break;
            }
        }
        if (registerMethod == null) {
            throw new IllegalStateException("No register(callback) method found for Fabric lifecycle callback " + callbackClassName);
        }

        Object callback = java.lang.reflect.Proxy.newProxyInstance(
            callbackClass.getClassLoader(),
            new Class<?>[] { callbackClass },
            (proxy, method, args) -> {
                if (callbackMethodName.equals(method.getName())
                    && args != null
                    && args.length > 0
                    && args[0] instanceof net.minecraft.server.MinecraftServer) {
                    Method target = DragonBackupMod.class.getMethod(backupProcessMethodName, net.minecraft.server.MinecraftServer.class);
                    target.invoke(null, args[0]);
                }
                return null;
            }
        );

        registerMethod.setAccessible(true);
        registerMethod.invoke(event, callback);
    }
}
