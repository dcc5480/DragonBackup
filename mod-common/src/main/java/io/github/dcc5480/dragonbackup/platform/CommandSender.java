package io.github.dcc5480.dragonbackup.platform;

/** Whoever ran /dragonbackup: a player, the server console or a command block. */
public interface CommandSender {
    /** Sends a chat line (legacy § formatting). */
    void sendMessage(String message);

    /** Operator-level permission (level 4 on modded servers, dragonbackup.admin on Bukkit). */
    boolean isOperator();

    /** A player (as opposed to the console). */
    boolean isPlayer();

    String name();
}
