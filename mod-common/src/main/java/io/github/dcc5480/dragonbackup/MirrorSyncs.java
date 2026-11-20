package io.github.dcc5480.dragonbackup;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Mirrors (mirrorFolders) brought up to date after a backup, apart from it: the engine's
 * mod-mirror in a process of its own, in the background and at low priority (nice, where
 * there is one), so a backup or restore never waits for a slow drive or share. One sync per
 * store at a time: a backup that ends while its store's mirrors are still syncing asks for one
 * more sync after. The engine reads the store without its write lock (MirrorSync), so the
 * next backup goes on meanwhile. A mirror that cannot be updated is reported (problems); one
 * cut short (the game closed) is caught up by the next sync. Once a day (mirrorVerifyHours)
 * the same process then checks each mirror whole (mod-mirror --verify-every-hours), and a
 * damaged one is reported too.
 */
final class MirrorSyncs {
    /** Store pair -> whether another sync was asked for while one runs. */
    private static final Map<String, Boolean> RUNNING = new HashMap<String, Boolean>();

    private MirrorSyncs() {
    }

    /** Starts syncing the mirrors of store and environmentStore (either may be null), if there are any. */
    static void start(Path store, Path environmentStore, Consumer<String> problems) {
        if (DragonBackupConfig.load().mirrorArguments().isEmpty() || (store == null && environmentStore == null)) {
            return;
        }
        final String key = store + "|" + environmentStore;
        synchronized (RUNNING) {
            if (RUNNING.containsKey(key)) {
                RUNNING.put(key, Boolean.TRUE);
                return;
            }
            RUNNING.put(key, Boolean.FALSE);
        }
        Thread thread = new Thread(() -> {
            while (true) {
                runOnce(store, environmentStore, problems);
                synchronized (RUNNING) {
                    if (Boolean.TRUE.equals(RUNNING.get(key))) {
                        RUNNING.put(key, Boolean.FALSE);
                        continue;
                    }
                    RUNNING.remove(key);
                    return;
                }
            }
        }, "DragonBackup-Mirrors");
        thread.setDaemon(true);
        thread.start();
    }

    private static void runOnce(Path store, Path environmentStore, Consumer<String> problems) {
        Path result = null;
        try {
            DragonBackupConfig cfg = DragonBackupConfig.load();
            List<String> mirrors = cfg.mirrorArguments();
            if (mirrors.isEmpty()) {
                return;
            }
            List<String> command = new ArrayList<String>();
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            if (!windows && new File("/usr/bin/nice").canExecute()) {
                command.add("/usr/bin/nice");
                command.add("-n");
                command.add("10");
            }
            command.addAll(EmbeddedEngine.command(DragonBackupConfig.getModDirectory(), 1, cfg.engineMemoryMB));
            command.add("mod-mirror");
            if (store != null) {
                command.add("--store-path");
                command.add(store.toString());
            }
            if (environmentStore != null) {
                command.add("--environment-store-path");
                command.add(environmentStore.toString());
            }
            command.addAll(mirrors);
            command.add("--verify-every-hours");
            command.add(String.valueOf(Math.max(0, cfg.mirrorVerifyHours)));
            result = Files.createTempFile("dragonbackup-mirror", ".json");
            command.add("--notify-failure-path");
            command.add(result.toString());
            Process process = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(new File(windows ? "NUL" : "/dev/null"))).start();
            int exit = process.waitFor();
            JsonObject notify = read(result);
            if (exit != 0 || notify == null) {
                problems.accept("Mirrors not updated: the engine exited with code " + exit + " (see the store's log)");
                return;
            }
            for (String problem : BackupProcess.mirrorProblems(notify)) {
                problems.accept(problem);
            }
            Log.info("Mirrors synced: {}", notify.has("mirrors") ? notify.get("mirrors").toString() : "none");
        } catch (Exception e) {
            Log.warn("Mirror sync failed: {}", e.toString());
            problems.accept("Mirrors not updated: " + e.getMessage());
        } finally {
            if (result != null) {
                try {
                    Files.deleteIfExists(result);
                } catch (Exception ignored) {
                    // a temporary file
                }
            }
        }
    }

    private static JsonObject read(Path file) {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            JsonElement parsed = new JsonParser().parse(reader);
            return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }
}
