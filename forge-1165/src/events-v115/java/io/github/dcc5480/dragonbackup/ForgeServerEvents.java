package io.github.dcc5480.dragonbackup;

import com.mojang.brigadier.CommandDispatcher;
import java.util.function.Consumer;
import net.minecraft.command.CommandSource;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.event.server.FMLServerStartedEvent;
import net.minecraftforge.fml.event.server.FMLServerStartingEvent;
import net.minecraftforge.fml.event.server.FMLServerStoppedEvent;
import net.minecraftforge.fml.server.ServerLifecycleHooks;

/** Server lifecycle events for Forge 31 (Minecraft 1.15.2): commands are registered as the server starts. */
final class ForgeServerEvents {
    private ForgeServerEvents() {
    }

    static void register(Consumer<CommandDispatcher<CommandSource>> commands, Consumer<MinecraftServer> started,
                         Consumer<MinecraftServer> stopped) {
        MinecraftForge.EVENT_BUS.addListener((FMLServerStartingEvent event) -> commands.accept(event.getCommandDispatcher()));
        MinecraftForge.EVENT_BUS.addListener((FMLServerStartedEvent event) -> started.accept(event.getServer()));
        MinecraftForge.EVENT_BUS.addListener((FMLServerStoppedEvent event) -> stopped.accept(event.getServer()));
    }

    static MinecraftServer currentServer() {
        return ServerLifecycleHooks.getCurrentServer();
    }
}
