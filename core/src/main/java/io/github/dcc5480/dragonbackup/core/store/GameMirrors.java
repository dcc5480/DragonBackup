package io.github.dcc5480.dragonbackup.core.store;

import io.github.dcc5480.dragonbackup.core.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The mirrors a game's Dragon Backup settings keep of a store (mirrorFolders), found from the
 * store's place alone, so that a command-line edit brings them up to date as the next backup
 * would. The mods keep the backups of a game folder in backupStore (dragon_backups/ in it by
 * default; elsewhere, a folder per game folder that names it in GAME_FOLDER_FILE) and their
 * settings in config/dragonbackup/ (plugins/DragonBackup/ on Bukkit), with
 * store-location.json saying which folder the backups are in now. A store's game folder is
 * the one its backup folder names, or one a few folders up whose settings say they keep their
 * backups in that folder. Each mirrorFolders entry is placed as the mods place it
 * (mod-common StoreLocation.mirror, kept the same): in the game folder if relative, else in
 * a folder per game folder named as packName names it; the store's mirror is in it where the
 * store is in its backup folder (world/, _environments/name/).
 */
public final class GameMirrors {
    /** mod-common StoreLocation.GAME_FOLDER_FILE. */
    static final String GAME_FOLDER_FILE = "dragonbackup-game-folder.txt";
    private static final String[] CONFIG_DIRS = {"config/dragonbackup", "plugins/DragonBackup"};
    private static final String CONFIG_FILE = "dragonbackup.json";
    private static final String LOCATION_FILE = "store-location.json";
    private static final String DEFAULT_STORE = "./dragon_backups";
    /** How far above a store's backup folder its game folder may be (a relative backupStore of a few folders). */
    private static final int LEVELS_UP = 4;

    /** What was found: the settings file, and the store's mirror in each mirrorFolders entry. */
    public static final class Found {
        public final Path settings;
        public final List<Path> mirrors = new ArrayList<>();

        Found(Path settings) {
            this.settings = settings;
        }
    }

    private GameMirrors() {
    }

    /** The game settings that keep this store and the mirrors they list for it, or null if none are found. */
    public static Found find(Path store) {
        Path root = real(store.toAbsolutePath().normalize());
        Path backups = root.getParent();
        if (backups == null) {
            return null;
        }
        if (backups.getFileName() != null && backups.getFileName().toString().equals("_environments") && backups.getParent() != null) {
            backups = backups.getParent();
        }
        List<Path> games = new ArrayList<>();
        Path owner = owner(backups);
        if (owner != null) {
            games.add(owner);
        }
        Path up = backups.getParent();
        for (int i = 0; i < LEVELS_UP && up != null; i++, up = up.getParent()) {
            games.add(up);
        }
        for (Path game : games) {
            for (String dir : CONFIG_DIRS) {
                Path config = game.resolve(dir);
                Path settings = config.resolve(CONFIG_FILE);
                if (!Files.isRegularFile(settings)) {
                    continue;
                }
                try {
                    Map<String, Object> values = Json.parseObject(Files.readAllBytes(settings));
                    if (!keepsBackupsIn(game, config, values, backups)) {
                        continue;
                    }
                    Found found = new Found(settings);
                    Object folders = values.get("mirrorFolders");
                    if (folders instanceof List) {
                        Path rel = backups.relativize(root);
                        for (Object f : (List<?>) folders) {
                            if (f instanceof String && !((String) f).trim().isEmpty()) {
                                Path mirror = mirrorFolder(((String) f).trim(), game).resolve(rel).normalize();
                                if (!found.mirrors.contains(mirror)) {
                                    found.mirrors.add(mirror);
                                }
                            }
                        }
                    }
                    return found;
                } catch (IOException | RuntimeException e) {
                    // unreadable settings: not this game's, as far as can be told
                }
            }
        }
        return null;
    }

    /**
     * Whether the settings in config (of the game folder game) keep their backups in backups:
     * as store-location.json records, or, without it, as backupStore says.
     */
    private static boolean keepsBackupsIn(Path game, Path config, Map<String, Object> values, Path backups) throws IOException {
        Path location = config.resolve(LOCATION_FILE);
        if (Files.isRegularFile(location)) {
            Object inUse = Json.parseObject(Files.readAllBytes(location)).get("in_use");
            return inUse instanceof String && real(Paths.get((String) inUse).toAbsolutePath().normalize()).equals(backups);
        }
        Object configured = values.get("backupStore");
        String backupStore = configured instanceof String ? (String) configured : DEFAULT_STORE;
        Path p = Paths.get(backupStore);
        Path resolved = p.isAbsolute() ? p.normalize() : game.resolve(p).normalize();
        if (p.isAbsolute() && !resolved.startsWith(game)) {
            resolved = packFolder(resolved, game);
        }
        return real(resolved).equals(backups);
    }

    /** Where a mirrorFolders entry keeps this game's mirrors (mod-common StoreLocation.mirror; StoreMoveTest checks they agree). */
    public static Path mirrorFolder(String folder, Path game) {
        Path p = Paths.get(folder);
        Path resolved = (p.isAbsolute() ? p : game.resolve(p)).normalize();
        return resolved.startsWith(game) ? resolved : packFolder(resolved, game);
    }

    /** The folder for this game folder in a shared folder (mod-common StoreLocation.packFolder). */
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

    /** A game folder's name for its backups (mod-common StoreLocation.packName). */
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

    /** The game folder a folder of backups records (GAME_FOLDER_FILE), or null. */
    static Path owner(Path folder) {
        Path file = folder.resolve(GAME_FOLDER_FILE);
        try {
            if (Files.isRegularFile(file)) {
                String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
                return text.isEmpty() ? null : real(Paths.get(text).toAbsolutePath().normalize());
            }
        } catch (IOException | RuntimeException ignored) {
            // unreadable: no owner
        }
        return null;
    }

    /** The path with links resolved where it exists (/var and /private/var on macOS name one folder). */
    private static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p;
        }
    }
}
