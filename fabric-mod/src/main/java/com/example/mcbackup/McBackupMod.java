package com.example.mcbackup;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Method;

public class McBackupMod implements ModInitializer {
    public static final String MODID = "mcbackup";
    public static final Logger LOGGER = LogManager.getLogger("mcbackup");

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
        LOGGER.info("McBackup mod initializing...");
        McBackupConfig.load();
        FabricBackupScheduler.register();
        McBackupServerMod.registerCommandsCompat();
        registerServerLifecycleCallbacksCompat();
    }

    private void registerServerLifecycleCallbacksCompat() {
        try {
            Class<?> lifecycleClass = Class.forName("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents");
            registerLifecycleEvent(lifecycleClass, "SERVER_STARTED", "onServerStarted");
            registerLifecycleEvent(lifecycleClass, "SERVER_STOPPED", "onServerStopped");
            LOGGER.info("Registered Fabric server lifecycle callbacks via lifecycle-v1");
            return;
        } catch (ClassNotFoundException ignored) {
        } catch (Exception e) {
            LOGGER.warn("Failed to register lifecycle-v1 server callbacks", e);
        }

        try {
            registerLegacyLifecycleEvent("net.fabricmc.fabric.api.event.server.ServerStartCallback", "EVENT", "onStartServer", "onServerStarted");
            registerLegacyLifecycleEvent("net.fabricmc.fabric.api.event.server.ServerStopCallback", "EVENT", "onStopServer", "onServerStopped");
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

        Class<?> callbackType = registerMethod.getParameterTypes()[0];
        Object callback = java.lang.reflect.Proxy.newProxyInstance(
            callbackType.getClassLoader(),
            new Class<?>[] { callbackType },
            (proxy, method, args) -> {
                if (args != null && args.length > 0 && args[0] instanceof net.minecraft.server.MinecraftServer) {
                    Method target = BackupProcess.class.getMethod(backupProcessMethodName, net.minecraft.server.MinecraftServer.class);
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
                    Method target = BackupProcess.class.getMethod(backupProcessMethodName, net.minecraft.server.MinecraftServer.class);
                    target.invoke(null, args[0]);
                }
                return null;
            }
        );

        registerMethod.setAccessible(true);
        registerMethod.invoke(event, callback);
    }
}
