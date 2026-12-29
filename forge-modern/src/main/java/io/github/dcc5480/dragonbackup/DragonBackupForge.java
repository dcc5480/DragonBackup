package io.github.dcc5480.dragonbackup;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Optional;
import net.minecraftforge.fml.ModContainer;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Forge (1.14.4 and later) entry point. Everything loader-independent lives in mod-common; this
 * wires it to Forge's events. The server-stopped event fires after MinecraftServer.stopServer()
 * has saved and closed every world, which is where a deferred restore swaps the world folder.
 * Server lifecycle, command registration and tick events changed between Forge versions; see
 * {@link ForgeServerEvents} and {@link ForgeTicks}.
 */
@Mod(DragonBackupForge.MODID)
public final class DragonBackupForge {
    public static final String MODID = "dragonbackup";
    static final Logger LOGGER = LogManager.getLogger("dragonbackup");

    public DragonBackupForge() {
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
        DragonBackupConfig.setConfigDirectory(FMLPaths.CONFIGDIR.get());
        // A restore helper still swapping in a restore (a server started again at once): wait before any world opens.
        BackupProcess.waitForRestoreHelper(StoreLocation.gameDirectory());
        DragonBackupConfig.load();

        ForgeServerEvents.register(
            ForgeCommands::register,
            server -> BackupProcess.onServerStarted(ForgeServerPlatform.of(server)),
            server -> BackupProcess.onServerStopping(ForgeServerPlatform.of(server)),
            server -> {
                BackupProcess.onServerShutdownComplete(ForgeServerPlatform.of(server));
                ForgeServerPlatform.forget();
            });
        ForgeTicks.afterServerTick(() -> BackupScheduler.onServerTick(ForgeServerPlatform.of(ForgeServerEvents.currentServer())));
        BackupScheduler.setTickAvailable(true);
        if (ForgeServerPlatform.runningOnClient()) {
            ForgeClient.register();
        }
        LOGGER.info("DragonBackup {} initialized", version(MODID));
    }

    /**
     * A loaded mod's version. ModList.getModContainerById is an instance method up to Forge 61
     * (ModList.get()) and static from Forge 62 (Minecraft 26); FML's names never change, so
     * looking it up reflectively is safe.
     */
    static String version(String modId) {
        try {
            Method byId = ModList.class.getMethod("getModContainerById", String.class);
            Object list = Modifier.isStatic(byId.getModifiers()) ? null : ModList.class.getMethod("get").invoke(null);
            Optional<?> container = (Optional<?>) byId.invoke(list, modId);
            return container.map(c -> ((ModContainer) c).getModInfo().getVersion().toString()).orElse("unknown");
        } catch (ReflectiveOperationException e) {
            return "unknown";
        }
    }
}
