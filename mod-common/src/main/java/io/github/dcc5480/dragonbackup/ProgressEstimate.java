package io.github.dcc5480.dragonbackup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How far a backup or restore has got and how long it has left, from the engine's progress
 * file (work done and to do in each phase, as bytes plus a cost for each file) sampled over
 * time.
 *
 * <p>The time left is each remaining phase's work over its rate: the rate measured while
 * the phase runs (smoothed), blended with the rate this world's earlier operations measured
 * until the phase has run long enough to say. The game folder's backup and check are phases
 * of their own, apart from the world's: a game folder of many small files (a map mod's
 * tiles) goes several times slower than a world of region files the backup finds unchanged,
 * and one rate for both, measured on the game folder first, put the time left at many
 * times the real one until the world's turn came. The share shown is the time spent over
 * the time spent plus the time left, so the percentage and the estimate agree; it never goes
 * back, and the estimate counts down smoothly instead of jumping with each large file.
 */
final class ProgressEstimate {
    static final String COPY = "copy";
    static final String BACKUP = "backup";
    static final String VALIDATION = "validation";
    static final String RESTORE = "restore";
    static final String ENVIRONMENT_BACKUP = "environment_backup";
    static final String ENVIRONMENT_VALIDATION = "environment_validation";
    static final String[] WORK_PHASES = {BACKUP, VALIDATION, RESTORE, ENVIRONMENT_BACKUP, ENVIRONMENT_VALIDATION};
    /** Work per second before anything was measured here (about what a laptop's SSD manages). */
    static final Map<String, Double> DEFAULT_RATES;
    /** No estimate before this long: the first files say little about the rest. */
    static final long SETTLE_MS = 5000;
    /** A phase's own rate counts fully once it has run this long (a phase's speed changes little as it goes). */
    private static final double TRUST_SECONDS = 10;
    private static final double RATE_SMOOTHING = 0.25;
    private static final double LEFT_SMOOTHING = 0.3;

    static {
        Map<String, Double> rates = new HashMap<String, Double>();
        rates.put(BACKUP, 60e6);
        rates.put(VALIDATION, 60e6);  // with one thread; see checkSpeedup
        rates.put(RESTORE, 60e6);
        rates.put(ENVIRONMENT_BACKUP, 60e6);
        rates.put(ENVIRONMENT_VALIDATION, 60e6);
        DEFAULT_RATES = Collections.unmodifiableMap(rates);
    }

    private static final class Phase {
        long total = -1;
        long done;
        /** Seconds the phase moved (or was the engine's current phase) and the work it did then. */
        double active;
        long moved;
        double rate;
    }

    private final List<String> plan;
    private final Map<String, Double> priorRates;
    private final long expectedBackupWork;
    private final double checkSpeedup;
    private final double expectedCopySeconds;
    private final long startMs;
    private final Map<String, Phase> phases = new LinkedHashMap<String, Phase>();
    private String stage;
    private long stageStartMs;
    private String enginePhase;
    private long lastMs = -1;
    private double shown;
    private double left = -1;
    private boolean known;
    private boolean finished;

    /**
     * @param plan the phases in order ({@link #COPY} and the work phases this operation runs)
     * @param priorRates work per second by phase that earlier operations here measured (may be empty)
     * @param expectedBackupWork the last backup's work, for a backup phase whose files are not counted yet (-1: unknown)
     * @param expectedCopySeconds how long copying the world took last time (0: unknown)
     * @param threads the engine's threads
     */
    ProgressEstimate(List<String> plan, Map<String, Double> priorRates, long expectedBackupWork, double expectedCopySeconds,
                     int threads, long startMs) {
        this.plan = new ArrayList<String>(plan);
        this.priorRates = priorRates != null ? priorRates : Collections.<String, Double>emptyMap();
        this.expectedBackupWork = expectedBackupWork;
        this.checkSpeedup = checkSpeedup(threads);
        this.expectedCopySeconds = Math.max(0, expectedCopySeconds);
        this.startMs = startMs;
        for (String phase : WORK_PHASES) {
            phases.put(phase, new Phase());
        }
        stageStartMs = startMs;
    }

    /** What the mod is doing itself: {@link #COPY}, or null while the engine runs. */
    synchronized void stage(String stage, long nowMs) {
        this.stage = stage;
        this.stageStartMs = nowMs;
    }

    /** Copying took this long (for the next operation's estimate). */
    synchronized double copySeconds(long nowMs) {
        return COPY.equals(stage) ? (nowMs - stageStartMs) / 1000.0 : -1;
    }

    /**
     * A reading of the progress file: the engine's phase (may be null) and each work
     * phase's total (-1: not counted yet) and done, in {@link #WORK_PHASES} order (phases
     * past the arrays' end: not counted).
     */
    synchronized void sample(long nowMs, String enginePhase, long[] totals, long[] done) {
        double dt = lastMs < 0 ? 0 : Math.max(0, (nowMs - lastMs) / 1000.0);
        if (enginePhase != null) {
            this.enginePhase = enginePhase;
        }
        for (int i = 0; i < WORK_PHASES.length; i++) {
            Phase p = phases.get(WORK_PHASES[i]);
            long total = i < totals.length ? totals[i] : -1;
            long now = i < done.length ? done[i] : 0;
            long delta = Math.max(0, now - p.done);
            boolean current = WORK_PHASES[i].equals(this.enginePhase) && stage == null && total > 0;
            if (dt > 0 && (delta > 0 || current)) {
                p.active += dt;
                p.moved += delta;
                double instant = delta / dt;
                p.rate = p.rate == 0 ? instant : p.rate + RATE_SMOOTHING * (instant - p.rate);
            }
            p.total = total;
            p.done = Math.max(p.done, now);
        }
        lastMs = nowMs;
        update(nowMs, dt);
    }

    /** Recomputes the estimate without a new reading (the copy, before the engine starts). */
    synchronized void tick(long nowMs) {
        double dt = lastMs < 0 ? 0 : Math.max(0, (nowMs - lastMs) / 1000.0);
        lastMs = nowMs;
        update(nowMs, dt);
    }

    private void update(long nowMs, double dt) {
        if (finished) {
            return;
        }
        double remaining = remainingSeconds(nowMs);
        double elapsed = Math.max(0, (nowMs - startMs) / 1000.0);
        if (remaining < 0) {
            known = false;
            return;
        }
        boolean settled = nowMs - startMs >= SETTLE_MS;
        if (left < 0 || !settled) {
            // Nothing is shown yet: start from what the first seconds measured, not from the
            // defaults (smoothing from a default-rate guess took many seconds to come down).
            left = remaining;
        } else {
            left = Math.max(0, left - dt);
            left += LEFT_SMOOTHING * (remaining - left);
        }
        known = settled;
        double share = elapsed + left > 0 ? elapsed / (elapsed + left) : 0;
        shown = Math.max(shown, Math.min(0.99, share));
    }

    /** Seconds the remaining phases need, or -1 if some phase's work cannot be guessed. */
    private double remainingSeconds(long nowMs) {
        double seconds = 0;
        if (COPY.equals(stage) && plan.contains(COPY)) {
            seconds += Math.max(0, expectedCopySeconds - (nowMs - stageStartMs) / 1000.0);
        }
        for (String name : WORK_PHASES) {
            if (!plan.contains(name)) {
                continue;
            }
            Phase p = phases.get(name);
            long total = p.total >= 0 ? p.total : expectedTotal(name);
            if (total < 0) {
                return -1;
            }
            seconds += Math.max(0, total - p.done) / rate(name);
        }
        return seconds;
    }

    /**
     * A phase's work before the engine has counted it: a check reads what its backup read.
     * Before the engine counts anything, the last backup's work (both stores') stands for the
     * world's phases; once it has counted the backups, a phase still uncounted has none.
     */
    private long expectedTotal(String name) {
        Phase backup = phases.get(BACKUP);
        Phase environment = phases.get(ENVIRONMENT_BACKUP);
        boolean counted = backup.total >= 0 || environment.total >= 0;
        if (VALIDATION.equals(name)) {
            return backup.total >= 0 ? backup.total : counted ? 0 : expectedBackupWork;
        }
        if (BACKUP.equals(name)) {
            return counted ? 0 : expectedBackupWork;
        }
        if (ENVIRONMENT_VALIDATION.equals(name)) {
            return Math.max(0, environment.total);
        }
        return ENVIRONMENT_BACKUP.equals(name) ? 0 : -1;
    }

    /** The work per second to expect from a phase from now on. */
    private double rate(String name) {
        Phase p = phases.get(name);
        double prior = prior(name);
        if (p.active >= 3 && p.rate > 0 && p.total > 0 && p.moved >= 0.01 * p.total) {
            double trust = Math.min(1, p.active / TRUST_SECONDS);
            return Math.max(1e5, trust * p.rate + (1 - trust) * prior);
        }
        return prior;
    }

    /**
     * The rate earlier operations measured for a phase, else the default scaled by how fast
     * this machine has been in a phase that ran long enough to say (and did enough of its work:
     * one that waited seconds before its first file, then did that one, measured a speed near
     * nothing, which put the time left at hours), or failing that in a phase earlier operations
     * measured (a first restore after backups).
     */
    private double prior(String name) {
        Double measured = priorRates.get(name);
        if (measured != null && measured > 0) {
            return measured;
        }
        double factor = 1;
        double longest = 3;
        for (String other : WORK_PHASES) {
            Phase p = phases.get(other);
            if (p.active >= longest && p.moved > 0 && p.total > 0 && p.moved >= 0.01 * p.total) {
                longest = p.active;
                factor = (p.moved / p.active) / DEFAULT_RATES.get(other);
            }
        }
        if (longest == 3) {
            for (String other : WORK_PHASES) {
                Double earlier = priorRates.get(other);
                if (earlier != null && earlier > 0) {
                    factor = earlier / DEFAULT_RATES.get(other);
                    break;
                }
            }
        }
        boolean check = VALIDATION.equals(name) || ENVIRONMENT_VALIDATION.equals(name);
        return Math.max(1e5, DEFAULT_RATES.get(name) * factor * (check ? checkSpeedup : 1));
    }

    /**
     * How much faster than the backup before it a check runs, by the engine's threads: the
     * check gains from them more than the backup. Measured on a 5.5 GB world (2026-11-04/05):
     * 0.4 times as fast with one thread; with eight, 1.5 on a Mac and 2.5 on a Windows PC.
     * Faster since (2026-11-30, a 6 GB 1.7.10 world): 1.75 with 3 threads on a 12-core Mac; on
     * a 16-core Windows PC with 4, 0.25 a thread overestimated the time left 2.2 times.
     */
    static double checkSpeedup(int threads) {
        return Math.max(0.4, Math.min(2.5, 0.5 * threads));
    }

    synchronized void finish() {
        finished = true;
        shown = 1;
        left = 0;
    }

    /** The share done, 0 to 1; it never goes back. */
    synchronized double fraction() {
        return shown;
    }

    /** Seconds left, or -1 while there is no estimate yet. */
    synchronized long secondsLeft() {
        return known && left >= 0 ? Math.round(left) : -1;
    }

    /** What is running now: {@link #COPY}, a work phase, or null before the engine reports. */
    synchronized String currentPhase() {
        return stage != null ? stage : enginePhase;
    }

    /** Work per second each phase managed while it ran (for the next operation's estimate). */
    synchronized Map<String, Double> measuredRates() {
        Map<String, Double> rates = new LinkedHashMap<String, Double>();
        for (Map.Entry<String, Phase> e : phases.entrySet()) {
            Phase p = e.getValue();
            if (p.active >= 2 && p.moved > 0) {
                rates.put(e.getKey(), p.moved / p.active);
            }
        }
        return rates;
    }

    /** The backup's work in all (the world's and the game folder's), or -1 if it did not run. */
    synchronized long backupWork() {
        long world = phases.get(BACKUP).total;
        long environment = phases.get(ENVIRONMENT_BACKUP).total;
        return world < 0 && environment < 0 ? -1 : Math.max(0, world) + Math.max(0, environment);
    }

    /** "about 3 min left", rounded the way people say it. */
    static String describeLeft(long seconds) {
        if (seconds < 10) {
            return "a few seconds left";
        }
        if (seconds < 50) {
            return "about " + Math.round(seconds / 5.0) * 5 + " s left";
        }
        long minutes = Math.round(seconds / 60.0);
        if (minutes < 60) {
            return "about " + minutes + " min left";
        }
        long rest = minutes % 60 / 5 * 5;
        return "about " + minutes / 60 + " h" + (rest > 0 ? " " + rest + " min" : "") + " left";
    }
}
