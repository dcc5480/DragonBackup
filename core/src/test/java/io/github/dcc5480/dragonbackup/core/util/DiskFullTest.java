package io.github.dcc5480.dragonbackup.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Path;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiskFullTest {
    @Test
    void theSystemsOwnWordsMeanAFullDisk(@TempDir Path dir) {
        IOException linux = new FileSystemException(dir.resolve("a").toString(), null, "No space left on device");
        IOException windows = new IOException("There is not enough space on the disk");
        RuntimeException sqlite = new RuntimeException("Cannot store chunk region/r.0.0.mca:1,2",
                new SQLException("[SQLITE_FULL] Insertion failed because database is full (database or disk is full)"));
        for (Exception e : new Exception[] {linux, windows, sqlite}) {
            assertTrue(DiskFull.means(e, dir), e.toString());
            String message = DiskFull.message(e, dir);
            assertTrue(message.startsWith("The disk holding " + dir + " is full ("), message);
            assertTrue(message.endsWith("(" + e.getMessage() + ")"), message);
        }
    }

    @Test
    void anIoErrorWithRoomLeftIsNotCalledAFullDisk(@TempDir Path dir) {
        // The temp folder's disk has more than 64 MB free on any machine that runs the tests.
        IOException io = new IOException("[SQLITE_IOERR_SHMSIZE] I/O error within xShmMap (disk I/O error)");
        assertFalse(DiskFull.means(io, dir));
        assertEquals(io.getMessage(), DiskFull.message(io, dir));
        IOException other = new IOException("Permission denied");
        assertEquals("Permission denied", DiskFull.message(other, dir));
    }
}
