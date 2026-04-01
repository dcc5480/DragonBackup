package com.example.mcbackup;

import net.fabricmc.api.DedicatedServerModInitializer;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;

public class McBackupServerMod implements DedicatedServerModInitializer {
    private static final AtomicBoolean COMMANDS_REGISTERED = new AtomicBoolean(false);

    @Override
    public void onInitializeServer() {
        McBackupMod.LOGGER.info("McBackup server initializing...");

        // Register /mcbackup across Fabric API variants:
        // - v2: net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
        // - v1: net.fabricmc.fabric.api.command.v1.CommandRegistrationCallback
        registerCommandsCompat();
    }

    public static void registerCommandsCompat() {
        if (!COMMANDS_REGISTERED.compareAndSet(false, true)) {
            return;
        }

        try {
            if (tryRegister("net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback")) {
                McBackupMod.LOGGER.info("Registered command callback via Fabric API v2");
                return;
            }
            if (tryRegister("net.fabricmc.fabric.api.command.v1.CommandRegistrationCallback")) {
                McBackupMod.LOGGER.info("Registered command callback via Fabric API v1");
                return;
            }
            if (tryRegisterLegacyV0()) {
                McBackupMod.LOGGER.info("Registered command callback via Fabric commands-v0 CommandRegistry");
                return;
            }

            McBackupMod.LOGGER.error("No compatible Fabric CommandRegistrationCallback API found");
        } catch (Exception e) {
            COMMANDS_REGISTERED.set(false);
            McBackupMod.LOGGER.error("Failed to register mcbackup command", e);
        }
    }

    private static boolean tryRegister(String callbackClassName) throws Exception {
        Class<?> callbackClass;
        try {
            callbackClass = Class.forName(callbackClassName);
        } catch (ClassNotFoundException e) {
            return false;
        }

        Object event = callbackClass.getField("EVENT").get(null);
        Method registerMethod = null;
        for (Method m : event.getClass().getMethods()) {
            if (m.getName().equals("register") && m.getParameterCount() == 1) {
                registerMethod = m;
                break;
            }
        }
        if (registerMethod == null) {
            throw new IllegalStateException("No register(callback) method found on command callback event");
        }

        Class<?> callbackInterface = callbackClass.isInterface() ? callbackClass : registerMethod.getParameterTypes()[0];
        if (!callbackInterface.isInterface()) {
            throw new IllegalStateException("Command callback type is not an interface: " + callbackInterface.getName());
        }

        InvocationHandler handler = (proxy, method, args) -> {
            // The first callback argument is always the Brigadier dispatcher.
            if (args != null && args.length > 0 && args[0] instanceof com.mojang.brigadier.CommandDispatcher) {
                @SuppressWarnings("unchecked")
                com.mojang.brigadier.CommandDispatcher<net.minecraft.server.command.ServerCommandSource> dispatcher =
                    (com.mojang.brigadier.CommandDispatcher<net.minecraft.server.command.ServerCommandSource>) args[0];
                McBackupCommands.register(dispatcher);
            }
            return null;
        };

        Object callbackProxy = Proxy.newProxyInstance(
            callbackInterface.getClassLoader(),
            new Class<?>[]{callbackInterface},
            handler
        );

        // Set accessible to allow invocation on internal Fabric API methods
        registerMethod.setAccessible(true);
        registerMethod.invoke(event, callbackProxy);
        return true;
    }

    private static boolean tryRegisterLegacyV0() throws Exception {
        Class<?> registryClass;
        try {
            registryClass = Class.forName("net.fabricmc.fabric.api.registry.CommandRegistry");
        } catch (ClassNotFoundException e) {
            return false;
        }

        Object registry = registryClass.getField("INSTANCE").get(null);
        Method registerMethod = registryClass.getMethod("register", boolean.class, Consumer.class);
        registerMethod.setAccessible(true);

        Consumer<com.mojang.brigadier.CommandDispatcher<net.minecraft.server.command.ServerCommandSource>> consumer =
            McBackupCommands::register;

        // Register for both dedicated and integrated environments; the v0 API filters by the boolean at runtime.
        registerMethod.invoke(registry, false, consumer);
        registerMethod.invoke(registry, true, consumer);
        return true;
    }
}
