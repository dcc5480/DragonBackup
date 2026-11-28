package io.github.dcc5480.dragonbackup;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The time-left estimate replayed on progress recorded from real long operations
 * (tools/progress_check.py records them and runs this with DRAGONBACKUP_PROGRESS_TRACES set
 * to their folder; skipped otherwise). From the first minute on (or a quarter of the
 * operation, if it is shorter), while more than 5 s remain, each estimate must be within a
 * factor of 2 of the time that really remained (2.5 for an operation under 30 s, whose early
 * estimates rest on a few seconds of progress and whose time left barely shows), as the mods
 * meet these operations: a first backup with nothing measured before, the next one, a first
 * restore after it, and the next.
 */
class ProgressEstimateTraceTest {
    private static final double FACTOR = 2;
    private static final double SHORT_FACTOR = 2.5;
    private static final long SHORT_MS = 30_000;

    @Test
    void estimatesStayWithinAFactorOfTwoOnRecordedOperations() throws IOException {
        String dir = System.getenv("DRAGONBACKUP_PROGRESS_TRACES");
        assumeTrue(dir != null && !dir.isEmpty(), "no recorded traces (tools/progress_check.py)");
        List<String> report = new ArrayList<String>();
        List<String> failures = new ArrayList<String>();
        // As the mods meet them: a first backup with nothing measured before, the next with its
        // rates; a first restore after that backup (its own rate not measured yet), and the next.
        JsonObject backup = read(Paths.get(dir, "first backup.trace.json"));
        JsonObject restore = read(Paths.get(dir, "restore.trace.json"));
        ProgressEstimate first = replay(backup, Collections.<String, Double>emptyMap(), -1, "nothing measured before",
            report, failures);
        Map<String, Double> rates = new HashMap<String, Double>(first.measuredRates());
        replay(backup, rates, first.backupWork(), "with its rates", report, failures);
        ProgressEstimate firstRestore = replay(restore, rates, first.backupWork(), "after a backup", report, failures);
        rates.putAll(firstRestore.measuredRates());
        replay(restore, rates, first.backupWork(), "with its rates", report, failures);
        Files.write(Paths.get(dir, "report.txt"), String.join("\n", report).concat("\n").getBytes(StandardCharsets.UTF_8));
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }

    private static ProgressEstimate replay(JsonObject trace, Map<String, Double> prior, long priorBackupWork, String label,
                                           List<String> report, List<String> failures) {
        List<String> plan = new ArrayList<String>();
        for (JsonElement p : trace.getAsJsonArray("plan")) {
            plan.add(p.getAsString());
        }
        long end = trace.get("end_ms").getAsLong();
        long from = Math.max(ProgressEstimate.SETTLE_MS, Math.min(60_000, end / 4));
        int threads = trace.has("threads") ? trace.get("threads").getAsInt() : EmbeddedEngine.defaultThreads();
        ProgressEstimate e = new ProgressEstimate(plan, prior, priorBackupWork, 0, threads, 0);
        double worstLow = Double.MAX_VALUE, worstHigh = 0;
        long lowAt = 0, highAt = 0;
        int checked = 0, unknown = 0;
        long nextRead = 0;
        for (JsonElement s : trace.getAsJsonArray("samples")) {
            JsonArray a = s.getAsJsonArray();
            long t = a.get(0).getAsLong();
            if (t < nextRead) {
                continue;  // the mods read the progress file once a second (the trace has more)
            }
            nextRead = t + ProgressTracker.POLL_MS;
            String phase = a.get(1).isJsonNull() ? null : a.get(1).getAsString();
            e.sample(t, phase, longs(a.get(2).getAsJsonArray()), longs(a.get(3).getAsJsonArray()));
            double actual = (end - t) / 1000.0;
            if (t < from || actual <= 5) {
                continue;
            }
            long left = e.secondsLeft();
            if (left < 0) {
                unknown++;
                continue;
            }
            double ratio = Math.max(left, 1) / actual;
            if (ratio < worstLow) {
                worstLow = ratio;
                lowAt = t;
            }
            if (ratio > worstHigh) {
                worstHigh = ratio;
                highAt = t;
            }
            checked++;
        }
        String name = trace.get("name").getAsString() + " (" + label + ")";
        String line = String.format("%-40s %4.0f s  %3d checked  estimate/actual %s  %d without an estimate",
            name, end / 1000.0, checked, checked == 0 ? "-"
                : String.format("%.2f (at %.0f s) to %.2f (at %.0f s)", worstLow, lowAt / 1000.0, worstHigh, highAt / 1000.0),
            unknown);
        report.add(line);
        double factor = end < SHORT_MS ? SHORT_FACTOR : FACTOR;
        if (unknown > 0 || (checked > 0 && (worstLow < 1 / factor || worstHigh > factor))) {
            failures.add(line);
        }
        return e;
    }

    private static JsonObject read(Path file) throws IOException {
        return JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static long[] longs(JsonArray a) {
        long[] out = new long[a.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.get(i).getAsLong();
        }
        return out;
    }
}
