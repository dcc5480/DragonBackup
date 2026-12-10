package io.github.dcc5480.dragonbackup;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * How the server keeps up around a backup: the time from one server tick to the next (50 ms
 * when it keeps up), in each phase of the backup and in the minute before it, with the
 * computer's CPU load and this process's garbage collection. One line per backup goes to the
 * game log and to the store's private/logs/lag.log, to tell lag the backup causes from lag
 * that was there anyway (docs/troubleshooting.md, "Lag"). Costs a clock read per tick.
 *
 * A singleplayer game that is paused does not tick, so there a gap of over 2 s counts as
 * paused (or stalled), apart from the rest.
 */
final class LagMeter {
    private static final int BASELINE_TICKS = 1200;  // a minute
    private static final long GAP_NS = 2_000_000_000L;
    private static final long[] recent = new long[BASELINE_TICKS];
    private static int recentCount;
    private static int recentNext;
    private static long lastTickNs;
    private static boolean singleplayer;
    private static Measurement active;

    private LagMeter() {
    }

    /** Every server tick, on the server thread. */
    static void tick(boolean singleplayerGame) {
        long now = System.nanoTime();
        long interval = lastTickNs == 0L ? 0L : now - lastTickNs;
        lastTickNs = now;
        if (interval <= 0L) {
            return;
        }
        Measurement m;
        synchronized (LagMeter.class) {
            singleplayer = singleplayerGame;
            recent[recentNext] = interval;
            recentNext = (recentNext + 1) % recent.length;
            recentCount = Math.min(recentCount + 1, recent.length);
            m = active;
        }
        if (m != null) {
            m.record(interval);
        }
    }

    /** A backup begins: what the minute before it was like is its baseline. */
    static synchronized Measurement begin(String label) {
        long[] baseline = new long[recentCount];
        for (int i = 0; i < recentCount; i++) {
            baseline[i] = recent[(recentNext - recentCount + i + recent.length) % recent.length];
        }
        Measurement m = new Measurement(label, baseline, singleplayer);
        active = m;
        return m;
    }

    static final class Measurement {
        private final String label;
        private final boolean singleplayer;
        private final List<Phase> phases = new ArrayList<Phase>();
        private Phase phase;
        /**
         * Where the time since the last tick goes: the phase then, or the first one begun
         * since (a save that holds the server thread shows as one long tick, ending in a
         * later phase).
         */
        private Phase owner;
        private boolean ended;

        private Measurement(String label, long[] baseline, boolean singleplayer) {
            this.label = label;
            this.singleplayer = singleplayer;
            Phase before = new Phase("before");
            for (long interval : baseline) {
                before.add(interval, singleplayer);
            }
            before.closed = true;
            phases.add(before);
        }

        /** The backup moves on to the named phase (any thread). */
        synchronized void phase(String name) {
            if (ended) {
                return;
            }
            if (phase != null) {
                phase.close();
            }
            phase = new Phase(name);
            phase.open();
            phases.add(phase);
            if (owner == null) {
                owner = phase;
            }
        }

        private synchronized void record(long interval) {
            if (owner != null && !ended) {
                owner.add(interval, singleplayer);
            }
            owner = phase;
        }

        /** The backup is over: its line goes to the log and to lag.log in the store's private/logs (when it exists). */
        void end(Path store, int engineThreads) {
            String line;
            synchronized (this) {
                if (ended) {
                    return;
                }
                ended = true;
                if (phase != null) {
                    phase.close();
                }
                StringBuilder text = new StringBuilder();
                for (Phase p : phases) {
                    if (p.ticks > 0 || p.gaps > 0 || p.wallNs > 0) {
                        text.append(text.length() == 0 ? "" : "; ").append(p);
                    }
                }
                line = label + " (engine threads " + engineThreads + " of " + Runtime.getRuntime().availableProcessors()
                    + " cores): " + text;
            }
            synchronized (LagMeter.class) {
                if (active == this) {
                    active = null;
                }
            }
            Log.info("Server ticks around the backup: {}", line);
            if (store == null || !Files.isDirectory(store)) {
                return;
            }
            try {
                Path logs = Files.createDirectories(store.resolve("private").resolve("logs"));
                String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                Files.write(logs.resolve("lag.log"), (stamp + "\t" + line + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException | RuntimeException e) {
                Log.warn("Could not write lag.log: {}", e.getMessage());
            }
        }
    }

    /** One phase's ticks: intervals in ms, gaps apart; the CPU load and GC time while it lasted. */
    private static final class Phase {
        final String name;
        long[] intervals = new long[256];
        int ticks;
        int gaps;
        long gapNs;
        long startNs;
        long wallNs;
        long startGcMs;
        long gcMs = -1L;
        double cpuSum;
        int cpuSamples;  // one: the load over the whole phase
        boolean closed;

        Phase(String name) {
            this.name = name;
        }

        void open() {
            startNs = System.nanoTime();
            startGcMs = gcMillis();
            systemCpuLoad();  // the next reading is the load since now
        }

        void close() {
            if (closed) {
                return;
            }
            closed = true;
            wallNs = System.nanoTime() - startNs;
            gcMs = gcMillis() - startGcMs;
            double cpu = systemCpuLoad();
            if (cpu >= 0) {
                cpuSum += cpu;
                cpuSamples++;
            }
        }

        void add(long interval, boolean singleplayer) {
            if (singleplayer && interval > GAP_NS) {
                gaps++;
                gapNs += interval;
                return;
            }
            if (ticks == intervals.length) {
                intervals = Arrays.copyOf(intervals, ticks * 2);
            }
            intervals[ticks++] = interval;
        }

        @Override
        public String toString() {
            long[] sorted = Arrays.copyOf(intervals, ticks);
            Arrays.sort(sorted);
            long total = 0L;
            for (long v : sorted) {
                total += v;
            }
            StringBuilder s = new StringBuilder(name);
            if (wallNs > 0) {
                s.append(String.format(Locale.ROOT, " %.1fs", wallNs / 1e9));
            }
            if (ticks > 0) {
                s.append(String.format(Locale.ROOT, " ticks %d mean %.0fms p95 %.0fms max %.0fms", ticks, total / 1e6 / ticks,
                    sorted[Math.min(ticks - 1, (int) Math.ceil(ticks * 0.95) - 1)] / 1e6, sorted[ticks - 1] / 1e6));
            }
            if (gaps > 0) {
                s.append(String.format(Locale.ROOT, " paused-or-stalled %d (%.1fs)", gaps, gapNs / 1e9));
            }
            if (cpuSamples > 0) {
                s.append(String.format(Locale.ROOT, " cpu %.0f%%", 100 * cpuSum / cpuSamples));
            }
            if (gcMs >= 0) {
                s.append(" gc ").append(gcMs).append("ms");
            }
            return s.toString();
        }
    }

    private static long gcMillis() {
        long total = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            total += Math.max(0L, gc.getCollectionTime());
        }
        return total;
    }

    /**
     * The whole computer's CPU load, 0 to 1, since the last reading, or -1 where the JVM does
     * not say (com.sun.management is HotSpot's, and Java 8 has no getCpuLoad).
     */
    private static double systemCpuLoad() {
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        try {
            Object load = Class.forName("com.sun.management.OperatingSystemMXBean").getMethod("getSystemCpuLoad").invoke(os);
            return load instanceof Double ? (Double) load : -1;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return -1;
        }
    }
}
