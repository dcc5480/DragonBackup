package com.example.mcbackup;

import net.minecraft.command.ICommandSender;
import net.minecraft.util.ChatMessageComponent;

/** Chat in 1.6.4: components, which keep legacy formatting codes. */
final class Chat {
    private Chat() {
    }

    static void send(ICommandSender target, String message) {
        target.sendChatToPlayer(ChatMessageComponent.createFromText(message));
    }
}
