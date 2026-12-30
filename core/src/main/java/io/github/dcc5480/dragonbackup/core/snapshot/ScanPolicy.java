package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.store.BackupStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Which paths a backup skips, using gitignore semantics (as the pathspec library's
 * "gitignore" matcher, whose test vectors CoreFormatsTest checks): the last matching pattern wins and "!" negates. Built from
 * default patterns, rule files, extra patterns and excluded paths (the store itself, world
 * folders inside an environment, ...).
 */
public final class ScanPolicy {
    /** A folder's own rules (a world's, or a game folder's), backed up with it. */
    public static final String FOLDER_RULES = "dragonbackup/rules/backup.txt";
    public static final List<String> DEFAULT_SHARED_PATTERNS = Collections.unmodifiableList(Arrays.asList(
            "dragon_backups/", ".temp-copies/", "_environments/",
            "[Bb]ackup/", "[Bb]ackups/",
            // Saved logins: folders and files whose name warns against sending them (such as
            // an account-switcher mod's), and the official launcher's account files.
            "*DO_NOT_SEND*", "*DO_NOT_SHARE*", "*do_not_send*", "*do_not_share*"));
    // (A folder's own dragonbackup/ folder, with its rules and levels, is backed up: the
    // rules travel with the world. Restores keep the current one; see Preserve.)

    /**
     * What goes to the private section by default ("?"): files that name players, hold their
     * addresses or describe the computer, and that a world or game folder works without.
     * They come first, so the rules after them (other backups, the stores and their own
     * logs) still leave paths out. Logs anywhere (a mod's own, the JVM's hs_err_pid*.log).
     */
    public static final List<String> DEFAULT_SHARED_PRIVATE_PATTERNS = Collections.unmodifiableList(Arrays.asList(
            "?*.log", "?*.log.gz"));
    public static final List<String> DEFAULT_WORLD_PATTERNS;
    public static final List<String> DEFAULT_ENVIRONMENT_PATTERNS;

    static {
        // Each player's inventory, position, advancements and statistics, by UUID (players/
        // by name before 1.7.6). A singleplayer world keeps its player in level.dat.
        // Then distant terrain drawn from the world's own chunks (Distant Horizons, one SQLite
        // database per dimension, whatever its folder; Voxy, whose database is also locked while
        // the game runs): large, mostly stored again at each backup, and made again from the chunks.
        List<String> world = new ArrayList<>(DEFAULT_SHARED_PRIVATE_PATTERNS);
        world.addAll(Arrays.asList("?/playerdata/", "?/players/", "?/advancements/", "?/stats/",
                "DistantHorizons.sqlite*", "/voxy/", "/voxyserver/"));
        world.addAll(DEFAULT_SHARED_PATTERNS);
        DEFAULT_WORLD_PATTERNS = Collections.unmodifiableList(world);
        // Logs and crash reports (names, IP addresses, chat, the computer's paths); the names
        // and UUIDs of players who joined, ops, the whitelist and bans (with IP addresses);
        // the client's server list, command history, screenshots and debug reports; a launcher's
        // record of the instance (ATLauncher's and the FTB App's instance.json, the CurseForge
        // app's minecraftinstance.json and .curseclient: an account's name, folders by full path,
        // the instance's ID) and the folders
        // links may lead to (allowed_symlinks.txt, which Prism writes too); map
        // mods' waypoints and maps of servers (in folders named by address; VoxelMap's
        // explored map, all of it, as its cache folder mixes servers and worlds); two plugins'
        // player data (Essentials: addresses; AuthMe: password hashes); and Dragon Backup's own
        // settings, which can name folders by full path (a store elsewhere, where the backups
        // are now) and which restores keep as they are anyway.
        List<String> env = new ArrayList<>(DEFAULT_SHARED_PRIVATE_PATTERNS);
        env.addAll(Arrays.asList("?logs/", "?crash-reports/", "?/debug/",
                "?/usercache.json", "?/usernamecache.json", "?/ops.json", "?/whitelist.json",
                "?/banned-players.json", "?/banned-ips.json", "?/ops.txt", "?/white-list.txt",
                "?/banned-players.txt", "?/banned-ips.txt",
                "?/servers.dat", "?/servers.dat_old", "?/command_history.txt", "?/screenshots/",
                "?/instance.json", "?/instance.json.bak", "?/minecraftinstance.json", "?/.curseclient",
                "?/allowed_symlinks.txt",
                "?/journeymap/data/mp/", "?/XaeroWaypoints/Multiplayer_*", "?/XaeroWorldMap/Multiplayer_*",
                "?/xaero/minimap/Multiplayer_*", "?/xaero/world-map/Multiplayer_*",
                "?/mods/VoxelMods/voxelMap/cache/", "?/voxelmap/cache/",
                "?/plugins/Essentials/userdata/", "?/plugins/AuthMe/", "?/config/dragonbackup/", "?/plugins/DragonBackup/"));
        env.addAll(DEFAULT_SHARED_PATTERNS);
        // World folders at the top of the environment only: a mod's own "world" folder (for
        // example config/<mod>/world/) is part of the environment. These names are only the
        // defaults: the world folders the game or server reports are left out of environment
        // backups (and kept through environment restores) whatever they are called, such as a
        // custom level-name, Bukkit's <level>_nether and plugin worlds or modded dimension
        // folders. The mods pass them as exclude paths (environment_preserve_exclude_relpaths).
        // Then a launcher's download cache at the top (copies of the pack's mods and of the
        // game, which a restore never needs), CoreTweaks' class caches (rebuilt at start),
        // the engine the mods and the plugin unpack from their jar (cli/, unpacked again) and
        // a world map mod's rendered map (cache*/ beside each dimension's map data, drawn
        // again from the world's region files in singleplayer and from the mod's own region
        // zips, which are kept, for servers: much of a game folder's backups otherwise);
        // other folders named cache are backed up, as some hold what cannot be rebuilt, such
        // as map mods' explored maps. Next the pictures web map plugins draw of the worlds (their
        // settings and markers are kept; BlueMap's folder with its record of what is drawn, or it
        // would not draw the rest again), the distant terrain mods keep of servers (each in a folder of its own,
        // apart from what they keep in worlds: up to gigabytes, rewritten as play goes on there, and received
        // again from the server) and the mods Fabric Loader unpacks and remaps at start.
        // Then the official launcher's files (its accounts and tokens; old launchers kept
        // access tokens in launcher_profiles.json; the rest is the launcher's own state,
        // which it recreates; launcher/ is the program itself, which updates itself; webcache*/ is
        // its browser's, with cookies, as feather/cef_cache/ is the Feather client's; clientId*.txt
        // numbers the installation) and the game's sounds and languages by hash (assets/objects/, which it
        // downloads again; thousands of files), and saved logins of account mods (ReAuth's .ReAuth.cfg, OAuth's
        // config/oauth.cfg). Last, where the mods prepare a world restore beside a server's
        // world when the backups are on another drive (a copy of the world while it lasts).
        env.addAll(Arrays.asList("/saves/", "/world/", "/world_nether/", "/world_the_end/", "/cache/", "/coretweaks/cache/",
                "/config/dragonbackup/cli/", "/plugins/DragonBackup/cli/",
                "/xaero/world-map/*/*/cache*/", "/xaero/world-map/*/*/caves/*/cache*/",
                "/dynmap/web/tiles/", "/plugins/dynmap/web/tiles/", "/bluemap/web/maps/",
                "/squaremap/web/tiles/", "/plugins/squaremap/web/tiles/",
                "/config/pl3xmap/web/tiles/", "/plugins/Pl3xMap/web/tiles/",
                "/Distant_Horizons_server_data/", "/.voxy/", "/.bobby/",
                "/.fabric/processedMods/", "/.fabric/remappedJars/", "/.mixin.out/", "/launcher_*",
                "/launcher/", "/webcache/", "/webcache2/", "/clientId.txt", "/clientId_v2.txt",
                "/treatment_tags.json", "/assets/objects/",
                "/feather/cef_cache/", "/feather/cache/",
                ".ReAuth.cfg", "/config/oauth.cfg", "/.dragonbackup-restore-sessions/"));
        DEFAULT_ENVIRONMENT_PATTERNS = Collections.unmodifiableList(env);
    }

    /**
     * Whether a name says not to send or share it (saved logins, as the defaults leave out):
     * no scan, copy, size count or restore looks inside such a folder that it does not back up
     * or restore, whatever the rules after.
     */
    public static boolean warnsAgainstSharing(Path path) {
        Path name = path.getFileName();
        String n = name == null ? "" : name.toString().toLowerCase(java.util.Locale.ROOT);
        return n.contains("do_not_send") || n.contains("do_not_share");
    }

    public final List<String> basePatterns;
    public final List<String> patterns;
    public final List<Path> policyFiles;
    public final List<Path> excludePaths;

    public ScanPolicy(List<String> basePatterns, List<String> patterns, List<Path> policyFiles, List<Path> excludePaths) {
        this.basePatterns = basePatterns;
        this.patterns = patterns;
        this.policyFiles = policyFiles;
        this.excludePaths = excludePaths;
    }

    /**
     * The policy a backup uses: defaults, then a rule file (the mods' shared one), then the
     * folder's own rules (root/dragonbackup/rules/backup.txt) and an optional extra policy file, then --exclude / --include patterns, then paths.
     */
    public static ScanPolicy build(Path root, List<String> basePatterns, Path storePath, List<String> exclude,
                                   List<String> include, Path policyFile, List<Path> extraExcludePaths) {
        return build(root, basePatterns, storePath, exclude, include, null, policyFile, extraExcludePaths);
    }

    /** As above, with --private patterns ("?" rules) after --include ones. */
    public static ScanPolicy build(Path root, List<String> basePatterns, Path storePath, List<String> exclude,
                                   List<String> include, List<String> privately, Path policyFile, List<Path> extraExcludePaths) {
        List<String> patterns = new ArrayList<>();
        if (exclude != null) {
            patterns.addAll(exclude);
        }
        if (include != null) {
            for (String p : include) {
                patterns.add("!" + p);
            }
        }
        if (privately != null) {
            for (String p : privately) {
                patterns.add("?" + p);
            }
        }
        List<Path> files = new ArrayList<>();
        if (policyFile != null) {
            files.add(policyFile);
        }
        // The folder's own rules come last, so they override the shared ones.
        Path own = root.resolve(FOLDER_RULES);
        if (Files.exists(own)) {
            files.add(own);
        }
        List<Path> excludes = new ArrayList<>();
        if (storePath != null) {
            excludes.add(realPath(storePath));
        }
        if (extraExcludePaths != null) {
            for (Path p : extraExcludePaths) {
                excludes.add(realPath(p));
            }
        }
        return new ScanPolicy(basePatterns, patterns, files, excludes);
    }

    /**
     * For the mods' copy of a world before its backup: whether the backup (mod-backup, with
     * the same rule file and store) will leave a path out, so the copy can too. Takes a path
     * as SourceScan sees it (relative, '/'-separated, folders ending in '/'); a folder counts
     * only where the scan would skip it whole. The mods call it in their own process, through
     * a class loader of the engine jar, so it takes and returns only JDK types.
     */
    public static java.util.function.Predicate<String> worldCopyFilter(Path root, Path policyFile, Path storePath) throws IOException {
        Compiled compiled = build(root, DEFAULT_WORLD_PATTERNS, storePath, null, null, policyFile, null).compile(root);
        boolean canPrune = compiled.canPrune();
        return rel -> rel.endsWith("/")
                ? compiled.excludes(rel) && (canPrune || warnsAgainstSharing(root.resolve(rel)))
                : compiled.excludes(rel);
    }

    /**
     * For the same copy: whether a symbolic link (or junction) at a path (relative,
     * '/'-separated, no trailing '/') is one the backup goes through (a ">" rule), so the copy
     * must hold what it leads to, not the link. JDK types only, as worldCopyFilter.
     */
    public static java.util.function.Predicate<String> worldCopyFollows(Path root, Path policyFile, Path storePath) throws IOException {
        Compiled compiled = build(root, DEFAULT_WORLD_PATTERNS, storePath, null, null, policyFile, null).compile(root);
        return compiled::follows;
    }

    /**
     * Whether a link at a path (as Compiled.follows takes it) is named by a ">" rule in this
     * one rule file: restores go through links only by the mods' shared rule files, never by
     * a folder's own (ModCommands.throughLinks).
     */
    public static java.util.function.Predicate<String> followsByFile(Path root, Path policyFile) throws IOException {
        Compiled compiled = new ScanPolicy(Collections.<String>emptyList(), Collections.<String>emptyList(),
                Collections.singletonList(policyFile), Collections.<Path>emptyList()).compile(root);
        return compiled::follows;
    }

    static Path realPath(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    private static void append(List<String> out, String pattern) {
        out.add(pattern);
        String stripped = pattern.trim();
        if (stripped.startsWith(">")) {
            return;  // a link itself, not what is inside it
        }
        String mark = stripped.startsWith("!?") ? "!?" : stripped.startsWith("!") || stripped.startsWith("?") ? stripped.substring(0, 1) : "";
        String body = stripped.substring(mark.length());
        if (!body.endsWith("/")) {
            return;
        }
        out.add(mark + body + "**");
    }

    /**
     * A rule file's line: gitignore syntax, plus a leading "?" for "back this up in the
     * private store" (which also un-ignores it, as "!" does) and "!?" for "back it up in
     * the main store"; a literal leading "?" is written "\?". "?!" is refused (null, as for
     * a comment), so that the two orders cannot be mistaken for each other. A leading ">"
     * names symbolic links (and junctions) to back up through, as if what they lead to were
     * there ("\>" for a literal one); it leaves out or takes back nothing.
     */
    static Compiled.Rule compileRule(String pattern) {
        String p = pattern.trim();
        Boolean privately = null;
        if (p.startsWith(">")) {
            Compiled.Rule rule = GitWildMatch.compile(p.substring(1));
            return rule == null || !rule.include ? null : new Compiled.Rule(rule.regex, true, null, true);
        } else if (p.startsWith("?!")) {
            return null;
        } else if (p.startsWith("!?")) {
            privately = Boolean.FALSE;
            p = "!" + p.substring(2);
        } else if (p.startsWith("?")) {
            privately = Boolean.TRUE;
            p = "!" + p.substring(1);
        }
        if (privately != null && p.trim().length() < 2) {
            return null;
        }
        Compiled.Rule rule = GitWildMatch.compile(literalMark(p));
        return rule == null ? null : new Compiled.Rule(rule.regex, rule.include, privately);
    }

    private static String normalizePolicyPath(String path) {
        String n = BackupStore.normalizeKey(path).trim();
        if (n.startsWith("./")) {
            n = n.substring(2);
        }
        while (n.endsWith("/")) {
            n = n.substring(0, n.length() - 1);
        }
        return n;
    }

    /**
     * ">" rules in the folder's own rule file (root/dragonbackup/rules/backup.txt), which are
     * left out: a world (or game folder) from someone
     * else brings those files, and a link in it with such a rule would have backups read
     * whatever it leads to (another folder of yours, or the whole drive). Only the shared
     * rule files go through links (command-line patterns refuse rule-file marks).
     */
    public List<String> ignoredFollows(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        for (Path file : policyFiles) {
            if (Files.exists(file) && isOwnRuleFile(root, file)) {
                for (String line : new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\\r?\\n|\\r")) {
                    if (line.trim().startsWith(">")) {
                        out.add(line.trim());
                    }
                }
            }
        }
        return out;
    }

    private static boolean isOwnRuleFile(Path root, Path file) {
        return file.toAbsolutePath().normalize().equals(root.resolve(FOLDER_RULES).toAbsolutePath().normalize());
    }

    public Compiled compile(Path root) throws IOException {
        return compileRules(rules(root));
    }

    /**
     * The rules this policy applies to a folder, in order (defaults, rule files, patterns, the
     * folders it leaves out by path), each once: what compile uses, and what a snapshot
     * records (Manifests.POLICY_RULES_KEY) so the same rules can be applied again later.
     */
    public List<String> rules(Path root) throws IOException {
        List<String> all = new ArrayList<>();
        for (String p : basePatterns) {
            append(all, p);
        }
        for (Path file : policyFiles) {
            if (!Files.exists(file)) {
                continue;
            }
            boolean own = isOwnRuleFile(root, file);
            for (String line : new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\\r?\\n|\\r")) {
                String stripped = line.trim();
                if (stripped.isEmpty() || stripped.startsWith("#") || (own && stripped.startsWith(">"))) {
                    continue;  // see ignoredFollows
                }
                append(all, stripped);
            }
        }
        for (String p : patterns) {
            append(all, p);
        }
        Path absRoot = root.toAbsolutePath().normalize();
        Path realRoot = realPath(root);
        for (Path exclude : excludePaths) {
            String rel = null;
            Path abs = exclude.toAbsolutePath().normalize();
            if (abs.startsWith(absRoot)) {
                rel = absRoot.relativize(abs).toString();
            } else if (abs.startsWith(realRoot)) {
                rel = realRoot.relativize(abs).toString();
            }
            if (rel == null) {
                continue;
            }
            rel = literal(normalizePolicyPath(rel));
            if (rel.isEmpty()) {
                continue;
            }
            all.add("/" + rel);
            all.add("/" + rel + "/**");
        }
        // A rule repeated later (the mods' rule files list the defaults again) decides
        // wherever the earlier copy would: only the last is kept, so the defaults' order
        // stands and scans can still skip left-out folders (Compiled.canPrune).
        java.util.Set<String> later = new java.util.HashSet<>();
        List<String> last = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0; i--) {
            if (later.add(all.get(i).trim())) {
                last.add(all.get(i));
            }
        }
        Collections.reverse(last);
        return last;
    }

    /** A path as a pattern that matches only it: what patterns give a meaning is escaped. */
    private static String literal(String path) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if ("\\*?[]!#".indexOf(c) >= 0 || c == ' ' && i == path.length() - 1) {
                out.append('\\');
            }
            out.append(c);
        }
        return out.toString();
    }

    /**
     * Why a pattern given to a command is refused, or null. A leading "?" or ">" (after an
     * optional "!") marks a rule in a rule file; a command's option already says what its
     * patterns do, and there the mark would be a wildcard or a name, or (in --exclude) turn
     * the pattern into a rule of another kind. A "!" in --private would make a "?!" rule.
     */
    public static String commandPatternProblem(String option, String pattern) {
        String t = pattern.trim();
        boolean negated = t.startsWith("!");
        String body = negated ? t.substring(1) : t;
        if (body.startsWith("?")) {
            return option + " " + pattern + ": a leading \"?\" marks a rule for the private section in a rule file, not in "
                    + option + " (" + (option.endsWith("-private") ? "the option already means that" : option.equals("--path")
                    ? "--path takes paths only" : "--private is for that") + "); write \\? for a name that starts with ?";
        }
        if (body.startsWith(">")) {
            return option + " " + pattern + ": a leading \">\" marks links to back up through in a rule file, not in " + option
                    + " (what was backed up through a link is stored under the link's path); write \\> for a name that starts with >";
        }
        if (body.startsWith("#")) {
            return option + " " + pattern + ": a leading \"#\" makes a comment of it in a rule file, so it would match nothing;"
                    + " write \\# for a name that starts with #";
        }
        try {
            GitWildMatch.compile(literalMark(pattern));
        } catch (IllegalArgumentException e) {
            return option + " " + pattern + ": not a valid pattern (a \"\\\" must be followed by the character it stands for)";
        }
        if (negated && option.endsWith("-private")) {
            return option + " " + pattern + ": a leading \"!\" has no meaning here (to keep a path in the store itself, write"
                    + " a \"!?\" rule in a rule file)";
        }
        return null;
    }

    /** A leading "\\?" or "\\>" (after an optional "!") as the character itself: "[?]", "[>]". */
    private static String literalMark(String pattern) {
        String t = pattern.replaceAll("^\\s+", "");
        String negation = t.startsWith("!") ? "!" : "";
        String body = t.substring(negation.length());
        return body.startsWith("\\?") || body.startsWith("\\>") ? negation + "[" + body.charAt(1) + "]" + body.substring(2) : pattern;
    }

    /** Compiles rules as rules() lists them (a snapshot's recorded ones). */
    public static Compiled compileRules(List<String> lines) {
        List<Compiled.Rule> rules = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        for (String p : lines) {
            try {
                Compiled.Rule rule = compileRule(p);
                if (rule != null) {
                    rules.add(rule);
                }
            } catch (IllegalArgumentException e) {
                invalid.add(p.trim());  // a typo in a rule file must not stop every backup
            }
        }
        Compiled compiled = new Compiled(rules);
        compiled.invalid.addAll(invalid);
        return compiled;
    }

    /**
     * Compiles gitignore patterns as given (pathspec.PathSpec.from_lines), except that a
     * leading "\?" or "\>" is the character itself, as in a rule file.
     */
    public static Compiled compilePatterns(List<String> patterns) {
        List<Compiled.Rule> rules = new ArrayList<>();
        for (String p : patterns) {
            Compiled.Rule rule = GitWildMatch.compile(literalMark(p));
            if (rule != null) {
                rules.add(rule);
            }
        }
        return new Compiled(rules);
    }

    /** A compiled policy. */
    public static final class Compiled {
        static final class Rule {
            final Pattern regex;
            final boolean include;
            /** "?" rules: true; "!?" rules: false; others: null (privacy unchanged). */
            final Boolean privately;
            /** ">" rules: links to back up through. */
            final boolean follow;

            Rule(Pattern regex, boolean include) {
                this(regex, include, null);
            }

            Rule(Pattern regex, boolean include, Boolean privately) {
                this(regex, include, privately, false);
            }

            Rule(Pattern regex, boolean include, Boolean privately, boolean follow) {
                this.regex = regex;
                this.include = include;
                this.privately = privately;
                this.follow = follow;
            }
        }

        private final List<Rule> rules = new ArrayList<>();
        private final List<Rule> follows = new ArrayList<>();
        /** Rule lines that are not valid patterns (one ending in a backslash), left out; backups warn. */
        public final List<String> invalid = new ArrayList<>();

        Compiled(List<Rule> rules) {
            for (Rule rule : rules) {
                (rule.follow ? follows : this.rules).add(rule);
            }
        }

        /**
         * Whether a symbolic link (or junction) at a path (relative, '/'-separated, no
         * trailing '/') is to be backed up through: a ">" rule names it, as a file or folder.
         */
        public boolean follows(String relative) {
            for (Rule rule : follows) {
                if (rule.regex.matcher(relative).matches() || rule.regex.matcher(relative + "/").matches()) {
                    return true;
                }
            }
            return false;
        }

        /** Whether any ">" rule names links to back up through. */
        public boolean hasFollows() {
            return !follows.isEmpty();
        }

        /** Whether a path (relative, '/'-separated; directories end with '/') is excluded. */
        public boolean excludes(String relative) {
            return Boolean.TRUE.equals(decision(relative));
        }

        /**
         * Whether a path backed up goes to the private store: the last "?" or "!?" rule that
         * matches it decides (ignore rules do not change it); none, no.
         */
        public boolean isPrivate(String relative) {
            boolean result = false;
            for (Rule rule : rules) {
                if (rule.privately != null && rule.regex.matcher(relative).matches()) {
                    result = rule.privately;
                }
            }
            return result;
        }

        /**
         * Whether a scan may skip a left-out folder without looking inside: no rule that
         * takes a path back ("!", "?", "!?") comes after one that leaves paths out.
         */
        public boolean canPrune() {
            boolean ignoring = false;
            for (Rule rule : rules) {
                if (rule.include) {
                    ignoring = true;
                } else if (ignoring) {
                    return false;
                }
            }
            return true;
        }

        /** Whether any rule sends paths to the private store. */
        public boolean hasPrivate() {
            for (Rule rule : rules) {
                if (Boolean.TRUE.equals(rule.privately)) {
                    return true;
                }
            }
            return false;
        }

        /** These rules without "?" and "!?" ones (restore rules have no private store to choose). */
        public Compiled withoutPrivate() {
            List<Rule> kept = new ArrayList<>(follows);
            for (Rule rule : rules) {
                if (rule.privately == null) {
                    kept.add(rule);
                }
            }
            return new Compiled(kept);
        }

        /** True or false from the last rule that matches the path, null when none does. */
        public Boolean decision(String relative) {
            if (relative.isEmpty()) {
                return null;
            }
            Boolean result = null;
            for (Rule rule : rules) {
                if (rule.regex.matcher(relative).matches()) {
                    result = rule.include;
                }
            }
            return result;
        }
    }

    /**
     * A Java port of GitWildMatchPattern from pathspec
     * (https://github.com/cpburnz/python-pathspec), Copyright (c) 2013-2026 Caleb P. Burns.
     * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
     * If a copy of the MPL was not distributed with this file, You can obtain one at
     * https://mozilla.org/MPL/2.0/.
     */
    static final class GitWildMatch {
        static Compiled.Rule compile(String pattern) {
            String p;
            if (pattern.endsWith("\\ ")) {
                p = pattern.replaceAll("^\\s+", "");
            } else {
                p = pattern.trim();
            }
            if (p.startsWith("#") || p.isEmpty()) {
                return null;
            }
            if (p.equals("/")) {
                return null;
            }
            boolean include = true;
            if (p.startsWith("!")) {
                include = false;
                p = p.substring(1);
            }
            if (p.startsWith("\\")) {
                p = p.substring(1);
            }
            List<String> segs = new ArrayList<>(Arrays.asList(p.split("/", -1)));
            boolean isDirPattern = !segs.get(segs.size() - 1).isEmpty() ? false : true;
            for (int i = segs.size() - 1; i > 0; i--) {
                if (segs.get(i - 1).equals("**") && segs.get(i).equals("**")) {
                    segs.remove(i);
                }
            }
            if (segs.size() == 2 && segs.get(0).equals("**") && segs.get(1).isEmpty()) {
                segs.set(1, "*");
            }
            if (segs.get(0).isEmpty()) {
                segs.remove(0);
            } else if (segs.size() == 1 || (segs.size() == 2 && segs.get(1).isEmpty())) {
                if (!segs.get(0).equals("**")) {
                    segs.add(0, "**");
                }
            }
            if (segs.isEmpty()) {
                return null;
            }
            if (segs.get(segs.size() - 1).isEmpty() && segs.size() > 1) {
                segs.set(segs.size() - 1, "**");
            }
            StringBuilder out = new StringBuilder("^");
            boolean needSlash = false;
            int end = segs.size() - 1;
            for (int i = 0; i < segs.size(); i++) {
                String seg = segs.get(i);
                if (seg.equals("**")) {
                    if (i == 0 && i == end) {
                        out.append("[^/]+(?:/.*)?");
                    } else if (i == 0) {
                        out.append("(?:.+/)?");
                        needSlash = false;
                    } else if (i == end) {
                        out.append("/.*");
                    } else {
                        out.append("(?:/.+)?");
                        needSlash = true;
                    }
                } else if (seg.equals("*")) {
                    if (needSlash) {
                        out.append('/');
                    }
                    out.append("[^/]+");
                    if (i == end) {
                        out.append("(?:/.*)?");
                    }
                    needSlash = true;
                } else {
                    if (needSlash) {
                        out.append('/');
                    }
                    out.append(translateSegment(seg));
                    if (i == end) {
                        out.append("(?:/.*)?");
                    }
                    needSlash = true;
                }
            }
            out.append('$');
            return new Compiled.Rule(Pattern.compile(out.toString(), Pattern.DOTALL), include);
        }

        static String translateSegment(String pattern) {
            StringBuilder regex = new StringBuilder();
            boolean escape = false;
            int i = 0;
            int end = pattern.length();
            while (i < end) {
                char c = pattern.charAt(i);
                i++;
                if (escape) {
                    escape = false;
                    regex.append(Pattern.quote(String.valueOf(c)));
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '*') {
                    regex.append("[^/]*");
                } else if (c == '?') {
                    regex.append("[^/]");
                } else if (c == '[') {
                    int j = i;
                    if (j < end && (pattern.charAt(j) == '!' || pattern.charAt(j) == '^')) {
                        j++;
                    }
                    if (j < end && pattern.charAt(j) == ']') {
                        j++;
                    }
                    while (j < end && pattern.charAt(j) != ']') {
                        j++;
                    }
                    if (j < end) {
                        j++;
                        StringBuilder expr = new StringBuilder("[");
                        char first = pattern.charAt(i);
                        int k = i;
                        if (first == '!' || first == '^') {
                            expr.append('^');
                            k++;
                        }
                        String body = pattern.substring(k, j - 1).replace("\\", "\\\\");
                        body = body.replace("[", "\\[");
                        expr.append(body).append(']');
                        regex.append(expr);
                        i = j;
                    } else {
                        regex.append("\\[");
                    }
                } else {
                    regex.append(Pattern.quote(String.valueOf(c)));
                }
            }
            if (escape) {
                throw new IllegalArgumentException("Escape character found with no next character to escape: " + pattern);
            }
            return regex.toString();
        }
    }
}
