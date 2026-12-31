package io.github.dcc5480.dragonbackup.core.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** --priority lowers the engine's threads for one run (Windows honors it), then puts the caller's back. */
class PriorityTest {
    @TempDir
    Path dir;

    @Test
    void namesMapToJavaPriorities() {
        assertEquals(Thread.NORM_PRIORITY, Main.threadPriority("normal"));
        assertEquals(Thread.NORM_PRIORITY - 1, Main.threadPriority("below-normal"));  // Windows: BELOW_NORMAL
        assertEquals(Thread.MIN_PRIORITY, Main.threadPriority("lowest"));             // Windows: LOWEST
        assertThrows(Main.UsageException.class, () -> Main.threadPriority("idle"));
    }

    @Test
    void aRunAtLowPriorityBacksUpAndLeavesTheCallersPriority() throws Exception {
        Path world = Files.createDirectories(dir.resolve("world"));
        Files.write(world.resolve("level.dat"), new byte[]{1, 2, 3});
        int before = Thread.currentThread().getPriority();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = Main.run(new String[]{"--store", dir.resolve("store").toString(), "--priority", "lowest", "-q",
            "backup", world.toString(), "--no-game-folder"}, new PrintStream(out), new PrintStream(err));
        assertEquals(0, exit, err.toString(StandardCharsets.UTF_8.name()));
        assertEquals(before, Thread.currentThread().getPriority());

        exit = Main.run(new String[]{"--priority", "idle", "list"}, new PrintStream(out), new PrintStream(err));
        assertEquals(2, exit);
        assertTrue(err.toString(StandardCharsets.UTF_8.name()).contains("--priority is normal, below-normal or lowest"));
        assertEquals(before, Thread.currentThread().getPriority());
    }
}
