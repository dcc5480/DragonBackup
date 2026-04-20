package com.example.mcbackup;

import net.fabricmc.api.ModInitializer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class McBackupMod implements ModInitializer {
    public static final Logger LOGGER = LogManager.getLogger("mcbackup");

    @Override
    public void onInitialize() {
        LOGGER.info("McBackup mod initializing...");
        McBackupConfig.load();
        FabricBackupScheduler.register();
        McBackupServerMod.registerCommandsCompat();
    }
}
