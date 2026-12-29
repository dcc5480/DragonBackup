package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.FMLLog;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.registry.TickRegistry;
import cpw.mods.fml.relauncher.Side;
import net.minecraft.server.MinecraftServer;

import java.io.File;
import java.util.logging.Level;
import java.util.logging.Logger;

/** The mod's lifecycle, shared by the 1.5.2 and 1.6.4 entry points (which differ only in annotations). */
final class LegacyMod {
    static final Logger LOGGER = Logger.getLogger("DragonBackup");

    private LegacyMod() {
    }

    static String modVersion() {
        try {
            if (Loader.instance().getIndexedModList().containsKey(DragonBackupMod.MODID)) {
                String version = Loader.instance().getIndexedModList().get(DragonBackupMod.MODID).getVersion();
                if (version != null && version.indexOf('$') < 0) {
                    return version;
                }
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Could not resolve the mod version", e);
        }
        return "unknown";
    }

    static void preInit(boolean client) {
        LOGGER.setParent(FMLLog.getLogger());
        Log.setSink(new Log.Sink() {
            @Override
            public void log(Log.Level level, String message, Throwable error) {
                LOGGER.log(level == Log.Level.ERROR ? Level.SEVERE : level == Log.Level.WARN ? Level.WARNING : Level.INFO, message, error);
            }
        });
        DragonBackupConfig.setConfigDirectory(new File("config").toPath());
        // A restore helper still swapping in a restore (a server started again at once): wait before any world opens.
        BackupProcess.waitForRestoreHelper(StoreLocation.gameDirectory());
        DragonBackupConfig.load();
        TickRegistry.registerTickHandler(new ForgeTicks(), Side.SERVER);
        BackupScheduler.setTickAvailable(true);
        if (client) {
            TickRegistry.registerTickHandler(new ForgeClientHooks(), Side.CLIENT);
        }
    }

    static void serverStarted() {
        BackupProcess.onServerStarted(ForgeServerPlatform.of(MinecraftServer.getServer()));
    }

    static void serverStopping() {
        BackupProcess.onServerStopping(ForgeServerPlatform.of(MinecraftServer.getServer()));  // before the worlds are saved
    }

    static void serverStopped() {
        // After stopServer(): the worlds are saved and closed, so a prepared restore can be swapped in.
        ForgeServerPlatform platform = ForgeServerPlatform.of(MinecraftServer.getServer());
        if (platform != null) {
            platform.tasks.close();
            BackupProcess.onServerShutdownComplete(platform);
            ForgeServerPlatform.forget();
        }
    }
}
