package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.common.network.NetworkMod;

/** Forge 1.6.4 entry point; the lifecycle is {@link LegacyMod}, the backup logic mod-common. */
@Mod(modid = DragonBackupMod.MODID, name = "Dragon Backup", useMetadata = true, acceptedMinecraftVersions = "[1.6.4]",
     dependencies = "required-after:Forge")
@NetworkMod(clientSideRequired = false, serverSideRequired = false)
public class DragonBackupMod {
    public static final String MODID = "dragonbackup";
    static final String MINECRAFT_VERSION = "1.6.4";

    static String modVersion() {
        return LegacyMod.modVersion();
    }

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        LegacyMod.preInit(event.getSide().isClient());
    }

    @Mod.EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new BackupCommand());
    }

    @Mod.EventHandler
    public void serverStarted(FMLServerStartedEvent event) {
        LegacyMod.serverStarted();
    }

    @Mod.EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        LegacyMod.serverStopping();
    }

    @Mod.EventHandler
    public void serverStopped(FMLServerStoppedEvent event) {
        LegacyMod.serverStopped();
    }
}
