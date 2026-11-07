package io.github.dcc5480.dragonbackup;

import com.electronwill.nightconfig.core.file.FileWatcher;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import net.minecraftforge.fml.config.ConfigTracker;
import net.minecraftforge.fml.config.ModConfig;

/**
 * Forge 28 (Minecraft 1.14.4) never stops watching a world's server config files
 * ({@code <world>/serverconfig}) when its server stops; Forge 31 does (unloadConfigs, after the
 * server-stopped event). On Windows the watch keeps the folder open, so a restore could not
 * move the world while the game runs (singleplayer). This stops those watches on Forge 28, as
 * Forge 31 does; the next server start watches the files again.
 */
final class ServerConfigWatches {
    private ServerConfigWatches() {
    }

    @SuppressWarnings("unchecked")
    static void release() {
        try {
            ConfigTracker.class.getMethod("unloadConfigs", ModConfig.Type.class, Path.class);
            return;  // Forge 31: it unloads them itself
        } catch (NoSuchMethodException e) {
            // Forge 28
        }
        try {
            Field field = ConfigTracker.class.getDeclaredField("configSets");
            field.setAccessible(true);
            Set<ModConfig> server = ((Map<ModConfig.Type, Set<ModConfig>>) field.get(ConfigTracker.INSTANCE)).get(ModConfig.Type.SERVER);
            int released = 0;
            for (ModConfig config : server) {
                if (config.getConfigData() != null) {
                    FileWatcher.defaultInstance().removeWatch(config.getFullPath());
                    released++;
                }
            }
            Log.info("Stopped watching {} server config file(s), which Forge 28 leaves watched", released);
        } catch (Throwable e) {
            Log.warn("Could not stop watching the server config files: {}", e.toString());
        }
    }
}
