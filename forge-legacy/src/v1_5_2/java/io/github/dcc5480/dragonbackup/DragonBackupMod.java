package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.common.network.NetworkMod;

/** Forge 1.5.2 entry point; the lifecycle is {@link LegacyMod}, the backup logic mod-common. */
@Mod(modid = DragonBackupMod.MODID, name = "Dragon Backup", useMetadata = true, acceptedMinecraftVersions = "[1.5.2]",
     dependencies = "required-after:Forge")
@NetworkMod(clientSideRequired = false, serverSideRequired = false)
public class DragonBackupMod {
    public static final String MODID = "dragonbackup";
    static final String MINECRAFT_VERSION = "1.5.2";

    static String modVersion() {
        return LegacyMod.modVersion();
    }

    @Mod.PreInit
    public void preInit(FMLPreInitializationEvent event) {
        LegacyMod.preInit(event.getSide().isClient());
    }

    @Mod.ServerStarting
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new BackupCommand());
    }

    @Mod.ServerStarted
    public void serverStarted(FMLServerStartedEvent event) {
        LegacyMod.serverStarted();
    }

    @Mod.ServerStopping
    public void serverStopping(FMLServerStoppingEvent event) {
        LegacyMod.serverStopping();
    }

    @Mod.ServerStopped
    public void serverStopped(FMLServerStoppedEvent event) {
        LegacyMod.serverStopped();
    }
}
