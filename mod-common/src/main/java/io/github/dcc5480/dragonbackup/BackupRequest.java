package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;

import java.util.ArrayList;
import java.util.List;

/**
 * Who asked for a backup or restore, and the note they gave. The engine records both in
 * the snapshot's metadata ("initiated_by", "note"), where /dragonbackup info shows them;
 * a restore's go with its pre-restore backup. Both are in the store's private data only.
 */
final class BackupRequest {
    final String kind;
    final String name;
    final String uuid;
    final String note;
    /** "/dragonbackup start force": backs up even if that leaves less than the usual space free. */
    boolean force;
    /** Who asked in the game: told how much space the backup may take (null: nobody). */
    CommandSender asked;

    private BackupRequest(String kind, String name, String uuid, String note) {
        this.kind = kind;
        this.name = name;
        this.uuid = uuid;
        this.note = note;
    }

    static BackupRequest from(CommandSender sender, String note) {
        String kind = sender.isConsole() ? "console" : sender.isPlayer() ? "player" : "command";
        BackupRequest request = new BackupRequest(kind, sender.name(), sender.uuid(), note);
        request.asked = sender;
        return request;
    }

    static BackupRequest scheduled() {
        return new BackupRequest("schedule", null, null, null);
    }

    /** The backup that starts by itself once the store's check found damage. */
    static BackupRequest repair() {
        return new BackupRequest("check", null, null, null);
    }

    /** Engine options: --initiated-by, the name and UUID, --note; --keep-free=0 if forced. */
    List<String> engineArguments() {
        List<String> args = new ArrayList<String>();
        // "--option=value": a value starting with "-" stays a value.
        args.add("--initiated-by=" + kind);
        if (name != null) {
            args.add("--initiated-by-name=" + name);
        }
        if (uuid != null) {
            args.add("--initiated-by-uuid=" + uuid);
        }
        if (note != null && !note.isEmpty()) {
            args.add("--note=" + note);
        }
        if (force) {
            args.add("--keep-free=0");
        }
        return args;
    }
}
