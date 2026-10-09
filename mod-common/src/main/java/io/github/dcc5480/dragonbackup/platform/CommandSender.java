package io.github.dcc5480.dragonbackup.platform;

/** Whoever ran /dragonbackup: a player, the server console or a command block. */
public interface CommandSender {
    /** Sends a chat line (legacy § formatting). */
    void sendMessage(String message);

    /** Operator-level permission (level 4 on modded servers, dragonbackup.admin on Bukkit). */
    boolean isOperator();

    /** A player (as opposed to the console). */
    boolean isPlayer();

    /**
     * The player of a singleplayer world, who may have opened it to LAN (its host), as
     * opposed to players who joined over LAN.
     */
    boolean isWorldHost();

    /** Permission level 2 or more: on a singleplayer or LAN world, /op gives level 2. */
    boolean isGameMaster();

    String name();
}
