package io.github.dcc5480.dragonbackup.core;

import io.github.dcc5480.dragonbackup.core.util.FileOps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Deletes and renames that other programs briefly get in the way of. */
class FileOpsTest {
    @Test
    void deleteSurvivesFilesAppearingWhileDeleting(@TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("world");
        for (int i = 0; i < 50; i++) {
            Path dir = root.resolve("region" + i);
            Files.createDirectories(dir);
            Files.write(dir.resolve("r.0.0.mca"), new byte[4096]);
        }
        // Like Finder writing .DS_Store into folders while they are being deleted.
        AtomicBoolean stop = new AtomicBoolean();
        Thread intruder = new Thread(() -> {
            long end = System.nanoTime() + 300_000_000L;
            while (!stop.get() && System.nanoTime() < end) {
                for (int i = 0; i < 50; i++) {
                    try {
                        Files.write(root.resolve("region" + i).resolve(".DS_Store"), new byte[]{1});
                    } catch (Exception ignored) {
                        // the folder is already gone
                    }
                }
            }
        });
        intruder.start();
        try {
            FileOps.deleteWithRetries(root);
        } finally {
            stop.set(true);
            intruder.join();
        }
        // The intruder may have recreated a folder after the last attempt; delete once more.
        FileOps.deleteWithRetries(root);
        assertFalse(Files.exists(root));
    }

    @Test
    void moveWaitsForAFileHeldOpenByAnotherProgram(@TempDir Path tmp) throws Exception {
        Path from = tmp.resolve("live");
        Files.createDirectories(from);
        Path file = from.resolve("level.dat");
        Files.write(file, new byte[]{1, 2, 3});
        CountDownLatch opened = new CountDownLatch(1);
        // Windows refuses to rename a folder while a file in it is open (antivirus, indexing).
        Thread holder = new Thread(() -> {
            try (InputStream in = Files.newInputStream(file)) {
                opened.countDown();
                Thread.sleep(400);
            } catch (Exception ignored) {
                opened.countDown();
            }
        });
        holder.start();
        opened.await();
        Path to = tmp.resolve("rollback");
        FileOps.moveWithRetries(from, to);
        holder.join();
        assertTrue(Files.exists(to.resolve("level.dat")));
        assertFalse(Files.exists(from));
    }

    @Test
    void aReadThatTimesOutIsTriedAgainAndThenGivenUp() throws Exception {
        // OneDrive's online-only files on macOS: "Operation timed out" at once, in bursts.
        AtomicInteger calls = new AtomicInteger();
        String read = FileOps.readWithRetries(() -> {
            if (calls.incrementAndGet() < 3) {
                throw new IOException("Operation timed out");
            }
            return "data";
        });
        assertEquals("data", read);
        assertEquals(3, calls.get());

        // Past the limit (3 s here, through the build's dragonbackup.readRetrySeconds): unavailable.
        FileOps.Unavailable gone = assertThrows(FileOps.Unavailable.class, () -> FileOps.readWithRetries(() -> {
            throw new IOException("Operation timed out");
        }));
        assertTrue(gone.getMessage().contains("check the connection"), gone.getMessage());

        // Other errors at once, as before.
        calls.set(0);
        assertThrows(java.nio.file.AccessDeniedException.class, () -> FileOps.readWithRetries(() -> {
            calls.incrementAndGet();
            throw new java.nio.file.AccessDeniedException("level.dat");
        }));
        assertEquals(1, calls.get());
    }

    @Test
    void networkFilesystemsAreToldByType() throws Exception {
        for (String type : new String[]{"cifs", "smb3", "smbfs", "nfs", "nfs4", "fuse.sshfs", "macfuse"}) {
            assertTrue(FileOps.isNetworkType(type), type);
        }
        for (String type : new String[]{"apfs", "ext4", "btrfs", "xfs", "vfat", "exfat", "NTFS", "fuse.portal", "tmpfs"}) {
            assertFalse(FileOps.isNetworkType(type), type);
        }
        assertFalse(FileOps.onNetworkFilesystem(Files.createTempDirectory("local")));
    }
}
