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
import static org.junit.jupiter.api.Assertions.assertNull;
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
    void aCopiedOrMovedGameFolderKeepsToItsOwnBackups() throws IOException {
        Path original = Files.createDirectories(dir.resolve("games/Pack"));
        Path copy = Files.createDirectories(dir.resolve("games/Pack copy"));
        Path outside = Files.createDirectories(dir.resolve("backups/Pack"));
        // In the game folder: recorded relative to it, so each has its own.
        assertEquals(copy.resolve("dragonbackup"), StoreLocation.recorded("dragonbackup", original.toString(), copy));
        // Elsewhere: the original's while it exists, and the moved folder's once it does not.
        assertEquals(outside, StoreLocation.recorded(outside.toString(), original.toString(), original));
        assertNull(StoreLocation.recorded(outside.toString(), original.toString(), copy));
        assertEquals(outside, StoreLocation.recorded(outside.toString(), dir.resolve("games/gone").toString(), copy));
        // Records from before said neither: a full path in another folder is that one's.
        assertEquals(original.resolve("dragonbackup"), StoreLocation.recorded(original.resolve("dragonbackup").toString(), null, original));
        Files.createDirectories(original.resolve("dragonbackup"));
        assertNull(StoreLocation.recorded(original.resolve("dragonbackup").toString(), null, copy));
    }

    @Test
    void aBrokenConfigIsLeftAsItIsAndMovesNothing() throws Exception {
        Path file = DragonBackupConfig.getConfigFile();
        Files.createDirectories(file.getParent());
        for (String broken : new String[] {"", "{\"backupStore\": \"" , "{\"backupThreads\": \"many\"}", "[]"}) {
            Files.write(file, broken.getBytes(StandardCharsets.UTF_8));
            DragonBackupConfig.setModDirectory(dir.resolve("config"));  // as at a start
            DragonBackupConfig config = DragonBackupConfig.load();
            assertTrue(config.problem() != null, broken);
            config.storeLocationNoticeShown = true;
            config.save();
            assertEquals(broken, new String(Files.readAllBytes(file), StandardCharsets.UTF_8), "not saved over");
        }
        Path from = store(dir.resolve("in use"));
        StoreLocation.record(from);
        StoreMove.onServerStarted(new DragonBackupPermissionsTest.FakeServer(dir), message -> { });
        assertFalse(StoreMove.isRunning());
        assertEquals(from, StoreLocation.inUse());
    }

    @Test
    void aDamagedWorldSettingsFileIsSetAsideNotThrownEveryTick() throws Exception {
        DragonBackupPermissionsTest.FakeServer server = new DragonBackupPermissionsTest.FakeServer(dir);
        Files.createDirectories(server.worldRoot());
        Files.write(server.worldRoot().resolve("level.dat"), new byte[] {1});
        DragonBackupWorldSettings.forget();
        BackupScheduler.setSchedule(server, 7, 0);
        List<Path> files = new ArrayList<Path>();
        try (java.util.stream.Stream<Path> all = Files.walk(dir.resolve("config"))) {
            all.filter(p -> p.getFileName().toString().contains("world") && p.toString().endsWith(".json")).forEach(files::add);
        }
        assertEquals(1, files.size(), files.toString());
        Files.write(files.get(0), new byte[0]);
        DragonBackupWorldSettings.forget();
        assertTrue(DragonBackupWorldSettings.resolve(server).schedulerIntervalMinutes != 7 * 60, "the defaults");
        BackupScheduler.setSchedule(server, 3, 0);
        DragonBackupWorldSettings.forget();
        assertEquals(3 * 60, DragonBackupWorldSettings.resolve(server).schedulerIntervalMinutes);
        assertTrue(Files.exists(files.get(0).resolveSibling(files.get(0).getFileName() + ".damaged")));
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
    void restoresKeepTheirStateInTheGameFolder() throws Exception {
        Path parent = Files.createDirectories(dir.resolve("home"));
        Path game = Files.createDirectories(parent.resolve("server"));
        String name = "dragonbackup_restore_state_server.json";
        Path inside = game.resolve(".dragonbackup-restore-sessions");
        assertEquals(inside, BackupProcess.restoreFolder(game));
        assertEquals(inside.resolve(name), BackupProcess.restoreStatePath(game));
        // One an earlier version left beside the game folder, just before an update, is still settled.
        byte[] swapped = "{\"status\": \"swapped\"}".getBytes(StandardCharsets.UTF_8);
        Files.write(parent.resolve(name), swapped);
        assertEquals(parent.resolve(name), BackupProcess.restoreStatePath(game));
        Files.createDirectories(inside);
        Files.write(inside.resolve(name), swapped);
        assertEquals(inside.resolve(name), BackupProcess.restoreStatePath(game), "the newer one");
    }

    @Test
    void startupWaitsWhileARestoreHelperHoldsItsLock() throws Exception {
        Path game = Files.createDirectories(dir.resolve("server"));
        Path state = BackupProcess.restoreStatePath(game);
        Files.createDirectories(state.getParent());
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
    void aHelperThatMissedTheGamesExitDoesNotKeepTheNextStartWaiting() throws Exception {
        Path game = Files.createDirectories(dir.resolve("server"));
        Path state = BackupProcess.restoreStatePath(game);
        Files.createDirectories(state.getParent());
        String prepared = "{\"status\": \"prepared_external_swap\", \"prepared_at\": \"2026-01-01T00:00:00Z\"}";
        Files.write(state, prepared.getBytes(StandardCharsets.UTF_8));
        java.nio.file.StandardOpenOption create = java.nio.file.StandardOpenOption.CREATE, write = java.nio.file.StandardOpenOption.WRITE;
        long stuckMs = BackupProcess.helperStuckMs;
        BackupProcess.helperStuckMs = 500L;
        try (java.nio.channels.FileChannel helper = java.nio.channels.FileChannel.open(BackupProcess.helperLock(state), create, write);
                java.nio.channels.FileChannel lastRun = java.nio.channels.FileChannel.open(BackupProcess.gameLock(state), create, write)) {
            helper.lock();
            java.nio.channels.FileLock running = lastRun.lock();
            Thread start = new Thread(() -> BackupProcess.waitForRestoreHelper(game));
            start.start();
            start.join(2500L);
            assertTrue(start.isAlive(), "the last run has not ended: waited for");
            assertEquals(prepared, new String(Files.readAllBytes(state), StandardCharsets.UTF_8));
            running.release();
            start.join(10_000L);
            assertFalse(start.isAlive(), "a helper that hangs is given up on");
            String after = new String(Files.readAllBytes(state), StandardCharsets.UTF_8);
            assertTrue(after.contains("\"swap_failed\"") && after.contains("swap_not_begun"), after);
        } finally {
            BackupProcess.helperStuckMs = stuckMs;
        }
    }

    @Test
    void aSwapThatHasBegunIsWaitedForHoweverLongItTakes() throws Exception {
        Path game = Files.createDirectories(dir.resolve("server"));
        Path state = BackupProcess.restoreStatePath(game);
        Files.createDirectories(state.getParent());
        long stuckMs = BackupProcess.helperStuckMs, waitMs = BackupProcess.helperWaitMs;
        BackupProcess.helperWaitMs = 500L;
        try (java.nio.channels.FileChannel helper = java.nio.channels.FileChannel.open(BackupProcess.helperLock(state),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            java.nio.channels.FileLock held = helper.lock();
            // Not begun, the last run still going: given up on in the end.
            Files.write(state, "{\"status\": \"prepared\", \"prepared_at\": \"2026-01-01T00:00:00Z\"}".getBytes(StandardCharsets.UTF_8));
            BackupProcess.waitForRestoreHelper(game);
            String after = new String(Files.readAllBytes(state), StandardCharsets.UTF_8);
            assertTrue(after.contains("\"swap_failed\"") && after.contains("swap_not_begun"), after);

            BackupProcess.helperStuckMs = 500L;
            String swapping = "{\"status\": \"swapping\", \"prepared_at\": \"2026-01-01T00:00:00Z\"}";
            Files.write(state, swapping.getBytes(StandardCharsets.UTF_8));
            Thread start = new Thread(() -> BackupProcess.waitForRestoreHelper(game));
            start.start();
            start.join(3000L);
            assertTrue(start.isAlive(), "the game started while the restore was swapped in");
            assertEquals(swapping, new String(Files.readAllBytes(state), StandardCharsets.UTF_8));
            Files.write(state, "{\"status\": \"swapped\"}".getBytes(StandardCharsets.UTF_8));
            held.release();
            start.join(10_000L);
            assertFalse(start.isAlive(), "done, and still waited for");
        } finally {
            BackupProcess.helperStuckMs = stuckMs;
            BackupProcess.helperWaitMs = waitMs;
        }
    }

    @Test
    void aRestoreStoppedBeforeItsSwapIsCancelledAtTheNextStart() throws Exception {
        Path game = Files.createDirectories(dir.resolve("server"));
        Path state = BackupProcess.restoreStatePath(game);
        Files.createDirectories(state.getParent());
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

    /** Settings and rule files as test builds before 2026-12-31 named them go on under their names now. */
    @Test
    void settingsAndRuleFilesOfTestBuildsAreRenamed(@TempDir Path dir) throws Exception {
        Path mod = dir.resolve("dragonbackup");
        Files.createDirectories(mod.resolve("rules"));
        Files.write(mod.resolve("dragonbackup.json"),
            "{\"backupEnvironment\": false, \"backupAllWorldsBeforeEnvironmentRestore\": false, \"storeCheckEvery\": 12}".getBytes("UTF-8"));
        Files.write(mod.resolve("rules/environment-backup.txt"), "?my-secret.txt\n".getBytes("UTF-8"));
        DragonBackupConfig.setModDirectory(mod);
        DragonBackupConfig config = DragonBackupConfig.load();
        assertTrue(config.problem() == null, String.valueOf(config.problem()));
        assertTrue(!config.backupGameFolder && !config.backupAllWorldsBeforeGameFolderRestore && config.storeCheckEvery == 12);
        String saved = new String(Files.readAllBytes(mod.resolve("dragonbackup.json")), "UTF-8");
        assertTrue(saved.contains("backupGameFolder") && !saved.contains("nvironment"), saved);
        assertEquals("?my-secret.txt\n", new String(Files.readAllBytes(mod.resolve("rules/gamefolder-backup.txt")), "UTF-8"));
        assertTrue(!Files.exists(mod.resolve("rules/environment-backup.txt")) && Files.exists(mod.resolve("rules/gamefolder-restore.txt")));
    }
}
