package io.github.dcc5480.dragonbackup;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What each /dragonbackup command does, for /dragonbackup help <command> (and
 * /dragonbackup <command> help). The restore command has its own, longer help
 * (DragonBackupCommands.sendRestoreHelp).
 */
final class CommandHelp {
    private static final Map<String, List<String>> TOPICS = new LinkedHashMap<String, List<String>>();

    static {
        topic("start",
            "/dragonbackup start [note]: backs up this world and the game folder around it (mods, configs; only the world if the "
                + "setting backupGameFolder is false). Needs level 2.",
            "/dragonbackup start gamefolder [note]: only the game folder.",
            "/dragonbackup start all [note]: every world in saves/, one after another; run it twice to confirm.",
            DragonBackupCommands.CHUNK_BACKUP_USAGE + ": only the chunks between two corners (block coordinates, as on the F3 "
                + "screen, in any order). Every chunk the area touches is included whole. Needs level 1.",
            DragonBackupCommands.MARK_BACKUP_USAGE + ": the same, with the corners marked where you stand (/dragonbackup help mark).",
            "Words at the end are a note kept with the backup. Saving pauses only while the world is copied; /dragonbackup cancel "
                + "stops a backup.",
            "Backups keep 1 GB (or a tenth of the world) free on the disks they write to, so the game can still save. "
                + "/dragonbackup start [gamefolder|all] force (or force after a chunk range's corners and dimension) backs up "
                + "anyway: the game may then fail to save if the disk fills.",
            "Backups keep what players leave behind (names, inventories, logs with chat and addresses) until removed, and "
                + "game folder backups keep mods' configs, which can hold passwords: share a store only without its private "
                + "folder, and never a game folder store.");
        topic("status",
            "/dragonbackup status: what is running, how far along it is and the time left; the last backup; the schedule; your "
                + "level.");
        topic("problems",
            "/dragonbackup problems [page]: the errors and warnings of this world's last backups and restores, newest first (at "
                + "most 50 are kept).",
            "Red and yellow ones are from the latest backup or restore; gray ones are over, as a later one went without them. "
                + "Operators who join are told if the latest had any.");
        topic("progress",
            DragonBackupCommands.PROGRESS_USAGE + ": whether you see a progress bar above the hotbar. Without on or off, says "
                + "which.",
            "By default the bar shows during restores only; on shows it during backups too, off never. The choice is yours "
                + "alone and is kept.");
        topic("list",
            "/dragonbackup list [page]: this world's backups, newest first: number, date and kind.",
            "/dragonbackup list gamefolder [page]: the backups of the game folder.",
            "The numbers are what info, note and restore take; info also shows a backup's note.");
        topic("info",
            DragonBackupCommands.INFO_USAGE + ": one backup's date, size, note and who made it.");
        topic("note",
            DragonBackupCommands.NOTE_USAGE + ": sets or changes a backup's note; with no text, removes it. Needs level 2.");
        topic("schedule",
            "/dragonbackup schedule: the schedule and when the next backup runs.",
            "/dragonbackup schedule <hours> [minutes]: a backup every so often, counting only time the world runs. Needs level 3.",
            "/dragonbackup schedule off: no more scheduled backups.",
            "Unless changed, every world backs up each hour of play. On a server, a backup that comes due when nobody has been "
                + "online since the last one is skipped.");
        topic("quiet",
            DragonBackupCommands.QUIET_USAGE + ": on, scheduled backups say nothing when they start and finish (problems are "
                + "still shown); off, they do. Without on or off, says which. Changing it needs level 3.");
        topic("cancel",
            "/dragonbackup cancel: stops the running backup or restore (it needs the level that starting it needs). A cancelled "
                + "backup leaves no snapshot and costs the next one nothing.",
            "With nothing running, it drops a restore or start all waiting for confirmation, or corners being marked.",
            "A restore can no longer be cancelled once it is prepared and the world is closing.");
        topic("mark",
            "/dragonbackup mark: marks the second corner where you stand, after " + DragonBackupCommands.MARK_BACKUP_USAGE + " or "
                + DragonBackupCommands.MARK_RESTORE_USAGE + ".",
            "Stand at one corner and run one of those, which marks it. Then stand at the opposite corner and run /dragonbackup "
                + "mark: the backup or restore goes ahead with that area. Both corners must be in the same dimension.",
            "To move the first corner, run the first command again there. Every chunk the area touches is included whole. Marks are forgotten when another such command starts, on "
                + "/dragonbackup cancel, and when the world closes.");
        topic("prune",
            "/dragonbackup prune orphaned tempcopies: deletes temp copies left by interrupted backups. Needs level 4.",
            "/dragonbackup prune orphaned all: also leftovers inside the stores, and what restores replaced (kept until the "
                + "second backup after the restore).",
            "Without pruning, each backup start queues what is left over and the next one deletes it.");
        topic("op",
            DragonBackupCommands.OP_USAGE + ": gives a player a Dragon Backup level, at most one below your own (level 4 only "
                + "from the console or a singleplayer host). op list shows who has which.",
            "Levels: 0 status and lists, 1 chunk backups, 2 backups and notes, 3 chunk restores and the schedule, 4 restores and "
                + "pruning.");
        topic("deop",
            DragonBackupCommands.DEOP_USAGE + ": lowers a player's level (-1: no access), if it is below your own; default goes "
                + "back to what their op level gives.");
        topic("help",
            "/dragonbackup help [page]: the commands you can use, a page at a time.",
            "/dragonbackup help <command> (or /dragonbackup <command> help): what one command does.");
    }

    private CommandHelp() {
    }

    private static void topic(String name, String... lines) {
        TOPICS.put(name, Collections.unmodifiableList(Arrays.asList(lines)));
    }

    /** The help for a command, or null if there is no such command (restore's is elsewhere). */
    static List<String> lines(String command) {
        return TOPICS.get(command.toLowerCase(Locale.ROOT));
    }

    /** Every command with a help topic here. */
    static List<String> commands() {
        return new ArrayList<String>(TOPICS.keySet());
    }
}
