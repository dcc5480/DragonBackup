package io.github.dcc5480.dragonbackup;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Forge (1.16.5-1.20.1) entry point. Everything loader-independent lives in mod-common; this
 * wires it to Forge's events. The server-stopped event fires after MinecraftServer.stopServer()
 * has saved and closed every world, which is where a deferred restore swaps the world folder.
 * Server lifecycle event classes were renamed in Forge 37 (1.17); see {@link ForgeServerEvents}.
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
        DragonBackupConfig.load();

        MinecraftForge.EVENT_BUS.addListener((RegisterCommandsEvent event) -> ForgeCommands.register(event.getDispatcher()));
        ForgeServerEvents.register(
            server -> BackupProcess.onServerStarted(ForgeServerPlatform.of(server)),
            server -> BackupProcess.onServerShutdownComplete(ForgeServerPlatform.of(server)));
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ServerTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END) {
                BackupScheduler.onServerTick(ForgeServerPlatform.of(ForgeServerEvents.currentServer()));
            }
        });
        BackupScheduler.setTickAvailable(true);
        if (ForgeServerPlatform.runningOnClient()) {
            ForgeClient.register();
        }
        LOGGER.info("DragonBackup {} initialized", version(MODID));
    }

    static String version(String modId) {
        return ModList.get().getModContainerById(modId)
            .map(c -> c.getModInfo().getVersion().toString())
            .orElse("unknown");
    }
}
