package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.server.MinecraftServer;

/** Saving every world before a backup copies it (see save-v117 for the 1.17 variant). */
public final class SaveCompat {
    private SaveCompat() {
    }

    /** Equivalent to /save-all flush: writes every world and waits for the writes to finish. */
    public static boolean saveAndFlush(MinecraftServer server) {
        return server.save(true, true, true);
    }
}
