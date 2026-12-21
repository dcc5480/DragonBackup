package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Follows a running backup or restore: reads the engine's progress file every second into a
 * {@link ProgressEstimate}, answers /dragonbackup status, and shows a progress bar above
 * the hotbar to the players who see one (restores by default, backups too for players
 * who turned it on with /dragonbackup progress on). Where Minecraft has no such bar (before
 * 1.8), a restore's progress goes to chat once a minute instead.
 */
final class ProgressTracker {
    static final long POLL_MS = 1000L;
    private static final long CHAT_INTERVAL_MS = 60000L;
    private static final int BAR_SEGMENTS = 20;
    private static volatile ProgressTracker current;

    private final ServerPlatform server;
    private final boolean restore;
    private final Path file;
    private final ProgressEstimate estimate;
    private final Thread thread;
    private volatile boolean stopped;
    private volatile long lastChatMs;
    /** How long copying the world took (-1: it did not copy). */
    private volatile double copySeconds = -1;

    private ProgressTracker(ServerPlatform server, boolean restore, Path file, List<String> plan) {
        this.server = server;
        this.restore = restore;
        this.file = file;
        DragonBackupWorldSettings.ProgressHistory history = DragonBackupWorldSettings.progressHistory(server);
        long now = System.currentTimeMillis();
        DragonBackupConfig cfg = DragonBackupConfig.load();
        int threads = restore ? cfg.restoreThreads : cfg.backupThreads;
        this.estimate = new ProgressEstimate(plan, history.rates, history.backupWork, history.copySeconds,
            threads > 0 ? threads : restore ? EmbeddedEngine.restoreThreads() : EmbeddedEngine.defaultThreads(), now);
        this.lastChatMs = now;
        this.thread = new Thread(this::run, "DragonBackup-Progress");
        this.thread.setDaemon(true);
    }

    /**
     * Starts following an operation whose engine processes report into {@code file}.
     * {@code plan}: the phases it runs, in order (see {@link ProgressEstimate}).
     */
    static ProgressTracker begin(ServerPlatform server, boolean restore, Path file, List<String> plan) {
        ProgressTracker tracker = new ProgressTracker(server, restore, file, plan);
        ProgressTracker previous = current;
        if (previous != null) {
            previous.stop();
        }
        current = tracker;
        tracker.thread.start();
        return tracker;
    }

    /** The operation being followed, or null. */
    static ProgressTracker current() {
        return current;
    }

    /**
     * The phases of a backup: copying the world (if it does), backing up the game folder and
     * the world, and checking both if it does (a phase the engine does not run counts nothing).
     */
    static List<String> backupPlan(boolean copies, boolean validates) {
        List<String> plan = new ArrayList<String>();
        if (copies) {
            plan.add(ProgressEstimate.COPY);
        }
        plan.add(ProgressEstimate.ENVIRONMENT_BACKUP);
        plan.add(ProgressEstimate.BACKUP);
        if (validates) {
            plan.add(ProgressEstimate.ENVIRONMENT_VALIDATION);
            plan.add(ProgressEstimate.VALIDATION);
        }
        return plan;
    }

    Path file() {
        return file;
    }

    /** The mod is copying the world (true) or the engine runs (false). */
    void copying(boolean copying) {
        long now = System.currentTimeMillis();
        if (!copying) {
            copySeconds = Math.max(copySeconds, estimate.copySeconds(now));
        }
        estimate.stage(copying ? ProgressEstimate.COPY : null, now);
    }

    /**
     * The operation ended. With {@code record} (it succeeded, and it was this world's own
     * backup or restore), what it measured is kept, so that the next estimate starts from
     * this world's own rates.
     */
    void end(boolean record) {
        stop();
        if (current == this) {
            current = null;
        }
        if (record) {
            estimate.finish();
            try {
                DragonBackupWorldSettings.recordProgress(server, estimate.measuredRates(), estimate.backupWork(), copySeconds);
            } catch (Exception e) {
                Log.warn("Could not record backup speeds: {}", e.getMessage());
            }
        }
        clearBars();
        try {
            Files.deleteIfExists(file);
            Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".lock"));
        } catch (Exception ignored) {
            // a leftover progress file is harmless
        }
    }

    private void stop() {
        stopped = true;
        thread.interrupt();
    }

    private void run() {
        while (!stopped) {
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            }
            try {
                poll();
                show();
            } catch (Exception e) {
                Log.warn("Progress update failed: {}", e.getMessage());
            }
        }
    }

    private void poll() {
        long now = System.currentTimeMillis();
        JsonObject progress = read(file);
        if (progress == null) {
            estimate.tick(now);
            return;
        }
        long[] totals = new long[ProgressEstimate.WORK_PHASES.length];
        long[] done = new long[ProgressEstimate.WORK_PHASES.length];
        for (int i = 0; i < totals.length; i++) {
            String phase = ProgressEstimate.WORK_PHASES[i];
            totals[i] = number(progress, phase + "_work_total", -1L);
            done[i] = number(progress, phase + "_work_completed", 0L);
        }
        JsonElement phase = progress.get("phase");
        estimate.sample(now, phase != null && phase.isJsonPrimitive() ? phase.getAsString() : null, totals, done);
    }

    static JsonObject read(Path file) {
        if (file == null || !Files.exists(file)) {
            return null;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            JsonElement parsed = new JsonParser().parse(reader);
            return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;  // being replaced; the next reading gets it
        }
    }

    private static long number(JsonObject object, String key, long fallback) {
        JsonElement value = object.get(key);
        try {
            return value != null && value.isJsonPrimitive() ? value.getAsLong() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /** What the operation is doing now, for people: "copying the world", "restoring", ... */
    String activity() {
        String phase = estimate.currentPhase();
        if (ProgressEstimate.COPY.equals(phase)) {
            return "copying the world";
        }
        if (ProgressEstimate.VALIDATION.equals(phase)) {
            return "checking the backup";
        }
        if (ProgressEstimate.ENVIRONMENT_VALIDATION.equals(phase)) {
            return "checking the game folder's backup";
        }
        if (ProgressEstimate.RESTORE.equals(phase)) {
            return "restoring";
        }
        if (restore) {
            return "backing up the world first";
        }
        return ProgressEstimate.ENVIRONMENT_BACKUP.equals(phase) ? "backing up the game folder" : "backing up";
    }

    /** How far it is, 0 to 1. */
    double fraction() {
        return estimate.fraction();
    }

    boolean isRestore() {
        return restore;
    }

    /** "42%, about 3 min left" (or "estimating the time left" while it settles). */
    String describe() {
        long left = estimate.secondsLeft();
        return percent() + "%" + (left >= 0 ? ", " + ProgressEstimate.describeLeft(left) : ", estimating the time left");
    }

    private int percent() {
        return (int) Math.floor(estimate.fraction() * 100);
    }

    /** The action bar line: what is running, a bar, the percentage and the time left. */
    String barLine() {
        int filled = (int) Math.round(estimate.fraction() * BAR_SEGMENTS);
        StringBuilder bar = new StringBuilder("§a");
        for (int i = 0; i < BAR_SEGMENTS; i++) {
            if (i == filled) {
                bar.append("§8");
            }
            bar.append('|');
        }
        long left = estimate.secondsLeft();
        String label = restore ? "Restore" : "Backup";
        return "§6" + label + ": §e" + activity() + " " + bar + " §f" + percent() + "%"
            + (left >= 0 ? " §7" + ProgressEstimate.describeLeft(left) : "");
    }

    private List<CommandSender> viewers() {
        boolean opsOnly = DragonBackupWorldSettings.shouldNotifyOpsOnly(server);
        List<CommandSender> out = new ArrayList<CommandSender>();
        for (CommandSender player : server.onlinePlayers()) {
            if ((!opsOnly || DragonBackupPermissions.level(server, player) >= DragonBackupPermissions.INFO)
                    && DragonBackupPlayers.showsProgress(player, restore)) {
                out.add(player);
            }
        }
        return out;
    }

    private void show() {
        final String line = barLine();
        final boolean chatDue = restore && System.currentTimeMillis() - lastChatMs >= CHAT_INTERVAL_MS;
        server.execute(() -> {
            boolean chatted = false;
            for (CommandSender player : viewers()) {
                if (!player.sendActionBar(line) && chatDue) {
                    player.sendMessage("§e[DragonBackup] Restore: " + activity() + ", " + describe() + ".");
                    chatted = true;
                }
            }
            if (chatted) {
                lastChatMs = System.currentTimeMillis();
            }
        });
    }

    private void clearBars() {
        try {
            server.execute(() -> {
                for (CommandSender player : viewers()) {
                    player.sendActionBar("");
                }
            });
        } catch (Exception ignored) {
            // the server is stopping
        }
    }
}
