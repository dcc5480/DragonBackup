package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The deletion queue deletes only what Dragon Backup makes, whatever the list names. */
class OrphansTest {
    @TempDir
    Path dir;

    private static Map<String, Object> entry(String category, Path path) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("category", category);
        e.put("path", path.toString());
        e.put("status", Orphans.STATUS_QUEUED);
        return e;
    }

    private static Path folder(Path p) throws IOException {
        Files.createDirectories(p);
        Files.write(p.resolve("a.txt"), new byte[]{1});
        return p;
    }

    @Test
    void onlyWhatDragonBackupMakesIsDeleted() throws IOException {
        Path temp = dir.resolve("dragon_backups/.temp-copies");
        assertNull(Orphans.refusal(entry(Orphans.TEMPCOPY, folder(temp.resolve("dragonbackup_world_123")))));
        assertNull(Orphans.refusal(entry(Orphans.PRE_RESTORE, folder(temp.resolve("restore-sessions/dragonbackup_restore_5")))));
        assertNull(Orphans.refusal(entry(Orphans.PRE_RESTORE, folder(dir.resolve("Pack__dragonbackup_old_77")))));
        assertNull(Orphans.refusal(entry(Orphans.PRE_RESTORE, folder(temp.resolve("restore-sessions/dragonbackup_restore_5/rollback-chunks")))));
        Path snapshots = Files.createDirectories(dir.resolve("dragon_backups/world/snapshots/payloads"));
        Files.write(snapshots.resolve("x.payload.json.gz.tmp"), new byte[0]);
        assertNull(Orphans.refusal(entry(Orphans.SNAPSHOT_TEMP, snapshots.resolve("x.payload.json.gz.tmp"))));
        Path moved = dir.resolve("old-backups/Pack");
        Files.createDirectories(moved.resolve("world"));
        Files.write(moved.resolve("world/store.db"), new byte[0]);
        Files.createDirectories(moved.resolve("_environments"));
        Files.write(moved.resolve("orphaned-data.json"), new byte[0]);
        Files.write(moved.resolve("dragonbackup-game-folder.txt"), new byte[0]);
        assertNull(Orphans.refusal(entry(Orphans.MOVED_STORE, moved)));

        // What a planted or damaged list could name.
        assertNotNull(Orphans.refusal(entry(Orphans.TEMPCOPY, folder(dir.resolve("Documents")))));
        assertNotNull(Orphans.refusal(entry(Orphans.PRE_RESTORE, folder(dir.resolve("saves/My World")))));
        assertNotNull(Orphans.refusal(entry(Orphans.SNAPSHOT_TEMP, dir.resolve("notes.tmp"))));
        Files.write(moved.resolve("thesis.docx"), new byte[0]);
        assertNotNull(Orphans.refusal(entry(Orphans.MOVED_STORE, moved)), "a store's old folder with something else in it");
        assertNotNull(Orphans.refusal(entry(Orphans.TEMPCOPY, dir.getRoot())));
        assertNotNull(Orphans.refusal(entry(Orphans.PRE_RESTORE, java.nio.file.Paths.get("").toAbsolutePath().getParent())));
        assertNotNull(Orphans.refusal(entry(Orphans.PRE_RESTORE, java.nio.file.Paths.get(System.getProperty("user.home")))));
        assertNotNull(Orphans.refusal(entry("something-else", folder(temp.resolve("dragonbackup_x")))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void refusedEntriesAreDroppedAndTheirPathsKept() throws IOException {
        Path temp = Files.createDirectories(dir.resolve("dragon_backups/.temp-copies"));
        Path ours = folder(temp.resolve("dragonbackup_world_1"));
        Path theirs = folder(dir.resolve("Documents"));
        Map<String, Object> manifest = new LinkedHashMap<>();
        List<Object> entries = new ArrayList<>();
        entries.add(entry(Orphans.TEMPCOPY, ours));
        entries.add(entry(Orphans.TEMPCOPY, theirs));
        entries.add(entry(Orphans.MOVED_STORE, theirs));
        manifest.put("entries", entries);
        Path list = dir.resolve("dragon_backups/orphaned-data.json");
        Files.write(list, Json.write(manifest, true).getBytes(StandardCharsets.UTF_8));
        Orphans.advanceQueue(temp, list);
        assertFalse(Files.exists(ours));
        assertTrue(Files.isRegularFile(theirs.resolve("a.txt")));
        Map<String, Object> after = Json.parseObject(Files.readAllBytes(list));
        for (Object o : (List<Object>) after.get("entries")) {
            assertFalse(String.valueOf(((Map<String, Object>) o).get("path")).contains("Documents"), "dropped from the list");
        }
        assertEquals(0, Orphans.prune(list, new java.util.HashSet<>(java.util.Arrays.asList(Orphans.TEMPCOPY)))[1]);
    }
}
