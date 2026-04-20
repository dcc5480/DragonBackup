package com.example.mcbackup;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.Mod.EventHandler;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.FMLCommonHandler;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Forge 1.7.10 entry point for McBackup.
 *
 * Registers the /mcbackup command when the server starts.
 * The actual backup lifecycle lives in ForgeBackupProcess.
 */
@Mod(
    modid      = McBackupMod.MODID,
    name       = "McBackup",
    version    = "@MOD_VERSION@",
    acceptedMinecraftVersions = "[1.7.10]",
    dependencies = "required-after:Forge"
)
public class McBackupMod {

    public static final String MODID  = "mcbackup";
    public static final Logger LOGGER = LogManager.getLogger(MODID);

    @EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        ForgeBackupConfig.load();
        FMLCommonHandler.instance().bus().register(new ForgeBackupScheduler());
    }

    @EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new BackupCommand());
        LOGGER.info("McBackup mod initialized — use /mcbackup start to trigger a backup.");
    }
}
