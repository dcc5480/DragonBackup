package io.github.dcc5480.dragonbackup;

import com.mojang.brigadier.CommandDispatcher;
import java.util.function.Consumer;
import net.minecraft.command.CommandSource;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.fml.event.server.FMLServerStartedEvent;
import net.minecraftforge.fml.event.server.FMLServerStoppedEvent;
import net.minecraftforge.fml.event.server.FMLServerStoppingEvent;
import net.minecraftforge.fml.server.ServerLifecycleHooks;

/** Server lifecycle events for Forge 36 (Minecraft 1.16.5). */
final class ForgeServerEvents {
    private ForgeServerEvents() {
    }

    static void register(Consumer<CommandDispatcher<CommandSource>> commands, Consumer<MinecraftServer> started,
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
