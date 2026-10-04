package io.github.dcc5480.dragonbackup;

import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.concurrent.atomic.AtomicBoolean;

/** Delivers server ticks to the shared scheduler through Fabric API's tick event (v1 or legacy). */
public final class FabricTicks {
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private FabricTicks() {
    }

    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }

        if (!registerTickCallback(
            "net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents",
            "END_SERVER_TICK"
        ) && !registerTickCallback(
            "net.fabricmc.fabric.api.event.server.ServerTickCallback",
            "EVENT"
        )) {
            REGISTERED.set(false);
            Log.warn("No compatible Fabric server tick event API found; scheduled backups disabled.");
            return;
        }
        BackupScheduler.setTickAvailable(true);
    }

    private static boolean registerTickCallback(String ownerClassName, String fieldName) {
        try {
            Class<?> ownerClass = Class.forName(ownerClassName);
            Field field = ownerClass.getField(fieldName);
            Object event = field.get(null);

            Method registerMethod = null;
            for (Method method : event.getClass().getMethods()) {
                if (method.getName().equals("register") && method.getParameterCount() == 1) {
                    registerMethod = method;
                    break;
                }
            }
            if (registerMethod == null) {
                return false;
            }

            Class<?> callbackType = resolveCallbackType(field, ownerClass, registerMethod);
            if (callbackType == null || !callbackType.isInterface()) {
                Log.warn(
                    "Could not determine a Fabric tick callback interface for {}.{}; scheduled backups disabled for this API path.",
                    ownerClassName,
                    fieldName
                );
                return false;
            }

            InvocationHandler handler = (proxy, method, args) -> {
                if (args != null && args.length > 0 && args[0] instanceof MinecraftServer) {
                    onServerTick((MinecraftServer) args[0]);
                }
                return null;
            };

            Object callback = Proxy.newProxyInstance(
                callbackType.getClassLoader(),
                new Class<?>[] { callbackType },
                handler
            );
            registerMethod.setAccessible(true);
            registerMethod.invoke(event, callback);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        } catch (Exception e) {
            Log.warn("Failed to register Fabric scheduler tick callback", e);
            return false;
        }
    }

    private static Class<?> resolveCallbackType(Field field, Class<?> ownerClass, Method registerMethod) {
        Type genericType = field.getGenericType();
        if (genericType instanceof ParameterizedType) {
            Type[] actualTypeArguments = ((ParameterizedType) genericType).getActualTypeArguments();
            if (actualTypeArguments.length == 1 && actualTypeArguments[0] instanceof Class<?>) {
                return (Class<?>) actualTypeArguments[0];
            }
        }

        Class<?> callbackType = registerMethod.getParameterTypes()[0];
        if (callbackType != Object.class) {
            return callbackType;
        }
        if (ownerClass.isInterface()) {
            return ownerClass;
        }
        for (Class<?> nestedClass : ownerClass.getDeclaredClasses()) {
            if (nestedClass.isInterface()) {
                return nestedClass;
            }
        }
        return null;
    }

    private static void onServerTick(MinecraftServer server) {
        BackupScheduler.onServerTick(FabricServerPlatform.of(server));
    }
}
