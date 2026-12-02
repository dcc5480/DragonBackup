package io.github.dcc5480.dragonbackup;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The time-left estimate the mods show for backups and restores (mod-common, no Minecraft). */
class ProgressEstimateTest {
    private static final long MB = 1_000_000L;
    private static final List<String> BACKUP = Collections.singletonList(ProgressEstimate.BACKUP);
    private static final List<String> RESTORE = Arrays.asList(ProgressEstimate.BACKUP, ProgressEstimate.VALIDATION,
        ProgressEstimate.RESTORE);

    private static long[] phases(long backup, long validation, long restore) {
        return new long[] {backup, validation, restore};
    }

    @Test
    void aSteadyBackupCountsDownToTheEnd() {
        ProgressEstimate e = new ProgressEstimate(BACKUP, null, -1, 0, 4, 0);
        double lastShare = 0;
        for (int s = 1; s <= 9; s++) {
            e.sample(s * 1000L, "backup", phases(1000 * MB, -1, -1), phases(s * 100 * MB, 0, 0));
            assertTrue(e.fraction() >= lastShare, "the share never goes back");
            lastShare = e.fraction();
        }
        assertEquals(1, e.secondsLeft(), 1, "100 MB/s with 100 MB left");
        // The estimate counts down smoothly, a little behind the latest reading.
        assertTrue(e.fraction() > 0.8 && e.fraction() < 0.95, String.valueOf(e.fraction()));
    }

    @Test
    void noEstimateBeforeItSettles() {
        ProgressEstimate e = new ProgressEstimate(BACKUP, null, -1, 0, 4, 0);
        e.sample(1000, "backup", phases(1000 * MB, -1, -1), phases(100 * MB, 0, 0));
        assertEquals(-1, e.secondsLeft());
        e.sample(ProgressEstimate.SETTLE_MS, "backup", phases(1000 * MB, -1, -1), phases(500 * MB, 0, 0));
        assertTrue(e.secondsLeft() >= 0);
    }

    @Test
    void aLargeFileSlowsTheEstimateWithoutMovingTheShareBack() {
        ProgressEstimate e = new ProgressEstimate(BACKUP, null, -1, 0, 4, 0);
        for (int s = 1; s <= 6; s++) {
            e.sample(s * 1000L, "backup", phases(2000 * MB, -1, -1), phases(s * 100 * MB, 0, 0));
        }
        double share = e.fraction();
        long left = e.secondsLeft();
        for (int s = 7; s <= 12; s++) {  // a large file: nothing done for six seconds
            e.sample(s * 1000L, "backup", phases(2000 * MB, -1, -1), phases(600 * MB, 0, 0));
            assertTrue(e.fraction() >= share);
        }
        assertTrue(e.secondsLeft() > left - 6, "the stall pushes the end out: " + left + " -> " + e.secondsLeft());
    }

    @Test
    void laterPhasesUseTheRatesThisWorldMeasuredBefore() {
        Map<String, Double> rates = new HashMap<String, Double>();
        rates.put(ProgressEstimate.BACKUP, 100.0 * MB);
        rates.put(ProgressEstimate.VALIDATION, 200.0 * MB);
        rates.put(ProgressEstimate.RESTORE, 50.0 * MB);
        ProgressEstimate e = new ProgressEstimate(RESTORE, rates, -1, 0, 4, 0);
        // The pre-restore backup has just started; the restore's work is known from the start.
        e.sample(ProgressEstimate.SETTLE_MS, "backup", phases(1000 * MB, -1, 500 * MB), phases(0, 0, 0));
        // 10 s of backup, 5 s of checking what it read, 10 s of restore.
        assertEquals(25, e.secondsLeft(), 2);
    }

    @Test
    void withoutHistoryTheMachinesOwnSpeedScalesTheDefaults() {
        ProgressEstimate e = new ProgressEstimate(RESTORE, null, -1, 0, 4, 0);
        long t = 0;
        for (int s = 1; s <= 10; s++) {  // the backup runs at twice the default rate
            t = s * 1000L;
            long rate = (long) (2 * ProgressEstimate.DEFAULT_RATES.get(ProgressEstimate.BACKUP));
            e.sample(t, "backup", phases(20 * rate, -1, 10 * rate), phases(s * rate, 0, 0));
        }
        // 10 s more backup, then checking all it read (twice as fast as the backup with four
        // threads, times 2), and the restore (times 2); the smoothed estimate is a little behind.
        assertEquals(10 + 10 + 10, e.secondsLeft(), 4);
    }

    @Test
    void anUncountedBackupUsesTheLastBackupsSize() {
        ProgressEstimate unknown = new ProgressEstimate(BACKUP, null, -1, 0, 4, 0);
        unknown.sample(ProgressEstimate.SETTLE_MS, null, phases(-1, -1, -1), phases(0, 0, 0));
        assertEquals(-1, unknown.secondsLeft());
        Map<String, Double> rates = Collections.singletonMap(ProgressEstimate.BACKUP, 100.0 * MB);
        ProgressEstimate known = new ProgressEstimate(BACKUP, rates, 3000 * MB, 0, 4, 0);
        known.sample(ProgressEstimate.SETTLE_MS, null, phases(-1, -1, -1), phases(0, 0, 0));
        assertEquals(30, known.secondsLeft(), 1);
    }

    @Test
    void copyingTheWorldCountsForTheTimeItTookLastTime() {
        Map<String, Double> rates = Collections.singletonMap(ProgressEstimate.BACKUP, 100.0 * MB);
        ProgressEstimate e = new ProgressEstimate(Arrays.asList(ProgressEstimate.COPY, ProgressEstimate.BACKUP), rates, 1000 * MB, 20, 4, 0);
        e.stage(ProgressEstimate.COPY, 0);
        e.tick(ProgressEstimate.SETTLE_MS);
        assertEquals(ProgressEstimate.COPY, e.currentPhase());
        assertEquals(15 + 10, e.secondsLeft(), 2);
        assertEquals(5.0, e.copySeconds(ProgressEstimate.SETTLE_MS), 0.01);
        e.stage(null, ProgressEstimate.SETTLE_MS);
        assertEquals(-1.0, e.copySeconds(ProgressEstimate.SETTLE_MS), 0.01);
    }

    @Test
    void finishingShowsAllDoneAndReportsTheRates() {
        ProgressEstimate e = new ProgressEstimate(BACKUP, null, -1, 0, 4, 0);
        for (int s = 1; s <= 4; s++) {
            e.sample(s * 1000L, "backup", phases(400 * MB, -1, -1), phases(s * 100 * MB, 0, 0));
        }
        e.finish();
        assertEquals(1.0, e.fraction(), 0);
        assertEquals(100.0 * MB, e.measuredRates().get(ProgressEstimate.BACKUP), 1.0 * MB);
        assertEquals(400 * MB, e.backupWork());
    }

    @Test
    void timeLeftReadsTheWayPeopleSayIt() {
        assertEquals("a few seconds left", ProgressEstimate.describeLeft(4));
        assertEquals("about 25 s left", ProgressEstimate.describeLeft(23));
        assertEquals("about 3 min left", ProgressEstimate.describeLeft(170));
        assertEquals("about 1 h left", ProgressEstimate.describeLeft(3620));
        assertEquals("about 2 h 15 min left", ProgressEstimate.describeLeft(2 * 3600 + 17 * 60));
    }
}
