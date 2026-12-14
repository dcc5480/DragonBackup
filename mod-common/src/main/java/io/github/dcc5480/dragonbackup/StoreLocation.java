package io.github.dcc5480.dragonbackup;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * Where the backups are. backupStore says where they should be; store-location.json, in
 * Dragon Backup's config folder, records where they are now, so a changed backupStore is
 * noticed and the backups moved (StoreMove). Until a move succeeds, backups keep going to
 * the recorded folder.
 *
 * An absolute backupStore outside the game folder gets a folder per game folder ("pack"),
 * named after it, so game folders sharing one never share a store (worlds of the same name
 * would). Each such folder records its game folder (GAME_FOLDER_FILE); a folder whose game
 * folder still exists elsewhere belongs to that one, and the next name, "name (2)", is used.
 * One whose game folder is gone is taken over: a reinstalled pack finds its backups.
 */
final class StoreLocation {
    static final String FILE = "store-location.json";
    static final String GAME_FOLDER_FILE = "dragonbackup-game-folder.txt";

    private static Path cachedConfigured;
    private static String cachedFor;
    private static Path cachedInUse;
    private static boolean inUseRead;

    private StoreLocation() {
    }

    /** The game (or server) folder: the working directory, or its parent for a launcher's bin/. */
    static Path gameDirectory() {
        Path cwd = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        if (cwd.getFileName() != null && cwd.getFileName().toString().equals("bin") && cwd.getParent() != null) {
            return cwd.getParent();
        }
        return cwd;
    }

    /** Where backupStore says the backups go (resolved; see the class comment). */
    static synchronized Path configured(String backupStore) {
        Path game = gameDirectory();
        String key = backupStore + "\n" + game;
        if (key.equals(cachedFor) && cachedConfigured != null) {
            return cachedConfigured;
        }
        Path store = Paths.get(backupStore);
        Path resolved;
        if (!store.isAbsolute()) {
            Path cwd = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
            // The default sits in the game folder, also when the game runs from bin/.
            resolved = (backupStore.equals("./dragon_backups") ? game : cwd).resolve(store).normalize();
        } else {
            resolved = store.normalize();
            if (!resolved.startsWith(game)) {
                resolved = packFolder(resolved, game);
            }
        }
        cachedFor = key;
        cachedConfigured = resolved;
        return resolved;
    }

    /**
     * Where a mirrorFolders entry keeps this game's mirrors: as backupStore is placed, in the
     * game folder if relative, elsewhere in a folder per game (packFolder).
     */
    static Path mirror(String folder) {
        Path game = gameDirectory();
        Path p = Paths.get(folder);
        Path resolved = (p.isAbsolute() ? p : game.resolve(p)).normalize();
        return resolved.startsWith(game) ? resolved : packFolder(resolved, game);
    }

    /** The folder for this game folder in a shared backupStore. */
    static Path packFolder(Path shared, Path game) {
        String base = packName(game);
        for (int n = 1; ; n++) {
            Path candidate = shared.resolve(n == 1 ? base : base + " (" + n + ")");
            Path owner = owner(candidate);
            if (owner == null || owner.equals(game) || !Files.isDirectory(owner)) {
                return candidate;
            }
        }
    }

    /**
     * A game folder's name for its backups: the folder's own name, or for a MultiMC or Prism
     * instance (whose game folder is always .minecraft) the instance's; no leading dot.
     */
    static String packName(Path game) {
        Path nameOf = game;
        String name = game.getFileName() != null ? game.getFileName().toString() : "";
        String lower = name.toLowerCase(Locale.ROOT);
        Path parent = game.getParent();
        if ((lower.equals(".minecraft") || lower.equals("minecraft")) && parent != null && parent.getFileName() != null
                && (Files.exists(parent.resolve("instance.cfg")) || Files.exists(parent.resolve("mmc-pack.json")))) {
            nameOf = parent;
        }
        String chosen = nameOf.getFileName() != null ? nameOf.getFileName().toString() : "";
        while (chosen.startsWith(".")) {
            chosen = chosen.substring(1);
        }
        chosen = chosen.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return chosen.isEmpty() ? "minecraft" : chosen;
    }

    /** The game folder a pack folder records, or null. */
    static Path owner(Path packFolder) {
        Path file = packFolder.resolve(GAME_FOLDER_FILE);
        try {
            if (Files.isRegularFile(file)) {
                String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
                return text.isEmpty() ? null : Paths.get(text).toAbsolutePath().normalize();
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return null;
    }

    /** Records this game folder in a pack folder (only for one outside the game folder). */
    static void claim(Path store) throws IOException {
        Path game = gameDirectory();
        if (store.startsWith(game) || game.equals(owner(store))) {
            return;
        }
        Files.createDirectories(store);
        Files.write(store.resolve(GAME_FOLDER_FILE), (game.toString() + "\n").getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Records this game folder in its folder in a mirror folder outside the game folder, as
     * claim does for backupStore's, so another game folder of the same name gets "name (2)"
     * (packFolder). Only once a sync has made it: a folder on a drive that is not connected is
     * never created here.
     */
    static void claimMirror(Path folder) {
        if (!Files.isDirectory(folder)) {
            return;
        }
        try {
            claim(folder);
        } catch (IOException e) {
            Log.warn("Could not record the game folder in {}: {}", folder, e.getMessage());
        }
    }

    private static Path recordFile() {
        return DragonBackupConfig.getModDirectory().resolve(FILE);
    }

    /** Where the backups are now, or null if nothing is recorded yet. */
    static synchronized Path inUse() {
        if (inUseRead) {
            return cachedInUse;
        }
        inUseRead = true;
        cachedInUse = readRecord();
        return cachedInUse;
    }

    private static Path readRecord() {
        Path file = recordFile();
        try {
            if (Files.isRegularFile(file)) {
                JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
                if (o.has("in_use")) {
                    return Paths.get(o.get("in_use").getAsString()).toAbsolutePath().normalize();
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.warn("Could not read {}: {}", file, e.getMessage());
        }
        return null;
    }

    static synchronized void record(Path store) throws IOException {
        Path file = recordFile();
        Files.createDirectories(file.getParent());
        JsonObject o = new JsonObject();
        o.addProperty("in_use", store.toAbsolutePath().normalize().toString());
        Path tmp = file.resolveSibling(FILE + ".tmp");
        Files.write(tmp, (o.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        cachedInUse = store.toAbsolutePath().normalize();
        inUseRead = true;
    }

    /**
     * Why the backups' folder cannot be used now, or null. A folder outside the game folder
     * that is missing is never created again in its place: on a drive that is not connected
     * (or a mount point without its drive) backups would start over, apart from the old ones.
     * Backups, restores and the commands that read backups refuse until it is back.
     */
    static String unavailable() {
        Path store;
        try {
            store = DragonBackupConfig.load().getBackupStoreDir().toPath().toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
        return unavailable(store, gameDirectory(), inUse());
    }

    static String unavailable(Path store, Path game, Path recorded) {
        if (store.startsWith(game) || Files.isDirectory(store)) {
            return null;
        }
        Path parent = store.getParent();
        if (parent != null && !Files.isDirectory(parent)) {
            return "The folder for backups, " + parent + ", does not exist: if it is on a drive, connect it. Backups and restores "
                + "wait until it is there (create it to use it for the first time).";
        }
        if (store.equals(recorded)) {
            return "The backups' folder, " + store + ", is missing: if it is on a drive, connect it. Backups and restores wait "
                + "until it is back; if it was deleted on purpose, create an empty folder there to start again.";
        }
        return null;
    }

    /** Forgets cached resolutions (tests, and after a move). */
    static synchronized void reset() {
        cachedFor = null;
        cachedConfigured = null;
        cachedInUse = null;
        inUseRead = false;
    }
}
