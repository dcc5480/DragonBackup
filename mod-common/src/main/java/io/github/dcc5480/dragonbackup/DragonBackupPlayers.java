package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Each player's own choices, in dragonbackup-players.json in Dragon Backup's folder (for every
 * world, since they are the player's preference): whether they see a progress bar above the
 * hotbar while a backup or restore runs. Players are keyed by UUID, or by name before
 * Minecraft 1.7, which had no UUIDs.
 */
final class DragonBackupPlayers {
    static final String FILE_NAME = "dragonbackup-players.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type TYPE = new TypeToken<LinkedHashMap<String, Choices>>() { }.getType();
    private static Map<String, Choices> cached;
    private static Path cachedPath;

    private DragonBackupPlayers() {
    }

    static final class Choices {
        /** The progress bar: true for backups and restores, false for neither, null for restores only. */
        Boolean progress;
        /** The player's name when they last chose (to read the file by hand). */
        String name;
    }

    private static String key(CommandSender player) {
        return player.uuid() != null ? player.uuid().toLowerCase(Locale.ROOT) : "name:" + player.name().toLowerCase(Locale.ROOT);
    }

    static Path file() {
        return DragonBackupConfig.getModDirectory().resolve(FILE_NAME);
    }

    /** The player's progress bar choice (see {@link Choices#progress}). */
    static synchronized Boolean progress(CommandSender player) {
        Choices choices = load().get(key(player));
        return choices != null ? choices.progress : null;
    }

    /** Whether a player sees the progress bar for this kind of operation. */
    static boolean showsProgress(CommandSender player, boolean restore) {
        Boolean choice = progress(player);
        return choice != null ? choice.booleanValue() : restore;
    }

    static synchronized void setProgress(CommandSender player, Boolean progress) throws IOException {
        Map<String, Choices> all = new LinkedHashMap<String, Choices>(load());
        Choices choices = all.get(key(player));
        if (choices == null) {
            choices = new Choices();
        }
        choices.progress = progress;
        choices.name = player.name();
        all.put(key(player), choices);
        Path path = file();
        Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling(FILE_NAME + ".tmp");
        try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            GSON.toJson(all, TYPE, writer);
        }
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        cached = all;
        cachedPath = path;
    }

    private static Map<String, Choices> load() {
        Path path = file();
        if (cached != null && path.equals(cachedPath)) {
            return cached;
        }
        Map<String, Choices> loaded = new LinkedHashMap<String, Choices>();
        if (Files.exists(path)) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                Map<String, Choices> parsed = GSON.fromJson(reader, TYPE);
                if (parsed != null) {
                    for (Map.Entry<String, Choices> e : parsed.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            loaded.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
                        }
                    }
                }
            } catch (Exception e) {
                Log.warn("Could not read {}: {}; players see the default progress bars", path, e.getMessage());
            }
        }
        cached = loaded;
        cachedPath = path;
        return loaded;
    }
}
