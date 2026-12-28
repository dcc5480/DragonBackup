package io.github.dcc5480.dragonbackup;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Moving the backups when backupStore changes (StoreMove), the folder per game folder (StoreLocation), and chat paths. */
class StoreMoveTest {
    @TempDir
    Path dir;

    @BeforeEach
    void config() {
        DragonBackupConfig.setModDirectory(dir.resolve("config"));
    }

    @AfterEach
    void reset() {
        DragonBackupConfig.setConfigDirectory(Paths.get("config"));
    }

    private Path store(Path root) throws IOException {
        Files.createDirectories(root.resolve("World1/snapshots"));
        Files.write(root.resolve("World1/store.db"), new byte[] {1, 2, 3});
        Files.createDirectories(root.resolve(".temp-copies/restore-sessions/s1"));
        Files.write(root.resolve(".temp-copies/restore-sessions/s1/level.dat"), new byte[] {4});
        String queue = "{\"entries\": [{\"category\": \"pre-restore\", \"path\": \""
            + root.resolve(".temp-copies/restore-sessions/s1").toString().replace("\\", "\\\\")
            + "\", \"status\": \"queued\"}]}";
        Files.write(root.resolve("orphaned-data.json"), queue.getBytes(StandardCharsets.UTF_8));
        return root;
    }

    private static JsonArray queue(Path store) throws IOException {
        return new JsonParser().parse(new String(Files.readAllBytes(store.resolve("orphaned-data.json")), StandardCharsets.UTF_8))
            .getAsJsonObject().getAsJsonArray("entries");
    }

    @Test
    void onTheSameDriveTheFolderIsRenamedAndTheQueueFollows() throws IOException {
        Path from = store(dir.resolve("old"));
        Path to = dir.resolve("elsewhere/My Pack");
        assertFalse(StoreMove.move(from, to));
        assertFalse(Files.exists(from));
        assertTrue(Files.isRegularFile(to.resolve("World1/store.db")));
        JsonArray entries = queue(to);
        assertEquals(1, entries.size());
        assertEquals(to.resolve(".temp-copies/restore-sessions/s1").toString(),
            entries.get(0).getAsJsonObject().get("path").getAsString());
        assertEquals(to, StoreLocation.inUse());
        assertEquals(StoreLocation.gameDirectory(), StoreLocation.owner(to));
    }

    @Test
    void aFolderThatHoldsFilesIsNeverMergedInto() throws IOException {
        Path from = store(dir.resolve("old"));
        Path to = dir.resolve("new");
        Files.createDirectories(to);
        Files.write(to.resolve("something"), new byte[0]);
        IOException e = assertThrows(IOException.class, () -> StoreMove.move(from, to));
        assertTrue(e.getMessage().contains("already holds files"), e.getMessage());
        assertTrue(Files.isRegularFile(from.resolve("World1/store.db")));
        assertThrows(IOException.class, () -> StoreMove.move(from, from.resolve("inside")));
    }

    @Test
    void anEmptyFolderOrOneWithOnlyItsRecordIsUsed() throws IOException {
        Path from = store(dir.resolve("old"));
        Path to = dir.resolve("new");
        Files.createDirectories(to);
        Files.write(to.resolve(StoreLocation.GAME_FOLDER_FILE), "x\n".getBytes(StandardCharsets.UTF_8));
        StoreMove.move(from, to);
        assertTrue(Files.isRegularFile(to.resolve("World1/store.db")));
    }

    /** With DRAGONBACKUP_OTHER_DRIVE set to a folder on another drive: copied, and the old folder queued. */
    @Test
    @EnabledIfEnvironmentVariable(named = "DRAGONBACKUP_OTHER_DRIVE", matches = ".+")
    void toAnotherDriveTheBackupsAreCopiedAndTheOldFolderQueued() throws IOException {
        Path from = store(dir.resolve("old"));
        Path other = Files.createTempDirectory(Paths.get(System.getenv("DRAGONBACKUP_OTHER_DRIVE")), "storemove");
        try {
            Path to = other.resolve("My Pack");
            assertTrue(StoreMove.move(from, to));
            assertTrue(Files.isRegularFile(from.resolve("World1/store.db")), "the old folder stays until the queue deletes it");
            assertTrue(Files.isRegularFile(to.resolve("World1/store.db")));
            JsonArray entries = queue(to);
            assertEquals(2, entries.size());
            JsonObject moved = entries.get(1).getAsJsonObject();
            assertEquals("moved-store", moved.get("category").getAsString());
            assertEquals(from.toString(), moved.get("path").getAsString());
        } finally {
            BackupProcess.deleteRecursively(other);
        }
    }

    @Test
    void aSharedFolderGivesEachGameFolderItsOwn() throws IOException {
        Path shared = dir.resolve("shared");
        Path game = dir.resolve("instances/Pack");
        Path otherGame = dir.resolve("elsewhere/Pack");
        Files.createDirectories(game);
        Files.createDirectories(otherGame);
        assertEquals(shared.resolve("Pack"), StoreLocation.packFolder(shared, game));
        // Taken by another game folder that still exists: the next name.
        Files.createDirectories(shared.resolve("Pack"));
        Files.write(shared.resolve("Pack").resolve(StoreLocation.GAME_FOLDER_FILE),
            (otherGame + "\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(shared.resolve("Pack (2)"), StoreLocation.packFolder(shared, game));
        // Its game folder is gone (the pack was deleted): taken over, as a reinstall would.
        BackupProcess.deleteRecursively(otherGame);
        assertEquals(shared.resolve("Pack"), StoreLocation.packFolder(shared, game));
    }

    @Test
    void aMirrorFolderElsewhereIsClaimedOnceMadeAndTheEngineFindsItTheSame() throws IOException {
        Path game = StoreLocation.gameDirectory();
        Path shared = dir.resolve("mirrors");
        DragonBackupConfig config = DragonBackupConfig.load();
        config.mirrorFolders = new ArrayList<>(java.util.Arrays.asList(shared.toString(), "inside-mirrors"));
        Path mine = StoreLocation.mirror(shared.toString());
        assertEquals(shared.resolve(StoreLocation.packName(game)), mine);
        assertEquals(java.util.Arrays.asList("--mirror", mine.toString(), "--mirror", game.resolve("inside-mirrors").toString()),
            config.mirrorArguments());
        assertFalse(Files.exists(mine), "not made before a sync makes it (a drive may not be connected)");
        Files.createDirectories(mine);  // the first sync
        config.mirrorArguments();
        assertEquals(game, StoreLocation.owner(mine), "claimed once made");
        assertFalse(Files.exists(game.resolve("inside-mirrors").resolve(StoreLocation.GAME_FOLDER_FILE)), "not in the game folder");
        // Another game folder of the same name, which still exists: the next name, in the mods and the engine alike.
        Path otherGame = Files.createDirectories(dir.resolve("other").resolve(game.getFileName()));
        assertEquals(shared.resolve(StoreLocation.packName(game) + " (2)"), StoreLocation.packFolder(shared, otherGame));
        assertEquals(StoreLocation.packFolder(shared, otherGame),
            io.github.dcc5480.dragonbackup.core.store.GameMirrors.mirrorFolder(shared.toString(), otherGame));
        assertEquals(mine, io.github.dcc5480.dragonbackup.core.store.GameMirrors.mirrorFolder(shared.toString(), game));
        assertEquals(game.resolve("inside-mirrors"), io.github.dcc5480.dragonbackup.core.store.GameMirrors.mirrorFolder("inside-mirrors", game));
    }

    @Test
    void aMultiMcOrPrismInstanceIsNamedAfterTheInstance() throws IOException {
        Path instance = dir.resolve("instances/My Pack 1.20");
        Files.createDirectories(instance.resolve(".minecraft"));
        Files.write(instance.resolve("instance.cfg"), new byte[0]);
        assertEquals("My Pack 1.20", StoreLocation.packName(instance.resolve(".minecraft")));
        assertEquals("minecraft", StoreLocation.packName(dir.resolve(".minecraft")));
        assertEquals("Technic pack", StoreLocation.packName(dir.resolve("Technic pack")));
    }

    @Test
    void aMissingFolderOutsideTheGameFolderIsNeverStartedOverIn() throws IOException {
        Path game = StoreLocation.gameDirectory();
        Path drive = dir.resolve("drive");
        Path shared = Files.createDirectories(drive.resolve("Backups"));
        Path store = shared.resolve("Pack");
        assertEquals(null, StoreLocation.unavailable(game.resolve("dragon_backups"), game, game.resolve("dragon_backups")),
            "the default store is made again when deleted");
        assertEquals(null, StoreLocation.unavailable(store, game, null), "a new one is made");
        assertTrue(StoreLocation.unavailable(store, game, store).contains("is missing"), "one in use is not");
        BackupProcess.deleteRecursively(drive);
        assertTrue(StoreLocation.unavailable(store, game, null).contains("does not exist"));

        // Through world opens: made when first used, then never again while missing.
        Files.createDirectories(shared);
        DragonBackupConfig.load().backupStore = shared.toString();
        StoreLocation.reset();
        List<String> said = new ArrayList<>();
        StoreMove.onServerStarted(null, said::add);
        Path used = StoreLocation.inUse();
        assertEquals(shared, used.getParent());
        assertTrue(Files.isDirectory(used), "made when first recorded");
        assertEquals(null, StoreLocation.unavailable());
        BackupProcess.deleteRecursively(drive);  // the drive is unplugged
        assertTrue(StoreLocation.unavailable().contains("does not exist"));
        Files.createDirectories(shared);  // a mount point without its drive
        StoreMove.onServerStarted(null, said::add);
        assertFalse(Files.exists(used), "not made again");
        DragonBackupConfig.load().getNotifyDirectory("World1");  // where progress files go
        assertFalse(Files.exists(used), "not made again for a progress file either");
        assertTrue(StoreLocation.unavailable().contains("is missing"));
        assertTrue(DragonBackupCommands.readsBackups(new String[]{"list"}));
        assertFalse(DragonBackupCommands.readsBackups(new String[]{"restore", "cancel"}));
        assertFalse(DragonBackupCommands.readsBackups(new String[]{"start", "chunks", "mark"}));
        assertFalse(DragonBackupCommands.readsBackups(new String[]{"restore", "chunks", "4", "mark"}));
        assertTrue(DragonBackupCommands.readsBackups(new String[]{"note", "5", "mark", "this"}));
        assertFalse(DragonBackupCommands.readsBackups(new String[]{"status"}));

        // backupStore changed meanwhile: they stay where they are, and nothing starts in the new place.
        Path elsewhere = dir.resolve("elsewhere");
        DragonBackupConfig.load().backupStore = elsewhere.toString();
        StoreLocation.reset();
        StoreMove.onServerStarted(null, said::add);
        assertEquals(used, StoreLocation.inUse());
        assertFalse(Files.exists(elsewhere));
        assertTrue(said.get(said.size() - 1).contains("which is missing"), said.toString());
        assertTrue(StoreLocation.unavailable().contains("is missing"));
    }

    @Test
    void aMoveWaitsForTheNewFolderToExist() throws IOException {
        Path from = store(dir.resolve("old"));
        StoreLocation.record(from);
        Path shared = dir.resolve("unplugged/Backups");
        DragonBackupConfig.load().backupStore = shared.toString();
        StoreLocation.reset();
        List<String> said = new ArrayList<>();
        StoreMove.onServerStarted(null, said::add);
        assertFalse(StoreMove.isRunning());
        assertEquals(from, StoreLocation.inUse());
        assertTrue(Files.isRegularFile(from.resolve("World1/store.db")));
        assertFalse(Files.exists(dir.resolve("unplugged")));
        assertTrue(said.size() == 1 && said.get(0).contains(shared + " does not exist"), said.toString());
    }

    @Test
    void restoresKeepTheirStateInTheGameFolderWhereItsParentCannotBeWrittenTo() throws Exception {
        Path parent = Files.createDirectories(dir.resolve("home"));
        Path game = Files.createDirectories(parent.resolve("container"));
        String name = "dragonbackup_restore_state_container.json";
        assertEquals(parent, BackupProcess.restoreFolder(game));
        assertEquals(parent.resolve(name), BackupProcess.restoreStatePath(game));
        try (java.util.stream.Stream<Path> left = Files.list(parent)) {
            assertEquals(1, left.count(), "trying the folder left a file in it");
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(parent.toFile().setWritable(false) && !parent.resolve("x").toFile().mkdir(),
            "Windows, or an administrator: the folder can be written to all the same");
        try {
            Path inside = game.resolve(".dragonbackup-restore-sessions");
            assertEquals(inside, BackupProcess.restoreFolder(game));
            Files.createDirectories(inside);
            Files.write(inside.resolve(name), "{\"status\": \"swapped\"}".getBytes(StandardCharsets.UTF_8));
            assertEquals(inside.resolve(name), BackupProcess.restoreStatePath(game), "found again at the next start");
        } finally {
            assertTrue(parent.toFile().setWritable(true));
        }
    }

    @Test
    void startupWaitsWhileARestoreHelperHoldsItsLock() throws Exception {
        Path game = Files.createDirectories(dir.resolve("server"));
        Path state = dir.resolve("dragonbackup_restore_state_server.json");
        Files.write(state, "{\"status\": \"prepared\"}".getBytes(StandardCharsets.UTF_8));
        long t0 = System.nanoTime();
        BackupProcess.waitForRestoreHelper(game);  // no helper was started
        Path lock = BackupProcess.helperLock(state);
        Files.write(lock, new byte[0]);
        Files.setLastModifiedTime(lock, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 600_000L));
        BackupProcess.waitForRestoreHelper(game);  // started long ago, holds nothing: finished or died
        assertTrue(System.nanoTime() - t0 < 2_000_000_000L, "no wait without a helper");

        java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(lock, java.nio.file.StandardOpenOption.WRITE);
        java.nio.channels.FileLock held = channel.lock();
        Thread helper = new Thread(() -> {
            try {
                Thread.sleep(1500);
                Files.write(state, "{\"status\": \"swapped\"}".getBytes(StandardCharsets.UTF_8));
                held.release();
                channel.close();
            } catch (Exception ignored) {
            }
        });
        helper.start();
        long t1 = System.nanoTime();
        BackupProcess.waitForRestoreHelper(game);
        assertTrue(System.nanoTime() - t1 >= 1_000_000_000L, "waited for the helper");
        helper.join();
    }

    @Test
    void aRestoreStoppedBeforeItsSwapIsCancelledAtTheNextStart() throws Exception {
        Path game = Files.createDirectories(dir.resolve("server"));
        Path state = dir.resolve("dragonbackup_restore_state_server.json");
        for (String status : new String[]{"prepared", "prepared_chunks", "prepared_external_swap"}) {
            Files.write(state, ("{\"status\": \"" + status + "\", \"prepared_at\": \"2026-01-01T00:00:00Z\"}").getBytes(StandardCharsets.UTF_8));
            BackupProcess.waitForRestoreHelper(game);
            String after = new String(Files.readAllBytes(state), StandardCharsets.UTF_8);
            assertTrue(after.contains("\"swap_failed\"") && after.contains("swap_not_begun"), after);
        }
        // Prepared by this run (Bukkit's /reload loads the plugin again): still to be swapped as it exits.
        String own = "{\"status\": \"prepared\", \"prepared_at\": \"" + java.time.Instant.now() + "\"}";
        Files.write(state, own.getBytes(StandardCharsets.UTF_8));
        BackupProcess.waitForRestoreHelper(game);
        assertEquals(own, new String(Files.readAllBytes(state), StandardCharsets.UTF_8));
    }

    @Test
    void chatShowsPathsRelativeOrByTheirSetting() {
        String game = "/home/alex/packs/Pack";
        assertEquals("kept at dragon_backups/World1.", ChatPaths.replacePrefix("kept at " + game + "/dragon_backups/World1.", game, "", "the game folder"));
        assertEquals("in the game folder.", ChatPaths.replacePrefix("in " + game + ".", game, "", "the game folder"));
        assertEquals("at ../Pack__old_1", ChatPaths.replacePrefix("at /home/alex/packs/Pack__old_1", "/home/alex/packs", "..", ".."));
        assertEquals("/home/alexandra/x", ChatPaths.replacePrefix("/home/alexandra/x", "/home/alex", "~", "~"));
        assertEquals("<backupStore>\\World1 (C)", ChatPaths.replacePrefix("D:\\Backups\\Pack\\World1 (C)", "D:\\Backups\\Pack", "<backupStore>", "<backupStore>"));
        assertEquals("~/x", ChatPaths.replacePrefix("/home/alex/x", "/home/alex", "~", "~"));
    }
}
