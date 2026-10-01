package com.example.mcbackup;

import net.minecraft.command.ICommandSender;

/** Chat in 1.5.2: plain strings with legacy formatting codes. */
final class Chat {
    private Chat() {
    }

    static void send(ICommandSender target, String message) {
        target.sendChatToPlayer(message);
    }
}
