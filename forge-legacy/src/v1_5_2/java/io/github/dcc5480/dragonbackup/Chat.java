package io.github.dcc5480.dragonbackup;

import net.minecraft.command.ICommandSender;

/** Chat in 1.5.2: plain strings with legacy formatting codes. */
final class Chat {
    private Chat() {
    }

    static void send(ICommandSender target, String message) {
        target.sendChatToPlayer(message);
    }
}
