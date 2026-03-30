package com.example.mcbackup;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.server.command.ServerCommandSource;
import com.mojang.brigadier.Command;

public class McBackupServerMod implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        McBackupMod.LOGGER.info("McBackup server initializing...");
        
        // Register the /mcbackup command
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            McBackupCommands.register(dispatcher);
        });
    }
}
