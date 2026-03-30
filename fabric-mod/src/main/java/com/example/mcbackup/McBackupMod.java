package com.example.mcbackup;

import net.fabricmc.api.ModInitializer;
import net.minecraft.text.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class McBackupMod implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("mcbackup");

    @Override
    public void onInitialize() {
        LOGGER.info("McBackup mod initializing...");
    }
}
