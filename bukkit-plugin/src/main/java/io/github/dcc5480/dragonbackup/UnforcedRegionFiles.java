package io.github.dcc5480.dragonbackup;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The save before a backup without the disk flush where neither UnforcedSave's waits nor
 * VanillaStorage apply: Spigot 1.16-1.17. Their own "save-all flush" stays (their save
 * without flush leaves chunks out); only its last step, forcing every open
 * region file to the disk (RegionFile's one FileChannel, force()), is left out: each open
 * region file's channel is replaced by an UnforcedChannel, which passes everything on and
 * skips force() only while the save runs. The server thread still waits for the writes, but
 * not for the disk: with sync-chunk-writes (on by default) the region files are opened with
 * DSYNC, and while the save runs the UnforcedChannel writes through a channel without it,
 * found by the region file's path (its cache's folder and map key). On a hard disk the save
 * of a fresh server's spawn areas took longer than Spigot's 60 s watchdog with DSYNC.
 *
 * <p>Region files are found by type from CraftWorld.getHandle() (Spigot renames members):
 * Minecraft's objects breadth first, and the region file caches' maps (RegionFileStorage, or
 * RegionFileCache under Spigot's names). A region file first opened during the save is
 * forced as usual (a fresh server may have none open yet). Replacing the final field takes
 * reflection that Java allows up to now (these Minecraft versions run on Java 8 to 21); where
 * it is refused, or nothing is found, the save forces as before. Paper before 1.19.4 needs
 * none of this: its save forces no region file unless its flush-regions-on-save option asks
 * (seen on 1.16.5-1.18.2: region files in place, no force called).
 */
final class UnforcedRegionFiles {
    private static final int MAX_DEPTH = 8;

    private UnforcedRegionFiles() {
    }

    /** Server thread. The open region files' channels replaced (or already), or -1 if none could be. */
    static int wrap(List<World> worlds) {
        try {
            Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            List<Object> regionFiles = new ArrayList<Object>();
            Map<Object, Path> paths = new IdentityHashMap<Object, Path>();
            Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
            for (World world : worlds) {
                Object level = world.getClass().getMethod("getHandle").invoke(world);
                collect(level, server, seen, regionFiles, paths);
            }
            int wrapped = 0;
            for (Object regionFile : regionFiles) {
                Field channel = channelField(regionFile.getClass());
                if (channel == null) {
                    continue;
                }
                channel.setAccessible(true);
                Object current = channel.get(regionFile);
                Path path = sameFile(paths.get(regionFile), current);
                if (current instanceof UnforcedChannel && (path == null || ((UnforcedChannel) current).path != null)) {
                    wrapped++;
                } else if (current instanceof UnforcedChannel) {
                    // Put in place by a version that did not know the path: the same original, now with it.
                    channel.set(regionFile, new UnforcedChannel(((UnforcedChannel) current).delegate, path));
                    wrapped++;
                } else if (current instanceof FileChannel && ((FileChannel) current).isOpen()) {
                    channel.set(regionFile, new UnforcedChannel((FileChannel) current, path));
                    wrapped++;
                }
            }
            Log.info("Region files whose force the save leaves out: {} of {} open", wrapped, regionFiles.size());
            return wrapped > 0 ? wrapped : -1;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.warn("Could not leave the disk flush out of the save ({}); saving with it", e.toString());
            return -1;
        }
    }

    private static void collect(Object level, Object server, Set<Object> seen, List<Object> regionFiles,
                                Map<Object, Path> paths) throws IllegalAccessException {
        Deque<Object[]> queue = new ArrayDeque<Object[]>();
        if (seen.add(level)) {
            queue.add(new Object[]{level, 0});
        }
        while (!queue.isEmpty()) {
            Object[] next = queue.poll();
            Object obj = next[0];
            int depth = (Integer) next[1];
            Class<?> c = obj.getClass();
            if (c.getSimpleName().equals("RegionFile")) {
                regionFiles.add(obj);
                continue;
            }
            if (depth >= MAX_DEPTH) {
                continue;
            }
            boolean cache = c.getSimpleName().equals("RegionFileStorage") || c.getSimpleName().equals("RegionFileCache");
            Path folder = cache ? folder(obj) : null;
            for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                for (Field f : k.getDeclaredFields()) {
                    Class<?> t = f.getType();
                    if (Modifier.isStatic(f.getModifiers()) || t.isPrimitive()) {
                        continue;
                    }
                    if (cache && Map.class.isAssignableFrom(t)) {
                        f.setAccessible(true);
                        Object map = f.get(obj);
                        if (map instanceof Map) {
                            // Read on the server thread while a storage thread may open and close region files.
                            List<Map.Entry<?, ?>> entries;
                            synchronized (obj) {
                                entries = new ArrayList<Map.Entry<?, ?>>();
                                for (Map.Entry<?, ?> e : ((Map<?, ?>) map).entrySet()) {
                                    entries.add(new java.util.AbstractMap.SimpleEntry<Object, Object>(e.getKey(), e.getValue()));
                                }
                            }
                            for (Map.Entry<?, ?> e : entries) {
                                Object v = e.getValue();
                                if (v != null && seen.add(v)) {
                                    if (folder != null && e.getKey() instanceof Long) {
                                        // The key is the region's ChunkPos as a long (x low, z high), as the cache names its file.
                                        long key = (Long) e.getKey();
                                        paths.put(v, folder.resolve("r." + (int) key + "." + (int) (key >>> 32) + ".mca"));
                                    }
                                    queue.add(new Object[]{v, depth + 1});
                                }
                            }
                        }
                        continue;
                    }
                    // Minecraft's own objects only, never back to the server or a level.
                    if (!t.getName().startsWith("net.minecraft.") || t.isInstance(server) || t.isInstance(level)) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object value = f.get(obj);
                    if (value != null && seen.add(value)) {
                        queue.add(new Object[]{value, depth + 1});
                    }
                }
            }
        }
    }

    /** path if it is the file the channel has open (as far as its size tells), else null. */
    private static Path sameFile(Path path, Object channel) {
        try {
            FileChannel ch = channel instanceof UnforcedChannel ? ((UnforcedChannel) channel).delegate : (FileChannel) channel;
            return path != null && ch != null && java.nio.file.Files.isRegularFile(path)
                    && java.nio.file.Files.size(path) == ch.size() ? path : null;
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    /** A region file cache's folder (its one File or Path field), or null. */
    private static Path folder(Object cache) throws IllegalAccessException {
        Path found = null;
        for (Field f : cache.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.getType() != File.class && f.getType() != Path.class) {
                continue;
            }
            f.setAccessible(true);
            Object v = f.get(cache);
            Path p = v instanceof File ? ((File) v).toPath() : (Path) v;
            if (found != null || p == null) {
                return null;
            }
            found = p;
        }
        return found;
    }

    /** Paper before 1.19.4 (its own PaperFileIOThread). */
    static boolean paper() {
        try {
            Class.forName("com.destroystokyo.paper.io.PaperFileIOThread");
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /** RegionFile's one FileChannel field, or null. */
    private static Field channelField(Class<?> c) {
        Field found = null;
        for (Field f : c.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == FileChannel.class) {
                if (found != null) {
                    return null;
                }
                found = f;
            }
        }
        return found;
    }
}
