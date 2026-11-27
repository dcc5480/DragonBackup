package io.github.dcc5480.dragonbackup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SaveKeepAliveTest {
    // Times here and in SaveKeepAlive are System.nanoTime() cut to milliseconds: either can be 1 ms ahead.
    /** A server whose clock is not System.nanoTime(): a 1.15 client's runs from GLFW's timer, from zero. */
    static final class Server {
        long nextTickTime = 5_000L;
    }

    @Test
    void theFieldFollowsTheServersOwnClockAndStopsWithTheSave() throws Exception {
        Server server = new Server();
        long start = System.nanoTime();
        try (SaveKeepAlive keepAlive = SaveKeepAlive.begin(server, "notThisOne", "nextTickTime")) {
            Thread.sleep(SaveKeepAlive.EVERY_MS + 300);
        }
        long taken = (System.nanoTime() - start) / 1_000_000L;
        long after = server.nextTickTime;
        assertTrue(after >= 5_000L + SaveKeepAlive.EVERY_MS + 300 - 5, "set once more as the save ends: " + after);
        assertTrue(after <= 5_000L + taken + 1, "never ahead of the server's own clock: " + after + " after " + taken + " ms");
        Thread.sleep(SaveKeepAlive.EVERY_MS + 200);
        assertEquals(after, server.nextTickTime, "not set once the save is done");
    }

    @Test
    void theWatchdogIsShownTheTimeTheSaveHasTakenAdded() throws Exception {
        assertEquals(42L, SaveKeepAlive.nextTickTime(42L), "no save running");
        long start = System.nanoTime();
        try (SaveKeepAlive keepAlive = SaveKeepAlive.begin()) {
            Thread.sleep(100);
            long shown = SaveKeepAlive.nextTickTime(42L);
            long taken = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(shown >= 42L + 100 && shown <= 42L + taken + 1, "shown " + shown + " after " + taken + " ms");
        }
        assertEquals(42L, SaveKeepAlive.nextTickTime(42L), "the save done");
    }
}
