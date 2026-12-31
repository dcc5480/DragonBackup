package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * The errors and warnings backups and restores had, kept for operators who were not online to
 * see them in chat: /dragonbackup problems lists each world's last {@link #KEPT}, and operators
 * who join are told how many still matter (see {@link #matters}). In dragonbackup-problems.json
 * in Dragon Backup's folder, by world.
 */
final class RecentProblems {
    static final String FILE_NAME = "dragonbackup-problems.json";
    /** The most kept for each world; the oldest go first. */
    static final int KEPT = 50;
    static final String BACKUP = "backup";
    static final String CHUNK_BACKUP = "chunk backup";
    static final String ENVIRONMENT_BACKUP = "game folder backup";
    static final String RESTORE = "restore";
    /** Ticks between looks at who is online, and from someone joining to the notice (after the join messages). */
    private static final int LOOK_EVERY = 20;
    private static final int NOTICE_AFTER = 60;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type TYPE = new TypeToken<LinkedHashMap<String, ArrayList<Problem>>>() { }.getType();
    private static Map<String, ArrayList<Problem>> cached;
    private static Path cachedPath;
    private static long lastRun;
    private static long lastId;

    private static Object watchedServer;
    private static long ticks;
    /** Players online: the tick they were first seen, or -1 once they have been told (or had nothing to be told). */
    private static final Map<String, Long> online = new HashMap<String, Long>();

    private RecentProblems() {
    }

    /** One error or warning. */
    static final class Problem {
        long id;
        /** The backup or restore it comes from; later ones have higher numbers (see {@link #finished}). */
        long run;
        long timeMs;
        /** What was running: BACKUP, RESTORE, ... */
        String kind;
        boolean error;
        /** The engine reports it only the first time (a new link, say), so a later backup without it means nothing. */
        boolean once;
        /** From the latest backup or restore of its kind. */
        boolean latest = true;
        String text;
        /** How many times in a row it happened. */
        int times = 1;
        /** The players who saw it, in chat or in the list. */
        Set<String> seenBy = new LinkedHashSet<String>();
    }

    /** A number for a backup or restore that starts, higher than those before it. */
    static synchronized long nextRun() {
        lastRun = Math.max(lastRun + 1, System.currentTimeMillis());
        return lastRun;
    }

    /** Keeps a problem; returns its id for {@link #seen}. The same problem again replaces the one before. */
    static synchronized long add(ServerPlatform server, String kind, long run, boolean error, boolean once, String text) {
        List<Problem> all = of(server, true);
        Problem p = new Problem();
        lastId = Math.max(lastId + 1, System.currentTimeMillis());
        p.id = lastId;
        p.run = run;
        p.timeMs = System.currentTimeMillis();
        p.kind = kind;
        p.error = error;
        p.once = once;
        p.text = text;
        for (int i = all.size() - 1; i >= 0; i--) {
            Problem old = all.get(i);
            if (old.error == error && old.run != run && kind.equals(old.kind) && text.equals(old.text)) {
                p.times = old.times + 1;
                p.seenBy.addAll(old.seenBy);
                all.remove(i);
                break;
            }
        }
        all.add(p);
        while (all.size() > KEPT) {
            all.remove(0);
        }
        save();
        return p.id;
    }

    /** These players saw a problem in chat. */
    static synchronized void seen(ServerPlatform server, long id, Collection<CommandSender> players) {
        boolean changed = false;
        for (Problem p : of(server, false)) {
            if (p.id == id) {
                for (CommandSender player : players) {
                    changed |= p.seenBy.add(DragonBackupPlayers.key(player));
                }
            }
        }
        if (changed) {
            save();
        }
    }

    /** A backup or restore ended (well or not, but not cancelled): the problems of earlier ones of its kind are over. */
    static synchronized void finished(ServerPlatform server, String kind, long run) {
        boolean changed = false;
        for (Problem p : of(server, false)) {
            if (p.latest && p.run < run && kind.equals(p.kind)) {
                p.latest = false;
                changed = true;
            }
        }
        if (changed) {
            save();
        }
    }

    /**
     * Whether an operator who joins is told of a problem: an error of the latest backup of the
     * world each time, until one goes well; anything else of the latest backup or restore until
     * they have seen it; a warning the engine gives only once until anyone has.
     */
    static boolean matters(Problem p, String player) {
        if (p.latest) {
            return p.error && BACKUP.equals(p.kind) || !p.seenBy.contains(player);
        }
        return p.once && p.seenBy.isEmpty();
    }

    /** What an operator is told when they join ("The latest backup had 1 error: ..."), or null for nothing. */
    static synchronized String notice(ServerPlatform server, CommandSender player) {
        int errors = 0;
        int warnings = 0;
        Set<String> kinds = new LinkedHashSet<String>();
        String key = DragonBackupPlayers.key(player);
        for (Problem p : of(server, false)) {
            if (matters(p, key)) {
                errors += p.error ? 1 : 0;
                warnings += p.error ? 0 : 1;
                kinds.add(p.kind);
            }
        }
        if (errors + warnings == 0) {
            return null;
        }
        String what = kinds.size() == 1 ? "The latest " + kinds.iterator().next() : "The latest backups and restores";
        return (errors > 0 ? "§c" : "§e") + "[DragonBackup] " + what + " had " + count(errors, warnings) + ": see /dragonbackup problems";
    }

    private static String count(int errors, int warnings) {
        String e = errors + (errors == 1 ? " error" : " errors");
        String w = warnings + (warnings == 1 ? " warning" : " warnings");
        return errors == 0 ? w : warnings == 0 ? e : e + " and " + w;
    }

    /** The kept problems as chat lines, newest first (those over in gray); the reader has then seen them. */
    static synchronized List<String> lines(ServerPlatform server, CommandSender reader) {
        List<String> lines = new ArrayList<String>();
        List<Problem> all = of(server, false);
        SimpleDateFormat time = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT);
        time.setTimeZone(TimeZone.getTimeZone("UTC"));
        boolean changed = false;
        for (int i = all.size() - 1; i >= 0; i--) {
            Problem p = all.get(i);
            boolean over = !p.latest && !(p.once && p.seenBy.isEmpty());
            lines.add((over ? "§7" : p.error ? "§c" : "§e") + time.format(new Date(p.timeMs)) + " " + p.kind
                + (p.error ? " error: " : " warning: ") + p.text + (p.times > 1 ? " (" + p.times + " times)" : ""));
            if (reader.isPlayer()) {
                changed |= p.seenBy.add(DragonBackupPlayers.key(reader));
            }
        }
        if (changed) {
            save();
        }
        return lines;
    }

    /** Server thread, every tick: tells operators who joined a moment ago what they missed. */
    static void onServerTick(ServerPlatform server) {
        if (watchedServer != server) {
            watchedServer = server;
            online.clear();
        }
        if (++ticks % LOOK_EVERY != 0) {
            return;
        }
        Set<String> now = new LinkedHashSet<String>();
        for (CommandSender player : server.onlinePlayers()) {
            String key = DragonBackupPlayers.key(player);
            now.add(key);
            Long since = online.get(key);
            if (since == null) {
                online.put(key, Long.valueOf(ticks));
            } else if (since.longValue() >= 0 && ticks - since.longValue() >= NOTICE_AFTER) {
                online.put(key, Long.valueOf(-1L));
                if (DragonBackupPermissions.level(server, player) >= DragonBackupPermissions.INFO) {
                    String notice = notice(server, player);
                    if (notice != null) {
                        player.sendMessage(notice);
                    }
                }
            }
        }
        online.keySet().retainAll(now);
    }

    private static List<Problem> of(ServerPlatform server, boolean create) {
        Map<String, ArrayList<Problem>> all = load();
        String world = String.valueOf(BackupProcess.getCurrentWorldKey(server));
        ArrayList<Problem> list = all.get(world);
        if (list == null) {
            list = new ArrayList<Problem>();
            if (create) {
                all.put(world, list);
            }
        }
        return list;
    }

    private static Path file() {
        return DragonBackupConfig.getModDirectory().resolve(FILE_NAME);
    }

    private static Map<String, ArrayList<Problem>> load() {
        Path path = file();
        if (cached != null && path.equals(cachedPath)) {
            return cached;
        }
        Map<String, ArrayList<Problem>> loaded = new LinkedHashMap<String, ArrayList<Problem>>();
        if (Files.exists(path)) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                Map<String, ArrayList<Problem>> parsed = GSON.fromJson(reader, TYPE);
                if (parsed != null) {
                    for (Map.Entry<String, ArrayList<Problem>> e : parsed.entrySet()) {
                        ArrayList<Problem> list = new ArrayList<Problem>();
                        for (Problem p : e.getValue() != null ? e.getValue() : new ArrayList<Problem>()) {
                            if (p != null && p.kind != null && p.text != null) {
                                p.seenBy = p.seenBy != null ? p.seenBy : new LinkedHashSet<String>();
                                list.add(p);
                            }
                        }
                        loaded.put(e.getKey(), list);
                    }
                }
            } catch (Exception e) {
                Log.warn("Could not read {}: {}; the list of problems starts again", path, e.getMessage());
            }
        }
        cached = loaded;
        cachedPath = path;
        return loaded;
    }

    private static void save() {
        try {
            BackupProcess.writeDurably(file(), GSON.toJson(cached, TYPE));
        } catch (IOException e) {
            Log.warn("Could not save {}: {}", file(), e.getMessage());
        }
    }
}
