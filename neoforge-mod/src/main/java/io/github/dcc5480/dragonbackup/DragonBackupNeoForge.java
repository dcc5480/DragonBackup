package io.github.dcc5480.dragonbackup;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * NeoForge entry point. Everything loader-independent lives in mod-common; this wires it to
 * NeoForge's events. ServerStoppedEvent fires after MinecraftServer.stopServer() has saved
 * and closed every world, which is where a deferred restore swaps the world folder.
 */
@Mod(DragonBackupNeoForge.MODID)
public final class DragonBackupNeoForge {
    public static final String MODID = "dragonbackup";
    static final Logger LOGGER = LogManager.getLogger("dragonbackup");

    public DragonBackupNeoForge(IEventBus modBus, ModContainer container) {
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

        NeoForge.EVENT_BUS.addListener((RegisterCommandsEvent event) -> NeoForgeCommands.register(event.getDispatcher()));
        NeoForge.EVENT_BUS.addListener((ServerStartedEvent event) ->
            BackupProcess.onServerStarted(NeoForgeServerPlatform.of(event.getServer())));
        NeoForge.EVENT_BUS.addListener((ServerStoppedEvent event) ->
            BackupProcess.onServerShutdownComplete(NeoForgeServerPlatform.of(event.getServer())));
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post event) ->
            BackupScheduler.onServerTick(NeoForgeServerPlatform.of(event.getServer())));
        BackupScheduler.setTickAvailable(true);
        if (NeoForgeServerPlatform.runningOnClient()) {
            NeoForgeClient.register();
        }
        LOGGER.info("DragonBackup {} initialized", version(MODID));
    }

    static String version(String modId) {
        return ModList.get().getModContainerById(modId)
            .map(c -> c.getModInfo().getVersion().toString())
            .orElse("unknown");
    }
}
