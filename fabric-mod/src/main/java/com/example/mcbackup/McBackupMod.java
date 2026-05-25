package com.example.mcbackup;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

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
        ServerLifecycleEvents.SERVER_STARTED.register(BackupProcess::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPED.register(BackupProcess::onServerStopped);
    }
}
