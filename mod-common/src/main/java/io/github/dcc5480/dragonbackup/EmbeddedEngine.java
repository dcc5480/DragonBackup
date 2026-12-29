package io.github.dcc5480.dragonbackup;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * The backup engine bundled inside the mod jar ({@code dragonbackup/dragonbackup-cli.jar}, built
 * from core/). It runs as a separate Java process using the game's own Java, so backups
 * need nothing installed and never load the engine's classes into the game.
 *
 * <p>The embedded jar is extracted once to {@code config/dragonbackup/cli/}; its file name
 * includes a checksum, so a mod update extracts the new engine beside the old one, which it
 * then deletes. Backups leave cli/ out.
 *
 * <p>The mod jar is also the command-line tool: {@code java -jar <mod jar> --store STORE
 * list} runs the engine CLI without Minecraft ({@link #main}).
 */
public final class EmbeddedEngine {
    static final String RESOURCE = "/dragonbackup/dragonbackup-cli.jar";
    private static Path extracted;

    private EmbeddedEngine() {
    }

    public static boolean available() {
        return EmbeddedEngine.class.getResource(RESOURCE) != null;
    }

    /**
     * The command prefix that runs the engine CLI: [java, ..., -jar, engine.jar, options].
     *
     * @param threads worker threads (config {@code backupThreads}); 0 or less means
     *                {@link #defaultThreads}
     * @param memoryMb the engine's heap limit in MB (config {@code engineMemoryMB}); 0 or
     *                 less leaves Java's default, a quarter of the computer's memory
     */
    public static List<String> command(Path configDir, int threads, int memoryMb) throws IOException {
        return prefix(configDir, threads > 0 ? threads : defaultThreads(), memoryMb);
    }

    /** As {@link #command(Path, int, int)}, for a restore (config {@code restoreThreads}): 0 or less threads means {@link #restoreThreads}. */
    public static List<String> restoreCommand(Path configDir, int threads, int memoryMb) throws IOException {
        return prefix(configDir, threads > 0 ? threads : restoreThreads(), memoryMb);
    }

    private static synchronized List<String> prefix(Path configDir, int threads, int memoryMb) throws IOException {
        Path jar = extract(configDir);
        List<String> cmd = new ArrayList<String>();
        cmd.add(javaExecutable());
        if (javaMajorVersion() >= 17) {
            // sqlite-jdbc loads a native library; newer Java versions warn unless allowed.
            cmd.add("--enable-native-access=ALL-UNNAMED");
        }
        if (memoryMb > 0) {
            cmd.add("-Xmx" + memoryMb + "m");
        }
        cmd.add("-jar");
        cmd.add(jar.toAbsolutePath().toString());
        cmd.add("--threads");
        cmd.add(Integer.toString(threads));
        return cmd;
    }

    /**
     * The engine command prefix run below the game's priority: under nice (niceness) where
     * there is one, and with the engine's --priority (below-normal or lowest), which lowers
     * its threads where Java thread priorities count (Windows). Below the game's priority the
     * engine only gives way when the game wants the CPU: on a machine with cores to spare,
     * backups take as long as before.
     */
    static List<String> lowered(List<String> prefix, int niceness, String priority) {
        List<String> cmd = new ArrayList<String>();
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        if (!windows && new java.io.File("/usr/bin/nice").canExecute()) {
            cmd.add("/usr/bin/nice");
            cmd.add("-n");
            cmd.add(Integer.toString(niceness));
        }
        cmd.addAll(prefix);
        cmd.add("--priority");
        cmd.add(priority);
        return cmd;
    }

    /**
     * A quarter of the CPU cores, rounded, from 1 to 4 (1 below 6 cores, 2 on 6-9, 3 on 10-13,
     * 4 from 14). Measured: on a tester's 16-core Windows machine, playing, 6 threads left the
     * game's ticks as they were with 2 (p95 55-60 ms) and backed up in about half the time;
     * on a 12-core Mac (6 performance cores), a 5.6 GB 26.3 world on a server compressed whole
     * in 21.8 s with 2 threads, 18.9 s with 3 and 16.3 s with 6, its ticks the same (p95 54-59
     * ms, longest 55-60 ms). An earlier singleplayer measurement there had 6 threads make the
     * longest ticks 145-187 ms (62-94 ms with 2): a quarter stays clear of that.
     */
    static int defaultThreads() {
        return Math.max(1, Math.min(4, (Runtime.getRuntime().availableProcessors() + 2) / 4));
    }

    /**
     * Half the CPU cores, at most 8: nobody plays during a restore (singleplayer is paused
     * behind the restore screen, a server locks players out), and diffs make restores
     * CPU-bound (a 4.9 GB world with 76,000 diffs: 136 s with 1 thread, 70 s with 2, 37 s
     * with 4, 22 s with 8).
     */
    static int restoreThreads() {
        return Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
    }

    static String javaExecutable() {
        String home = System.getProperty("java.home");
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        if (home != null) {
            Path bin = Paths.get(home, "bin", windows ? "java.exe" : "java");
            if (Files.isRegularFile(bin)) {
                return bin.toString();
            }
        }
        return "java";
    }

    static int javaMajorVersion() {
        String spec = System.getProperty("java.specification.version", "1.8");
        try {
            return spec.startsWith("1.") ? Integer.parseInt(spec.substring(2)) : Integer.parseInt(spec);
        } catch (NumberFormatException e) {
            return 8;
        }
    }

    /**
     * Where the command line unpacks the engine: a folder in the temporary folder, one per
     * user. On a shared computer that folder is everybody's, and what is unpacked is run, so
     * it must be this user's and closed to writes by others; otherwise a new one is used for
     * this run.
     */
    private static Path commandLineFolder() throws IOException {
        String user = System.getProperty("user.name", "").replaceAll("[^A-Za-z0-9._-]", "_");
        Path dir = Paths.get(System.getProperty("java.io.tmpdir"), "dragonbackup-cli-" + user);
        java.nio.file.attribute.PosixFileAttributeView posix = java.nio.file.Files.getFileAttributeView(dir,
            java.nio.file.attribute.PosixFileAttributeView.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (posix == null) {
            return dir;  // Windows: the temporary folder is the user's own
        }
        try {
            Files.createDirectory(dir, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            return dir;
        } catch (IOException e) {
            // there already, or it cannot be made
        }
        try {
            java.nio.file.attribute.PosixFileAttributes a = posix.readAttributes();
            if (a.isDirectory() && a.owner().getName().equals(System.getProperty("user.name"))
                    && !a.permissions().contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE)
                    && !a.permissions().contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE)) {
                return dir;
            }
        } catch (IOException e) {
            // not there
        }
        final Path once = Files.createTempDirectory("dragonbackup-cli");  // this user's only
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            java.io.File[] files = once.toFile().listFiles();
            for (java.io.File f : files == null ? new java.io.File[0] : files) {
                f.delete();
            }
            once.toFile().delete();
        }));
        return once;
    }

    /** Runs the embedded engine's command-line interface (the mod jar's Main-Class). */
    public static void main(String[] args) throws Exception {
        Path jar = extract(commandLineFolder(), false);
        // Parent: the platform/extension loader, which provides java.sql (JDBC) but none of
        // the mod's own classes.
        ClassLoader parent = ClassLoader.getSystemClassLoader().getParent();
        java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[]{jar.toUri().toURL()}, parent);
        Class<?> main = Class.forName("io.github.dcc5480.dragonbackup.core.cli.Main", true, loader);
        Object code = main.getMethod("run", String[].class, java.io.PrintStream.class, java.io.PrintStream.class)
                .invoke(null, args, System.out, System.err);
        ProcessExit.exit((Integer) code);
    }

    private static Path extract(Path configDir) throws IOException {
        return extract(configDir, true);
    }

    private static Path extract(Path configDir, boolean underCli) throws IOException {
        if (extracted != null && Files.isRegularFile(extracted)) {
            return extracted;
        }
        byte[] data;
        try (InputStream in = EmbeddedEngine.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IOException("The backup engine is missing from the mod jar (" + RESOURCE + ")");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(8 << 20);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            data = out.toByteArray();
        }
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        Path dir = underCli ? configDir.resolve("cli") : configDir;
        Files.createDirectories(dir);
        Path target = dir.resolve(String.format("dragonbackup-cli-%08x-%d.jar", crc.getValue(), data.length));
        // Compared byte for byte once per start, not just by size: a file of the same name and
        // size that something else changed is written again before the game runs it.
        if (!Files.isRegularFile(target) || Files.size(target) != data.length || !java.util.Arrays.equals(Files.readAllBytes(target), data)) {
            // Unique temporary name: several servers on one machine may extract at once.
            Path tmp = dir.resolve(target.getFileName() + "." + System.nanoTime() + ".tmp");
            Files.write(tmp, data);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        if (underCli) {
            removeOlderEngines(dir, target);
        }
        extracted = target;
        return target;
    }

    /**
     * Deletes engines earlier versions of the mod unpacked into cli/ (one per version, 8 MB
     * each, never used again). Helpers that outlive the game run from a copy of their own
     * (BackupProcess.runFromCopy); a file still open is left for the next start.
     */
    private static void removeOlderEngines(Path dir, Path current) {
        try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(dir, "dragonbackup-cli-*.jar")) {
            for (Path old : files) {
                if (!old.getFileName().equals(current.getFileName())
                        && old.getFileName().toString().matches("dragonbackup-cli-[0-9a-f]{8}-[0-9]+\\.jar")) {
                    try {
                        Files.deleteIfExists(old);
                    } catch (IOException e) {
                        // in use (Windows): next time
                    }
                }
            }
        } catch (IOException e) {
            // the folder cannot be listed: nothing to tidy
        }
    }

    private static ClassLoader engineClasses;
    private static boolean engineClassesFailed;

    /**
     * What a world's backup will leave out (the engine's ScanPolicy.worldCopyFilter), for
     * the copy made before it; null if the engine cannot be loaded here, and then the copy
     * takes everything, as the backup filters anyway. The engine's classes are loaded once,
     * in their own class loader (parent: the platform's, as for the command line), so they
     * never meet the game's or other mods' copies of the same libraries.
     */
    static synchronized java.util.function.Predicate<String> worldCopyFilter(Path configDir, Path root, Path policyFile, Path store) {
        return worldCopyRule("worldCopyFilter", configDir, root, policyFile, store);
    }

    /**
     * The links a world's backup goes through (its ">" rules; the engine's
     * ScanPolicy.worldCopyFollows), whose folder or file the copy takes in their place; null
     * as for worldCopyFilter, and then the copy takes links as links.
     */
    static synchronized java.util.function.Predicate<String> worldCopyFollows(Path configDir, Path root, Path policyFile, Path store) {
        return worldCopyRule("worldCopyFollows", configDir, root, policyFile, store);
    }

    /**
     * What the world's copy leaves out as unchanged since the store's last backup (the
     * engine's CopyIndex): null if nothing (no usable index, or the engine cannot be loaded
     * here), and then the copy takes everything. close() writes what it left out to
     * carriedOut, for mod-backup's --carried. policyFile: the rules, as for worldCopyFilter (a
     * file they move to the store's other section is copied).
     */
    static synchronized CopySkips copySkips(Path configDir, Path store, Path carriedOut, boolean bundle, Path policyFile) {
        if (engineClassesFailed) {
            return null;
        }
        try {
            if (engineClasses == null) {
                Path jar = extract(configDir);
                engineClasses = new java.net.URLClassLoader(new java.net.URL[]{jar.toUri().toURL()},
                    ClassLoader.getSystemClassLoader().getParent());
            }
            Class<?> index = Class.forName("io.github.dcc5480.dragonbackup.core.snapshot.CopyIndex", true, engineClasses);
            Object skips = index.getMethod("open", Path.class, Path.class, boolean.class, Path.class)
                .invoke(null, store, carriedOut, bundle, policyFile);
            return skips == null ? null : new CopySkips(skips);
        } catch (Throwable t) {
            Log.warn("The world copy takes every file (what is unchanged since the last backup could not be read: {})", String.valueOf(t));
            return null;
        }
    }

    /** The engine's CopyIndex.Skips, seen through the platform's interfaces and reflection (its own class loader). */
    static final class CopySkips implements java.io.Closeable {
        private final Object skips;
        private final java.util.function.BiPredicate<Path, String> test;

        @SuppressWarnings("unchecked")
        CopySkips(Object skips) {
            this.skips = skips;
            this.test = (java.util.function.BiPredicate<Path, String>) skips;
        }

        /** Whether the file at rel (relative to root, the folder copied; '/'-separated) is left out. */
        boolean test(Path root, String rel) {
            return test.test(root, rel);
        }

        int count() {
            return ((Number) call("count")).intValue();
        }

        long bytes() {
            return ((Number) call("bytes")).longValue();
        }

        private Object call(String method) {
            try {
                return skips.getClass().getMethod(method).invoke(skips);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void close() throws java.io.IOException {
            ((java.io.Closeable) skips).close();
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.function.Predicate<String> worldCopyRule(String method, Path configDir, Path root, Path policyFile,
                                                                     Path store) {
        if (engineClassesFailed) {
            return null;
        }
        try {
            if (engineClasses == null) {
                Path jar = extract(configDir);
                engineClasses = new java.net.URLClassLoader(new java.net.URL[]{jar.toUri().toURL()},
                    ClassLoader.getSystemClassLoader().getParent());
            }
            Class<?> policy = Class.forName("io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy", true, engineClasses);
            return (java.util.function.Predicate<String>) policy.getMethod(method, Path.class, Path.class, Path.class)
                .invoke(null, root, policyFile, store);
        } catch (java.lang.reflect.InvocationTargetException e) {
            // This world's rules could not be read (the backup will say why): this copy takes everything.
            Log.warn("The world copy takes everything (its rules could not be read: {})", String.valueOf(e.getCause()));
            return null;
        } catch (Throwable t) {
            engineClassesFailed = true;
            Log.warn("The world copy takes everything (what backups leave out could not be read: {})", String.valueOf(t));
            return null;
        }
    }
}
