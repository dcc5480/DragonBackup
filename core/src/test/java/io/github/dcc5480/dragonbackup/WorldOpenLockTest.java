package io.github.dcc5480.dragonbackup;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The lock that tells the command-line tool which world the game has open (tests/ci/test_open_world.py checks the tool's side). */
class WorldOpenLockTest {
    @TempDir
    Path dir;

    private boolean held() throws Exception {
        try (FileChannel ch = FileChannel.open(dir.resolve("config/session.lock"), StandardOpenOption.WRITE)) {
            ch.tryLock(WorldOpenLock.LOCKED_BYTE, 1, false).release();
            return false;
        } catch (OverlappingFileLockException e) {
            return true;  // this process holds it
        }
    }

    private int worlds() throws Exception {
        String text = new String(Files.readAllBytes(dir.resolve("config/session.lock")), StandardCharsets.UTF_8);
        JsonObject open = new JsonParser().parse(text).getAsJsonObject();
        return open.getAsJsonArray("worlds").size();
    }

    @Test
    void isHeldWhileAWorldIsOpenAndNamesItsFolders() throws Exception {
        Path config = dir.resolve("config");
        try {
            WorldOpenLock.take(config, Arrays.asList(dir.resolve("world"), dir.resolve("world_nether")));
            assertTrue(held());
            assertEquals(2, worlds());
            WorldOpenLock.release();
            assertFalse(held());
            WorldOpenLock.take(config, Collections.singletonList(dir.resolve("other")));  // the next world
            assertTrue(held());
            assertEquals(1, worlds());
        } finally {
            WorldOpenLock.release();
        }
        WorldOpenLock.release();  // already
    }
}
