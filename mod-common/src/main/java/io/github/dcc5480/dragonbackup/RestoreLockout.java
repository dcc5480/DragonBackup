package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;

/**
 * While a world or game folder restore runs on a server, nothing players do would be kept:
 * players without a Dragon Backup level are disconnected, and so is anyone without one who
 * joins until the restore is done (checked every second, so no loader needs a join hook).
 * Players with a level stay, to follow the restore and cancel it. A singleplayer host always
 * has a level; LAN guests without one are disconnected like anyone else.
 */
final class RestoreLockout implements Runnable {
    static final String REASON = "This server is restoring a backup. Try again in a few minutes.";
    private static final long CHECK_MS = 1000L;

    private final ServerPlatform server;
    /** Tells those who follow the restore that players were disconnected. */
    private final java.util.function.Consumer<String> announce;
    private volatile boolean stopped;
    private boolean announced;
    private Thread thread;

    private RestoreLockout(ServerPlatform server, java.util.function.Consumer<String> announce) {
        this.server = server;
        this.announce = announce;
    }

    /** Starts locking players out; {@link #stop} ends it (the server stopping ends it too). */
    static RestoreLockout start(ServerPlatform server, java.util.function.Consumer<String> announce) {
        RestoreLockout lockout = new RestoreLockout(server, announce);
        lockout.thread = new Thread(lockout, "DragonBackup-RestoreLockout");
        lockout.thread.setDaemon(true);
        lockout.thread.start();
        return lockout;
    }

    /** The restore ended without the world closing for it (failed or cancelled): players may join again. */
    void stop() {
        stopped = true;
        thread.interrupt();
    }

    @Override
    public void run() {
        while (!stopped) {
            try {
                server.execute(new Runnable() {
                    @Override
                    public void run() {
                        disconnectPlayersWithoutLevel();
                    }
                });
                Thread.sleep(CHECK_MS);
            } catch (IllegalStateException serverStopped) {
                return;
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Server thread. */
    private void disconnectPlayersWithoutLevel() {
        if (stopped) {
            return;
        }
        int disconnected = 0;
        for (CommandSender player : server.onlinePlayers()) {
            if (DragonBackupPermissions.level(server, player) < DragonBackupPermissions.INFO) {
                Log.info("Disconnecting {} for the restore (no Dragon Backup level)", player.name());
                player.disconnect(REASON);
                disconnected++;
            }
        }
        if (disconnected > 0 && !announced) {
            announced = true;
            announce.accept("§ePlayers without Dragon Backup permission are disconnected until the restore is done,"
                + " as nothing done in the world meanwhile would be kept.");
        }
    }
}
