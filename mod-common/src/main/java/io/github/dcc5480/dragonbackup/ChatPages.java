package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;

import java.util.ArrayList;
import java.util.List;

/**
 * Pages of chat lines that fit what a player sees without opening the chat: the closed
 * chat shows its last 10 rows, and a long line wraps onto several. The server cannot know
 * the player's chat settings, so pages assume the defaults (a 320-pixel-wide chat, where a
 * row holds about 53 characters of most letters; 48 leaves room for wide ones). The console
 * gets every line at once.
 */
final class ChatPages {
    static final int ROWS = 10;
    static final int ROW_CHARS = 48;

    private ChatPages() {
    }

    /** The rows a line takes in the chat, wrapping at spaces as the game does (§ codes take none). */
    static int rows(String line) {
        String text = line.replaceAll("§.", "");
        int rows = 1;
        int used = 0;
        for (String word : text.split(" ", -1)) {
            int length = word.length();
            int needed = used == 0 ? length : used + 1 + length;
            if (needed <= ROW_CHARS) {
                used = needed;
                continue;
            }
            if (used > 0) {
                rows++;
            }
            // A word longer than a row is cut wherever the row ends.
            rows += Math.max(0, (length - 1) / ROW_CHARS);
            used = length - (length - 1) / ROW_CHARS * ROW_CHARS;
        }
        return rows;
    }

    /** Splits lines into pages of at most {@code rows} chat rows (a longer line gets a page of its own). */
    static List<List<String>> split(List<String> lines, int rows) {
        List<List<String>> pages = new ArrayList<List<String>>();
        List<String> page = new ArrayList<String>();
        int used = 0;
        for (String line : lines) {
            int r = rows(line);
            if (!page.isEmpty() && used + r > rows) {
                pages.add(page);
                page = new ArrayList<String>();
                used = 0;
            }
            page.add(line);
            used += r;
        }
        if (!page.isEmpty() || pages.isEmpty()) {
            pages.add(page);
        }
        return pages;
    }

    /**
     * Sends one page of {@code lines} under {@code title} (players), or all of them (the
     * console). {@code pageCommand} is the command that shows a page, followed by its number.
     * Returns the number of pages.
     */
    static int send(CommandSender source, String title, List<String> lines, int requestedPage, String pageCommand) {
        if (!source.isPlayer()) {
            source.sendMessage("§6[DragonBackup] " + title);
            for (String line : lines) {
                source.sendMessage(line);
            }
            return 1;
        }
        // The header takes a row or two, depending on the number of pages it names.
        List<List<String>> pages = split(lines, ROWS - 1);
        for (int tries = 0; tries < 3; tries++) {
            int total = pages.size();
            List<List<String>> again = split(lines, ROWS - rows(header(title, Math.max(1, total - 1), total, pageCommand)));
            pages = again;
            if (again.size() == total) {
                break;
            }
        }
        int page = Math.max(1, Math.min(requestedPage, pages.size()));
        source.sendMessage(header(title, page, pages.size(), pageCommand));
        for (String line : pages.get(page - 1)) {
            source.sendMessage(line);
        }
        return pages.size();
    }

    /**
     * How many lines of one row each a page holds when there are {@code count} in all: the same
     * on every page, so which lines a page holds does not take reading those before it.
     */
    static int pageSize(int count, String title, String pageCommand) {
        for (int headerRows = 1; ; headerRows++) {
            int pages = pageCount(count, ROWS - headerRows);
            if (rows(header(title, Math.max(1, pages - 1), pages, pageCommand)) <= headerRows) {  // the longest header
                return ROWS - headerRows;
            }
        }
    }

    /** Which of {@code items} a page of {@code size} shows; a page past the last is the last. */
    static <T> List<T> pageOf(List<T> items, int size, int requestedPage) {
        int from = (pageNumber(items.size(), size, requestedPage) - 1) * size;
        return items.subList(from, Math.min(items.size(), from + size));
    }

    static int pageNumber(int count, int size, int requestedPage) {
        return Math.max(1, Math.min(requestedPage, pageCount(count, size)));
    }

    static int pageCount(int count, int size) {
        return Math.max(1, (count + size - 1) / size);
    }

    /** A line cut to one row, with an ellipsis if anything was cut (§ codes take no room). */
    static String oneRow(String line) {
        if (line.replaceAll("§.", "").length() <= ROW_CHARS) {
            return line;
        }
        int used = 0;
        int i = 0;
        while (i < line.length() && used < ROW_CHARS - 1) {
            if (line.charAt(i) == '§' && i + 1 < line.length()) {
                i += 2;
            } else {
                i++;
                used++;
            }
        }
        if (Character.isHighSurrogate(line.charAt(i - 1))) {
            i--;
        }
        return line.substring(0, i) + "…";
    }

    static String header(String title, int page, int pages, String pageCommand) {
        if (pages <= 1) {
            return "§6[DragonBackup] " + title;
        }
        return "§6[DragonBackup] " + title + " (" + page + "/" + pages + (page < pages ? "; next: " + pageCommand + " " + (page + 1) : "")
            + ")";
    }
}
