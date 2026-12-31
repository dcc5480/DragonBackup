package io.github.dcc5480.dragonbackup;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Tells the command-line tool which world this game has open, so that it does not restore into
 * it (the engine's OpenWorld): a lock on session.lock in the mod's settings folder, which names
 * the world's folders. Minecraft holds such a lock in the world itself, but only from 1.16 on.
 * No backup or copy takes a file of that name. The system releases the lock when the process
 * ends, a crash included.
 */
final class WorldOpenLock {
    static final String FILE = "session.lock";
    /** The engine's OpenWorld.LOCKED_BYTE: past the end of the file, so that Windows lets others read it. */
    static final long LOCKED_BYTE = 1L << 40;

    private static FileChannel held;

    private WorldOpenLock() {
    }

    /** The server's world is open. */
    static synchronized void take(ServerPlatform server) {
        List<Path> worlds = new ArrayList<Path>();
        worlds.add(server.worldRoot());
        worlds.addAll(server.additionalWorldRoots());
        take(DragonBackupConfig.getModDirectory(), worlds);
    }

    static synchronized void take(Path folder, List<Path> worlds) {
        release();
        Path file = folder.resolve(FILE);
        JsonArray names = new JsonArray();
        for (Path world : worlds) {
            names.add(new JsonPrimitive(world.toAbsolutePath().normalize().toString()));
        }
        JsonObject open = new JsonObject();
        open.add("worlds", names);
        FileChannel ch = null;
        try {
            Files.createDirectories(folder);
            ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            if (ch.tryLock(LOCKED_BYTE, 1, false) != null) {
                ch.truncate(0);
                ByteBuffer text = ByteBuffer.wrap(open.toString().getBytes(StandardCharsets.UTF_8));
                while (text.hasRemaining()) {
                    ch.write(text);
                }
                held = ch;
                return;
            }
        } catch (IOException | RuntimeException e) {
            Log.info("Could not lock {}: {}", file, e.getMessage());  // a drive without locks: the tool cannot tell, as before
        }
        close(ch);
    }

    /** The world is closed. */
    static synchronized void release() {
        close(held);
        held = null;
    }

    private static void close(FileChannel ch) {
        try {
            if (ch != null) {
                ch.close();
            }
        } catch (IOException ignored) {
            // released when the process ends
        }
    }
}
