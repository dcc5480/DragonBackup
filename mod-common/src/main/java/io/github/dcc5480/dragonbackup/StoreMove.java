package io.github.dcc5480.dragonbackup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Map;

/**
 * Moves the backups when backupStore changes: when a world opens (the first thing after
 * the game starts that runs on a server), in the background; backups and restores wait for
 * it. On the same drive the folder is renamed. On another drive it is copied beside the new
 * place, checked (every file, by size), renamed into place, and the old folder queued for
 * deletion at the second backup start from then, as what a restore replaced is. Nothing is
 * merged: a new place that already holds files stops the move.
 *
 * Until a move succeeds, backups keep going to the old folder (store-location.json says
 * which), and every world opened says why; set backupStore back to stop trying.
 */
final class StoreMove {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static volatile Thread running;

    private StoreMove() {
    }

    static boolean isRunning() {
        Thread t = running;
        return t != null && t.isAlive();
    }

    /** When a world opens: records where the backups are, or starts moving them. */
    static synchronized void onServerStarted(ServerPlatform server, java.util.function.Consumer<String> notify) {
        if (isRunning()) {
            return;
        }
        DragonBackupConfig config = DragonBackupConfig.load();
        if (config.problem() != null) {
            return;  // its settings are not known, backupStore among them: the backups stay where they are
        }
        Path to = config.getConfiguredStoreDir().toAbsolutePath().normalize();
        Path from = StoreLocation.inUse();
        Path game = StoreLocation.gameDirectory();
        try {
            if (from != null && to.startsWith(game) && !from.startsWith(game) && !Files.isDirectory(from) && holdsAnything(to)) {
                // Recorded on another computer, or before the game folder was moved: the backups are here.
                Log.info("Using the backups in {}: {}, recorded before, is not there", to, from);
                StoreLocation.record(to);
                return;
            }
            if (from != null && !from.equals(to) && !from.startsWith(game) && !Files.isDirectory(from)) {
                // Its drive is not connected, say: nothing starts over in the new place meanwhile.
                Log.warn("Moving the backups from {} to {} waits: {} is missing", from, to, from);
                notify.accept(missingMessage(from, to));
                return;
            }
            if (from == null || from.equals(to) || !holdsAnything(from)) {
                if (StoreLocation.unavailable(to, game, from) != null) {
                    return;  // missing: backups and commands say why, and it is not created again
                }
                StoreLocation.record(to);
                StoreLocation.claim(to);  // one outside the game folder exists from now on
                return;
            }
        } catch (IOException e) {
            Log.warn("Could not record where the backups are: {}", e.getMessage());
            return;
        }
        Path parent = to.getParent();
        if (!to.startsWith(game) && parent != null && !Files.isDirectory(parent)) {
            Log.warn("Moving the backups from {} to {} waits: {} does not exist", from, to, parent);
            notify.accept(failureMessage(from, to, parent + " does not exist: create it, or connect its drive"));
            return;
        }
        if (BackupProcess.restorePending(server)) {
            Log.info("Moving the backups to {} waits for the restore in progress", to);
            return;
        }
        final Path source = from;
        Thread t = new Thread(() -> {
            try {
                boolean copied = move(source, to);
                Log.info("Moved the backups from {} to {}{}", source, to, copied ? " (copied; the old folder is queued for deletion)" : "");
                notify.accept("Moved the backups from " + source + " to " + to + "."
                    + (copied ? " The old folder is kept until the second backup from now; move it elsewhere to keep it." : ""));
            } catch (Exception e) {
                Log.error("Moving the backups from {} to {} failed", source, to, e);
                notify.accept(failureMessage(source, to, e.getMessage()));
            }
        }, "DragonBackup-StoreMove");
        t.setDaemon(true);
        running = t;
        t.start();
    }

    static String missingMessage(Path from, Path to) {
        return "Backups are in " + from + ", which is missing: if it is on a drive, connect it, and they move to " + to
            + " when a world opens next. Backups and restores wait until then. To start over in " + to + " without them, delete "
            + DragonBackupConfig.getModDirectory().resolve(StoreLocation.FILE) + ".";
    }

    static String failureMessage(Path from, Path to, String reason) {
        return "Backups are still in " + from + ": moving them to " + to + " failed (" + reason + "). New backups go there too "
            + "until a move succeeds, which is tried again each time a world opens; to stop, set backupStore back.";
    }

    /** Moves the backups; true if they were copied (another drive) and the old folder queued for deletion. */
    static boolean move(Path from, Path to) throws IOException {
        if (to.startsWith(from) || from.startsWith(to)) {
            throw new IOException("one folder is inside the other");
        }
        if (holdsAnything(to)) {
            throw new IOException(to + " already holds files; Dragon Backup does not merge backups, so empty it or choose "
                + "another folder");
        }
        if (Files.isDirectory(to)) {
            BackupProcess.deleteRecursively(to);  // empty, or only this game folder's record
        }
        Files.createDirectories(to.toAbsolutePath().getParent());
        boolean copied;
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
            copied = false;
        } catch (IOException renameFailed) {
            // Another drive: copy, check, then put in place.
            Path partial = to.resolveSibling(to.getFileName() + ".dragonbackup-moving");
            BackupProcess.deleteRecursively(partial);
            try {
                TreeCopy.copyAll(from, partial);
                long[] a = sizes(from);
                long[] b = sizes(partial);
                if (a[0] != b[0] || a[1] != b[1]) {
                    throw new IOException("the copy differs from the original (" + b[0] + " files, " + b[1] + " bytes against "
                        + a[0] + " files, " + a[1] + " bytes)");
                }
                Files.move(partial, to, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                try {
                    BackupProcess.deleteRecursively(partial);
                } catch (IOException suppressed) {
                    e.addSuppressed(suppressed);
                }
                throw e;
            }
            copied = true;
        }
        StoreLocation.record(to);  // first: they are there now, whatever fails after
        StoreLocation.claim(to);
        try {
            rewriteQueue(to.resolve("orphaned-data.json"), from, to, copied ? from : null);
        } catch (IOException | RuntimeException e) {
            Log.warn("The list of folders to delete was not brought up to date after the move{}: {}",
                copied ? " (delete " + from + " yourself)" : "", e.getMessage());
        }
        return copied;
    }

    /** Whether a folder holds anything but this game folder's record. */
    static boolean holdsAnything(Path dir) {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path p : entries) {
                if (!p.getFileName().toString().equals(StoreLocation.GAME_FOLDER_FILE)) {
                    return true;
                }
            }
        } catch (IOException e) {
            return true;
        }
        return false;
    }

    /** Files and bytes in a folder. */
    static long[] sizes(Path root) throws IOException {
        final long[] out = {0, 0};
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                out[0]++;
                out[1] += attrs.size();
                return FileVisitResult.CONTINUE;
            }
        });
        return out;
    }

    /**
     * The deletion queue names folders by full path: those inside the moved folder are named
     * at their new place, and the old folder (after a copy) is added, to go at the second
     * backup start from now.
     */
    static void rewriteQueue(Path queue, Path from, Path to, Path oldFolder) throws IOException {
        JsonObject manifest;
        if (Files.isRegularFile(queue)) {
            manifest = new JsonParser().parse(new String(Files.readAllBytes(queue), StandardCharsets.UTF_8)).getAsJsonObject();
        } else {
            manifest = new JsonObject();
        }
        JsonArray entries = manifest.has("entries") && manifest.get("entries").isJsonArray() ? manifest.getAsJsonArray("entries")
            : new JsonArray();
        for (JsonElement e : entries) {
            if (e.isJsonObject()) {
                for (Map.Entry<String, JsonElement> field : e.getAsJsonObject().entrySet()) {
                    JsonElement v = field.getValue();
                    if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
                        String moved = movedPath(v.getAsString(), from, to);
                        if (moved != null) {
                            field.setValue(new JsonPrimitive(moved));
                        }
                    }
                }
            }
        }
        if (oldFolder == null && !Files.isRegularFile(queue)) {
            return;
        }
        if (oldFolder != null) {
            JsonObject entry = new JsonObject();
            entry.addProperty("category", "moved-store");
            entry.addProperty("path", oldFolder.toString());
            entry.addProperty("status", "orphaned");
            entry.addProperty("reason", "The backups were moved to " + to);
            entry.addProperty("updated_at", Instant.now().toString());
            entries.add(entry);
        }
        manifest.add("entries", entries);
        BackupProcess.writeDurably(queue, GSON.toJson(manifest));
    }

    /** path at its new place if it was inside from, else null. */
    static String movedPath(String path, Path from, Path to) {
        try {
            Path p = java.nio.file.Paths.get(path).toAbsolutePath().normalize();
            return p.startsWith(from) ? to.resolve(from.relativize(p)).toString() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
