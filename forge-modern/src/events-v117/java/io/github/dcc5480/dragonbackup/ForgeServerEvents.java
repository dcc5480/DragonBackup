package io.github.dcc5480.dragonbackup;

import com.mojang.brigadier.CommandDispatcher;
import java.util.function.Consumer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.fmllegacy.server.ServerLifecycleHooks;
import net.minecraftforge.fmlserverevents.FMLServerStartedEvent;
import net.minecraftforge.fmlserverevents.FMLServerStoppedEvent;
import net.minecraftforge.fmlserverevents.FMLServerStoppingEvent;

/** Server lifecycle events for Forge 37 (Minecraft 1.17.1). */
final class ForgeServerEvents {
    private ForgeServerEvents() {
    }

    static void register(Consumer<CommandDispatcher<CommandSourceStack>> commands, Consumer<MinecraftServer> started,
                         Consumer<MinecraftServer> stopping, Consumer<MinecraftServer> stopped) {
        MinecraftForge.EVENT_BUS.addListener((RegisterCommandsEvent event) -> commands.accept(event.getDispatcher()));
        MinecraftForge.EVENT_BUS.addListener((FMLServerStartedEvent event) -> started.accept(event.getServer()));
        MinecraftForge.EVENT_BUS.addListener((FMLServerStoppingEvent event) -> stopping.accept(event.getServer()));
        MinecraftForge.EVENT_BUS.addListener((FMLServerStoppedEvent event) -> stopped.accept(event.getServer()));
    }

    static MinecraftServer currentServer() {
        return ServerLifecycleHooks.getCurrentServer();
    }
}
