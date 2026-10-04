package io.github.dcc5480.dragonbackup.autopilot;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.network.NetworkMod;
import cpw.mods.fml.common.registry.TickRegistry;
import cpw.mods.fml.relauncher.Side;

/** Forge 1.6.4 entry point of the test autopilot (see {@link AutopilotTicks}). */
@Mod(modid = "dragonbackup_autopilot", name = "DragonBackup test autopilot", version = "0.1.0")
@NetworkMod(clientSideRequired = false, serverSideRequired = false)
public class AutopilotMod {
    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (event.getSide().isClient()) {
            TickRegistry.registerTickHandler(new AutopilotTicks(), Side.CLIENT);
        }
    }
}
