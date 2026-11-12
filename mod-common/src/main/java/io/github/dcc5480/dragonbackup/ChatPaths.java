package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.Position;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Paths as players see them in chat: relative to the game (or server) folder, which also
 * keeps a home folder's name (often a person's name) out of screenshots and streams. A path
 * elsewhere starts with the setting that put it there, {@code <backupStore>} or
 * {@code <tempCopyBase>}, or with {@code ~} for the home folder. The console and the log keep
 * full paths: the log says once what each placeholder stands for.
 */
final class ChatPaths {
    static final String STORE = "<backupStore>";
    static final String TEMP = "<tempCopyBase>";
    private static final Set<String> explained = new HashSet<String>();

    private ChatPaths() {
    }

    /** One path as chat shows it. */
    static String show(Object path) {
        return redact(String.valueOf(path));
    }

    /** A chat line with every known absolute path in it shortened (see the class comment). */
    static String redact(String message) {
        if (message == null || message.isEmpty()) {
            return message;
        }
        String out = message;
        for (String[] r : replacements()) {
            out = replacePrefix(out, r[0], r[1], r[2]);
        }
        return out;
    }

    /**
     * Folder prefixes and what replaces them: before a separator, and alone. Most specific
     * first, so a temp folder inside the store is named from the store, and the store inside
     * the game folder relative to it.
     */
    private static List<String[]> replacements() {
        List<String[]> out = new ArrayList<String[]>();
        Path game = StoreLocation.gameDirectory();
        Path store = null;
        Path temp = null;
        try {
            DragonBackupConfig config = DragonBackupConfig.load();
            store = config.getBackupStoreDir().toPath().toAbsolutePath().normalize();
            temp = config.getTempCopyBaseDir().toPath().toAbsolutePath().normalize();
        } catch (RuntimeException ignored) {
        }
        if (temp != null && !temp.startsWith(game) && (store == null || !temp.startsWith(store))) {
            out.add(placeholder(temp, TEMP));
        }
        if (store != null && !store.startsWith(game)) {
            out.add(placeholder(store, STORE));
        }
        out.add(new String[] {game.toString(), "", "the game folder"});
        if (game.getParent() != null) {
            out.add(new String[] {game.getParent().toString(), "..", ".."});
        }
        String home = System.getProperty("user.home");
        if (home != null && !home.isEmpty()) {
            Path h = Paths.get(home).toAbsolutePath().normalize();
            if (h.getParent() != null) {
                out.add(new String[] {h.toString(), "~", "~"});
            }
        }
        return out;
    }

    private static String[] placeholder(Path folder, String name) {
        synchronized (explained) {
            if (explained.add(name + "=" + folder)) {
                Log.info("In chat, {} stands for {}", name, folder);
            }
        }
        return new String[] {folder.toString(), name, name};
    }

    /**
     * Replaces prefix followed by a separator (either kind) with replacement and that
     * separator (or nothing, for an empty replacement), and prefix alone, ending at a
     * character no path continues with, with whole.
     */
    static String replacePrefix(String text, String prefix, String replacement, String whole) {
        if (prefix.isEmpty() || !text.contains(prefix)) {
            return text;
        }
        StringBuilder b = new StringBuilder(text.length());
        int i = 0;
        while (true) {
            int at = text.indexOf(prefix, i);
            if (at < 0) {
                b.append(text, i, text.length());
                return b.toString();
            }
            b.append(text, i, at);
            int end = at + prefix.length();
            char next = end < text.length() ? text.charAt(end) : ' ';
            if (next == '/' || next == '\\') {
                if (replacement.isEmpty()) {
                    i = end + 1;
                } else {
                    b.append(replacement);
                    i = end;
                }
            } else if (Character.isWhitespace(next) || ",;:)]}'\"".indexOf(next) >= 0
                    || (next == '.' && (end + 1 >= text.length() || Character.isWhitespace(text.charAt(end + 1))))) {
                b.append(whole);
                i = end;
            } else {
                // Part of a longer name (/home/al in /home/alex): left as it is.
                b.append(prefix);
                i = end;
            }
        }
    }

    /** The sender, with its chat lines shortened if it is a player (the console sees full paths). */
    static CommandSender forPlayers(final CommandSender sender) {
        if (sender == null || !sender.isPlayer() || sender instanceof Shortened) {
            return sender;
        }
        return new Shortened(sender);
    }

    private static final class Shortened implements CommandSender {
        private final CommandSender inner;

        Shortened(CommandSender inner) {
            this.inner = inner;
        }

        @Override
        public void sendMessage(String message) {
            String shown = redact(message);
            if (!shown.equals(message)) {
                Log.info("[to {}] {}", inner.name(), message.replaceAll("§.", ""));
            }
            inner.sendMessage(shown);
        }

        @Override
        public boolean sendActionBar(String message) {
            return inner.sendActionBar(redact(message));
        }

        @Override
        public Position position() {
            return inner.position();
        }

        @Override
        public boolean isPlayer() {
            return inner.isPlayer();
        }

        @Override
        public boolean isWorldHost() {
            return inner.isWorldHost();
        }

        @Override
        public boolean isConsole() {
            return inner.isConsole();
        }

        @Override
        public int permissionLevel() {
            return inner.permissionLevel();
        }

        @Override
        public String name() {
            return inner.name();
        }

        @Override
        public String uuid() {
            return inner.uuid();
        }

        @Override
        public void refreshCommands() {
            inner.refreshCommands();
        }

        @Override
        public void disconnect(String reason) {
            inner.disconnect(reason);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Shortened ? inner.equals(((Shortened) o).inner) : inner.equals(o);
        }

        @Override
        public int hashCode() {
            return inner.hashCode();
        }
    }
}
