package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.util.Json;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Whether Minecraft has a world open, for the commands that write into a world folder or read
 * one. Minecraft holds a lock on the world's session.lock from 1.16 on. Before, only the mod can
 * tell: it holds one on session.lock in its own settings folder (mod-common WorldOpenLock),
 * which names the open world's folders. The system lets go of either when the process ends,
 * a crash included, so neither is ever left behind.
 */
final class OpenWorld {
    static final String SESSION_LOCK = "session.lock";
    /** mod-common WorldOpenLock.LOCKED_BYTE: past the end of the file, so that Windows lets others read it. */
    static final long LOCKED_BYTE = 1L << 40;
    private static final String[] CONFIG_DIRS = {"config/dragonbackup", "plugins/DragonBackup"};
    /** How far above a world its game folder may be (saves/World, or a level-name with folders). */
    private static final int LEVELS_UP = 4;

    private OpenWorld() {
    }

    /**
     * The world Minecraft has open in folder: the folder itself, one in it (a server folder, or
     * a snapshot of several Bukkit world folders) or one in its saves/. Null if there is none.
     */
    static Path in(Path folder) {
        List<Path> candidates = new ArrayList<>();
        candidates.add(folder);
        candidates.addAll(folders(folder));
        candidates.addAll(folders(folder.resolve("saves")));
        for (Path world : candidates) {
            if (held(world.resolve(SESSION_LOCK), 0) || modHolds(world)) {
                return world;
            }
        }
        return null;
    }

    private static List<Path> folders(Path dir) {
        List<Path> out = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, Files::isDirectory)) {
                ds.forEach(out::add);
            } catch (IOException | RuntimeException e) {
                // cannot be listed: nothing to say about it
            }
        }
        return out;
    }

    /** Whether another process holds a lock on the file's byte. Not if that cannot be told (no locks on this drive). */
    private static boolean held(Path lock, long at) {
        if (!Files.isRegularFile(lock)) {
            return false;
        }
        try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.WRITE)) {
            FileLock l = ch.tryLock(at, 1, false);
            if (l == null) {
                return true;
            }
            l.release();
        } catch (IOException | RuntimeException e) {
            // read-only, or no locks here
        }
        return false;
    }

    /** Whether the mod in the world's game says it has the world open. */
    private static boolean modHolds(Path world) {
        if (!Files.isRegularFile(world.resolve("level.dat")) && !Files.isRegularFile(world.resolve(SESSION_LOCK))) {
            return false;  // not a world
        }
        Path real = real(world);
        Path up = real.getParent();
        for (int i = 0; i < LEVELS_UP && up != null; i++, up = up.getParent()) {
            for (String dir : CONFIG_DIRS) {
                Path lock = up.resolve(dir).resolve(SESSION_LOCK);
                if (held(lock, LOCKED_BYTE) && names(lock, real)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean names(Path lock, Path world) {
        try {
            Map<String, Object> open = Json.parseObject(Files.readAllBytes(lock));
            Object worlds = open.get("worlds");
            if (worlds instanceof List) {
                for (Object w : (List<?>) worlds) {
                    if (real(Paths.get(String.valueOf(w))).equals(world)) {
                        return true;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // unreadable: not known to be this world
        }
        return false;
    }

    private static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    /** Why a restore into a folder is refused while the game has a world in it open. */
    static String refusal(Path world) {
        return "Minecraft has the world " + world + " open. Nothing was restored: the game would overwrite what a restore changes, and"
                + " could damage the world. Close the world (or stop the server), then run the same command again.";
    }

    /**
     * Held while a command writes into folder: another restore from the command line into it is
     * refused, and Minecraft 1.16 or later does not open the world in it. Throws if Minecraft has
     * a world in it open, or another restore is writing to it. Where there are no locks, nothing
     * is held.
     */
    static Closeable hold(Path folder) throws IOException {
        Path open = in(folder);
        if (open != null) {
            throw new IOException(refusal(open));
        }
        // One file per output folder, in the system's temporary folder: a restore leaves nothing of its own in the output.
        Path mark = Paths.get(System.getProperty("java.io.tmpdir"), "dragonbackup-restoring-"
                + UUID.nameUUIDFromBytes(place(folder).toString().getBytes(StandardCharsets.UTF_8)) + ".lock");
        List<FileChannel> held = new ArrayList<>();
        if (!lock(mark, held, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            throw new IOException("Another restore is writing to " + folder + ". Nothing was restored: run this command again once it is done.");
        }
        Path session = folder.resolve(SESSION_LOCK);
        if (Files.isRegularFile(session) && !lock(session, held, StandardOpenOption.WRITE)) {
            close(held, mark);
            throw new IOException(refusal(folder));  // opened just now
        }
        return () -> close(held, mark);
    }

    /** The folder's place on the disk, though the folder may not exist yet. */
    private static Path place(Path folder) {
        Path p = folder.toAbsolutePath().normalize();
        return Files.exists(p) || p.getParent() == null ? real(p) : real(p.getParent()).resolve(p.getFileName());
    }

    /** False if another process has the file locked; true with the lock added to held, or if it cannot be locked at all. */
    private static boolean lock(Path file, List<FileChannel> held, StandardOpenOption... options) {
        FileChannel ch = null;
        try {
            ch = FileChannel.open(file, options);
            if (ch.tryLock() != null) {
                held.add(ch);
                return true;
            }
            ch.close();
            return false;
        } catch (IOException | RuntimeException e) {
            try {
                if (ch != null) {
                    ch.close();
                }
            } catch (IOException ignored) {
                // nothing was locked
            }
            return true;
        }
    }

    private static void close(List<FileChannel> held, Path mark) {
        boolean deleted = false;
        try {
            deleted = Files.deleteIfExists(mark);  // while it is locked, so never another restore's
        } catch (IOException ignored) {
            // Windows deletes no open file: below
        }
        for (FileChannel ch : held) {
            try {
                ch.close();
            } catch (IOException ignored) {
                // released when the process ends
            }
        }
        try {
            if (!deleted) {
                Files.deleteIfExists(mark);
            }
        } catch (IOException ignored) {
            // an empty file in the temporary folder
        }
    }
}
