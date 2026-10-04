package io.github.dcc5480.dragonbackup.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Monthly store logs, with earlier months compressed. */
class LogTest {
    @Test
    void monthsOfLogFileNames() {
        assertEquals("2026-09", Log.monthOf("dragonbackup-2026-09.log"));
        assertEquals("2026-03", Log.monthOf("mod-backup_20260329_014109.log"));
        assertNull(Log.monthOf("dragonbackup-2026-09.log.gz"));
        assertNull(Log.monthOf("notes.log"));
    }

    @Test
    void earlierMonthsAreCompressedIntoOneFileEach(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve("backup_20260829_010000.log"), "old backup\n".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("dragonbackup-2026-08.log"), "august\n".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("dragonbackup-2026-09.log"), "september\n".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("dragonbackup-2026-10.log"), "october\n".getBytes(StandardCharsets.UTF_8));

        Log.archive(dir, "2026-10");
        assertTrue(Files.exists(dir.resolve("dragonbackup-2026-10.log")), "the current month stays plain");
        assertFalse(Files.exists(dir.resolve("dragonbackup-2026-08.log")));
        assertFalse(Files.exists(dir.resolve("backup_20260829_010000.log")));
        assertEquals("### backup_20260829_010000.log" + System.lineSeparator() + "old backup\naugust\n",
            gunzip(dir.resolve("dragonbackup-2026-08.log.gz")));
        assertEquals("september\n", gunzip(dir.resolve("dragonbackup-2026-09.log.gz")));

        // A log written late for September is added to its archive.
        Files.write(dir.resolve("dragonbackup-2026-09.log"), "late\n".getBytes(StandardCharsets.UTF_8));
        Log.archive(dir, "2026-10");
        assertEquals("september\nlate\n", gunzip(dir.resolve("dragonbackup-2026-09.log.gz")));
    }

    private static String gunzip(Path p) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new GZIPInputStream(Files.newInputStream(p))) {
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
