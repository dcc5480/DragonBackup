package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/**
 * Keeps edits from erasing snapshots the store still holds whose manifests are missing
 * (BackupStore.missingSnapshots): lost, deleted by hand, or left behind when the store was
 * copied. Their rows are still in the store, and some only they name; every edit erases
 * what no manifest names, so while any is missing, edits refuse to begin (a backup goes on,
 * and leaves their rows alone). A delete that names one gives it up (allowed).
 */
public final class EditGuard {
    private EditGuard() {
    }

    /**
     * The store's missing snapshots, and its private section's (when store is a store, not a
     * private section), less allowed, for people; null if there are none.
     */
    public static String missing(BackupStore store, Set<Integer> allowed) throws IOException {
        TreeSet<Integer> main = store.missingSnapshots();
        allowed = new TreeSet<>(allowed);
        allowed.addAll(beingDeleted(store));
        main.removeAll(allowed);
        TreeSet<Integer> privateMissing = new TreeSet<>();
        if (!PrivateData.isPrivateStore(store.root) && Files.isRegularFile(PrivateData.store(store.root).resolve(BackupStore.DB_FILENAME))) {
            try (BackupStore priv = PrivateData.openReadOnly(store)) {
                privateMissing = priv.missingSnapshots();
            }
            privateMissing.removeAll(allowed);
        }
        if (main.isEmpty() && privateMissing.isEmpty()) {
            return null;
        }
        boolean own = PrivateData.isPrivateStore(store.root);
        String what = (main.isEmpty() ? "" : (own ? "Private snapshot(s) " : "Snapshot(s) ") + main)
                + (main.isEmpty() || privateMissing.isEmpty() ? "" : " and ")
                + (privateMissing.isEmpty() ? "" : (main.isEmpty() ? "Private snapshot(s) " : "private snapshot(s) ") + privateMissing);
        TreeSet<Integer> all = new TreeSet<>(main);
        all.addAll(privateMissing);
        return what + " of this store are missing: their manifests are gone from " + (main.isEmpty() ? PrivateData.DIR + "/store/" : "")
                + "snapshots/, but Dragon Backup never deleted them, so what they hold is still in the store. Put the files back"
                + " (from a mirror, or from where the store was copied), or rebuild them with recover --missing-snapshots;"
                + " or, to give them up, delete them by number (delete " + BackupStore.formatRanges(all) + ")";
    }

    /**
     * The snapshots of a delete cut short, which the next backup or edit finishes. Their
     * manifests are gone because Dragon Backup deleted them, though the store may still say it
     * holds them (versions before 2026-12-31 did not flush that before they deleted the files, so
     * a power cut could lose it).
     */
    private static Set<Integer> beingDeleted(BackupStore store) {
        java.nio.file.Path root = PrivateData.isPrivateStore(store.root) ? store.root.getParent().getParent() : store.root;
        java.util.Map<String, Object> edit = UnfinishedEdit.read(root);
        return edit != null && UnfinishedEdit.DELETE.equals(edit.get("command")) ? UnfinishedEdit.snapshots(edit) : Collections.<Integer>emptySet();
    }

    /** Refuses an edit (doing: "delete", ...) while snapshots are missing, but allowed. */
    static void refuse(BackupStore store, Set<Integer> allowed, String doing) throws IOException {
        String what = missing(store, allowed);
        if (what != null) {
            throw new IOException("Nothing was changed: a " + doing + " would erase what only the missing snapshots name. " + what);
        }
    }

    static void refuse(BackupStore store, String doing) throws IOException {
        refuse(store, Collections.<Integer>emptySet(), doing);
    }
}
