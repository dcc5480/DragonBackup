package io.github.dcc5480.dragonbackup;

import com.mojang.brigadier.CommandDispatcher;
import java.util.function.Consumer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.server.ServerLifecycleHooks;

/** Server lifecycle events for Forge 56+ (Minecraft 1.21.6+): each event has its own bus. */
final class ForgeServerEvents {
    private ForgeServerEvents() {
    }

    static void register(Consumer<CommandDispatcher<CommandSourceStack>> commands, Consumer<MinecraftServer> started,
                         Consumer<MinecraftServer> stopping, Consumer<MinecraftServer> stopped) {
        RegisterCommandsEvent.BUS.addListener(event -> commands.accept(event.getDispatcher()));
        ServerStartedEvent.BUS.addListener(event -> started.accept(event.getServer()));
        ServerStoppingEvent.BUS.addListener(event -> stopping.accept(event.getServer()));
        ServerStoppedEvent.BUS.addListener(event -> stopped.accept(event.getServer()));
    }

    static MinecraftServer currentServer() {
        return ServerLifecycleHooks.getCurrentServer();
    }
}
