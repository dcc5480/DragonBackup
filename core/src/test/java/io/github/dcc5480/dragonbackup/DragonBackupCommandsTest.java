package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.DragonBackupPermissionsTest.FakeSender;
import io.github.dcc5480.dragonbackup.DragonBackupPermissionsTest.FakeServer;
import io.github.dcc5480.dragonbackup.platform.Position;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** /dragonbackup's paged output, cancel and the messages for a world without backups (mod-common, no Minecraft). */
class DragonBackupCommandsTest {
    @TempDir
    Path dir;
    private FakeServer server;

    /** Space estimates and lookups go on in threads of their own, which must not write into a folder being deleted. */
    @AfterEach
    void waitForBackgroundThreads() throws InterruptedException {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().startsWith("DragonBackup-")) {
                t.join(10000);
            }
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        DragonBackupConfig.setModDirectory(dir.resolve("dragonbackup"));
        server = new FakeServer(dir);
        Files.createDirectories(server.worldRoot());
        Files.write(server.worldRoot().resolve("level.dat"), new byte[] {1});
        DragonBackupCommands.forgetPendingConfirmations();
    }

    @Test
    void restoreOutsideLinksTakesThreeModesAndTrueOrFalse() {
        DragonBackupConfig cfg = new DragonBackupConfig();
        assertEquals("off", cfg.outsideLinksMode());
        String[][] cases = {{"ignore", "ignore"}, {" ON ", "on"}, {"true", "on"}, {"false", "off"}, {"yes", "off"}, {null, "off"}};
        for (String[] c : cases) {
            cfg.restoreOutsideLinks = c[0];
            assertEquals(c[1], cfg.outsideLinksMode(), String.valueOf(c[0]));
        }
        // A boolean from a config written before the modes is read as a string.
        DragonBackupConfig old = new com.google.gson.Gson().fromJson("{\"restoreOutsideLinks\": true}", DragonBackupConfig.class);
        assertEquals("on", old.outsideLinksMode());
    }

    @Test
    void chatRowsFollowTheGamesWrapping() {
        assertEquals(1, ChatPages.rows("§e/dragonbackup status"));
        assertEquals(1, ChatPages.rows(repeat('a', ChatPages.ROW_CHARS)));
        assertEquals(2, ChatPages.rows(repeat('a', ChatPages.ROW_CHARS + 1)));
        // Wrapping is at spaces: two words that do not fit together take two rows.
        assertEquals(2, ChatPages.rows(repeat('a', 30) + " " + repeat('b', 30)));
        assertEquals(1, ChatPages.rows(""));
    }

    @Test
    void listPagesHoldEverySnapshotOnceAndFitTheClosedChat() {
        for (int count : new int[] {1, 9, 10, 16, 17, 100, 1000, 20000}) {
            List<Integer> versions = new ArrayList<Integer>();
            for (int v = count - 1; v >= 0; v--) {
                versions.add(v);
            }
            List<Integer> seen = new ArrayList<Integer>();
            String title = "Game folder backups (UTC)";
            String command = "/dragonbackup list gamefolder";
            int size = ChatPages.pageSize(count, title, command);
            int pages = ChatPages.pageCount(count, size);
            for (int page = 1; page <= pages; page++) {
                List<Integer> shown = ChatPages.pageOf(versions, size, page);
                String header = ChatPages.header(title, page, pages, command);
                assertTrue(shown.size() + ChatPages.rows(header) <= ChatPages.ROWS, count + " snapshots, page " + page);
                seen.addAll(shown);
            }
            assertEquals(versions, seen, count + " snapshots");
            assertEquals(ChatPages.pageOf(versions, size, pages), ChatPages.pageOf(versions, size, pages + 5), "past the last page: the last");
        }
    }

    @Test
    void listShowsTheNameAndCutsALongOneToOneRow() {
        String line = "{'version': %d, 'snapshot_kind': 'world', 'created_at': '2026-12-01T10:11:12.5Z', 'name': '%s', 'note': 'before the raid'}";
        List<BackupProcess.SnapshotListEntry> entries = BackupProcess.parseSnapshotList(("[" + String.format(line, 3, "Manual backup") + ","
            + String.format(line, 4, "an imported world, named after a zip with a long file name")
            + ", {'version': 5, 'error': 'damaged'}]").replace('\'', '"'), "world");
        assertEquals("§a#5  §ccannot be read: damaged", DragonBackupCommands.listLine(entries.get(0)));
        String longName = DragonBackupCommands.listLine(entries.get(1));
        assertTrue(longName.endsWith("§fan imported world, named after a zip with a long file name"), longName);
        assertEquals(1, ChatPages.rows(ChatPages.oneRow(longName)));
        assertTrue(ChatPages.oneRow(longName).endsWith("…") && ChatPages.oneRow(longName).contains("an imported"), ChatPages.oneRow(longName));
        String usual = DragonBackupCommands.listLine(entries.get(2));
        assertTrue(usual.contains("#3  ") && usual.endsWith("§fManual backup"), usual);
        assertEquals(usual, ChatPages.oneRow(usual));
        // A character of two halves is not cut in the middle.
        String dragons = new String(new char[40]).replace("\0", "\uD83D\uDC09");
        assertFalse(Character.isHighSurrogate(ChatPages.oneRow("a" + dragons).charAt(ChatPages.oneRow("a" + dragons).length() - 2)));
        // A damaged snapshot is not offered for a restore, in either store.
        assertTrue(DragonBackupCommands.unrestorable(entries.get(0)).contains("damaged"));
        assertNull(DragonBackupCommands.unrestorable(entries.get(2)));
        assertEquals(1, BackupProcess.parseSnapshotList("[{\"version\": 5, \"error\": \"damaged\"}]", "environment").size());
    }

    @Test
    void snapshotNumbersComeFromTheFileNames() throws Exception {
        Path store = dir.resolve("numbers");
        assertEquals(java.util.Collections.emptyList(), BackupProcess.snapshotNumbers(store));
        Path snapshots = Files.createDirectories(store.resolve("snapshots/payloads")).getParent();
        for (String name : new String[] {"2026-12-01T10-11-12Z_2.json", "2026-12-01T10-11-12Z_10.json", "2026-12-01T10-11-12Z_9.json",
            "2026-12-01T10-11-12Z_11.json.tmp", "notes.json", "a_b.json"}) {
            Files.write(snapshots.resolve(name), new byte[0]);
        }
        assertEquals(java.util.Collections.emptyList(), BackupProcess.snapshotNumbers(store), "no database");
        Files.write(store.resolve("store.db"), new byte[0]);
        assertEquals(Arrays.asList(10, 9, 2), BackupProcess.snapshotNumbers(store));
    }

    @Test
    void everyHelpPageFitsTheClosedChat() {
        FakeSender owner = FakeSender.player("Owner", 4);
        owner.host = true;
        server.singleplayer = true;
        List<String> seen = new ArrayList<String>();
        int pages = 1;
        for (int page = 1; page <= pages; page++) {
            owner.messages.clear();
            assertEquals(1, DragonBackupCommands.execute(server, owner, new String[] {"help", String.valueOf(page)}));
            int rows = 0;
            for (String line : owner.messages) {
                rows += ChatPages.rows(line);
            }
            assertTrue(rows <= ChatPages.ROWS, "page " + page + " takes " + rows + " rows: " + owner.messages);
            String header = owner.messages.get(0);
            if (page == 1) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\((\\d+)/(\\d+)").matcher(header);
                assertTrue(m.find(), header);
                pages = Integer.parseInt(m.group(2));
            }
            seen.addAll(owner.messages.subList(1, owner.messages.size()));
        }
        assertTrue(pages > 1);
        FakeSender console = FakeSender.console();
        DragonBackupCommands.execute(server, console, new String[] {"help"});
        assertEquals(console.messages.subList(1, console.messages.size()), seen, "the pages together are the whole help");
    }

    @Test
    void everyCommandHasHelpThatFitsTheClosedChat() {
        FakeSender owner = FakeSender.player("Owner", 4);
        owner.host = true;
        server.singleplayer = true;
        for (String command : DragonBackupCommands.subcommands()) {
            owner.messages.clear();
            assertEquals(1, DragonBackupCommands.execute(server, owner, new String[] {"help", command}), command + ": " + owner.messages);
            List<String> byHelp = new ArrayList<String>(owner.messages);
            int rows = 0;
            for (String line : byHelp) {
                rows += ChatPages.rows(line);
            }
            assertTrue(rows <= ChatPages.ROWS, command + " help takes " + rows + " rows: " + byHelp);
            owner.messages.clear();
            assertEquals(1, DragonBackupCommands.execute(server, owner, new String[] {command, "help"}));
            assertEquals(byHelp, owner.messages, command + " help and help " + command);
        }
        // A level-0 player may read the help of commands they cannot run; start help starts nothing.
        server.singleplayer = false;
        FakeSender guest = FakeSender.player("Guest", 2);  // op level 2: Dragon Backup level 0
        assertEquals(1, DragonBackupCommands.execute(server, guest, new String[] {"start", "help"}));
        assertTrue(guest.messages.get(0).contains("/dragonbackup start"), guest.messages.toString());
        assertNull(BackupProcess.running());
        // Longer, it is a note beginning with "help": a backup, which needs its level.
        guest.messages.clear();
        assertEquals(0, DragonBackupCommands.execute(server, guest, new String[] {"start", "help", "me", "now"}));
        assertNull(BackupProcess.running());
        assertEquals(0, DragonBackupCommands.execute(server, guest, new String[] {"help", "nonsense"}));
        assertTrue(guest.last().contains("There is no /dragonbackup nonsense"), guest.last());
    }

    @Test
    void cancelDropsAStartAllWaitingForConfirmation() {
        FakeSender owner = FakeSender.console();
        assertEquals(1, DragonBackupCommands.execute(server, owner, new String[] {"start", "all"}));
        // (The space estimates may come after it, from their own thread.)
        assertEquals(1, owner.messages.stream().filter(m -> m.contains("/dragonbackup cancel: don't")).count(), owner.messages.toString());
        assertEquals(1, DragonBackupCommands.execute(server, owner, new String[] {"cancel"}));
        assertTrue(owner.messages.stream().anyMatch(m -> m.contains("Cancelled the backup of every world")), owner.messages.toString());
        // The next start all asks again rather than starting.
        assertEquals(1, DragonBackupCommands.execute(server, owner, new String[] {"start", "all"}));
        assertEquals(2, owner.messages.stream().filter(m -> m.contains("again within 60s")).count(), owner.messages.toString());
        assertNull(BackupProcess.running());
    }

    @Test
    void aConfirmRightAfterTheRequestWaitsForItsCheck() throws Exception {
        FakeSender owner = FakeSender.console();
        assertEquals(1, DragonBackupCommands.execute(server, owner, new String[] {"restore", "3"}));
        // The snapshot is still being looked up: the confirm waits for that instead of
        // finding nothing to confirm (here the world has no backups, so it then finds none).
        // A fast machine may have finished the lookup already (CI, 2026-11-19): 0 then, and
        // the messages come in the same order.
        int confirmed = DragonBackupCommands.execute(server, owner, new String[] {"restore", "confirm"});
        assertTrue(confirmed == 1 || confirmed == 0, String.valueOf(confirmed));
        long deadline = System.currentTimeMillis() + 10000;
        while (!owner.last().contains("No restore is waiting") && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        int missing = -1;
        int none = -1;
        for (int i = 0; i < owner.messages.size(); i++) {
            missing = owner.messages.get(i).contains("No backups of this world") && missing < 0 ? i : missing;
            none = owner.messages.get(i).contains("No restore is waiting") ? i : none;
        }
        assertTrue(missing >= 0 && none > missing, owner.messages.toString());
    }

    @Test
    void cancelWithNothingRunning() {
        FakeSender owner = FakeSender.console();
        assertEquals(0, DragonBackupCommands.execute(server, owner, new String[] {"cancel"}));
        assertTrue(owner.last().contains("Nothing to cancel"), owner.last());
        assertEquals(0, DragonBackupCommands.execute(server, owner, new String[] {"restore", "cancel"}));
        assertTrue(owner.last().contains("No restore is running"), owner.last());
    }

    @Test
    void aWorldWithoutBackupsSaysSo() throws Exception {
        FakeSender owner = FakeSender.console();
        for (String[] command : Arrays.asList(new String[] {"list"}, new String[] {"info", "latest"}, new String[] {"restore", "3"},
                new String[] {"note", "2", "x"}, new String[] {"restore", "chunks", "1"})) {
            owner.messages.clear();
            assertEquals(1, DragonBackupCommands.execute(server, owner, command), String.join(" ", command) + ": " + owner.messages);
            long deadline = System.currentTimeMillis() + 10000;
            while (!owner.last().contains("No backups of this world") && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(owner.last().contains("No backups of this world have been made yet"), String.join(" ", command) + ": " + owner.messages);
        }
    }

    @Test
    void chunkRangesShowTheWholeChunksTheyCover() {
        BackupProcess.ChunkRestoreRequest range = new BackupProcess.ChunkRestoreRequest(-1, -200, -200, 150, 120, "overworld", false);
        BackupProcess.ChunkRestoreRequest swapped = new BackupProcess.ChunkRestoreRequest(-1, 150, 120, -200, -200, "overworld", false);
        assertEquals("blocks -208,-208 to 159,127 (483 chunks) of overworld", range.describe());
        assertEquals(range.describe(), swapped.describe());
        assertTrue(range.roundingNote().contains("round out"));
        assertNull(new BackupProcess.ChunkRestoreRequest(-1, 16, -32, 31, -1, "overworld", false).roundingNote());
    }

    @Test
    void cornersAreMarkedWhereThePlayerStands() throws Exception {
        FakeSender host = FakeSender.player("Host", 4);
        host.host = true;
        server.singleplayer = true;
        assertEquals(0, DragonBackupCommands.execute(server, host, new String[] {"mark"}));
        assertTrue(host.last().contains("No first corner is marked"), host.last());

        // The command marks the first corner; run again elsewhere, it moves it.
        host.position = new Position(900, 70, 900, "minecraft:the_nether");
        assertEquals(1, DragonBackupCommands.execute(server, host, new String[] {"start", "chunks", "mark"}));
        host.position = new Position(40, 70, 30, "minecraft:overworld");
        host.messages.clear();
        assertEquals(1, DragonBackupCommands.execute(server, host, new String[] {"restore", "chunks", "4", "mark", "the", "note"}));
        assertTrue(host.messages.get(0).contains("First corner: 40, 30 in overworld"), host.messages.toString());
        host.position = new Position(-3, 64, -20, "minecraft:the_nether");
        assertEquals(0, DragonBackupCommands.execute(server, host, new String[] {"mark"}));
        assertTrue(host.last().contains("mark the second corner in overworld"), host.last());
        host.position = new Position(-3, 64, -20, "minecraft:overworld");
        assertEquals(1, DragonBackupCommands.execute(server, host, new String[] {"mark"}));
        // The second corner runs restore chunks 4 40 30 -3 -20 minecraft:overworld the note.
        assertTrue(host.messages.stream().anyMatch(m -> m.contains("Checking blocks -16,-32 to 47,31 (16 chunks) of minecraft:overworld")),
            host.messages.toString());
        long deadline = System.currentTimeMillis() + 10000;
        while (!host.last().contains("No backups of this world") && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(host.last().contains("No backups of this world"), host.last());
        // The corners were used up.
        assertEquals(0, DragonBackupCommands.execute(server, host, new String[] {"mark"}));
    }

    @Test
    void cancelStopsMarking() {
        FakeSender host = FakeSender.player("Host", 4);
        host.host = true;
        server.singleplayer = true;
        assertEquals(1, DragonBackupCommands.execute(server, host, new String[] {"start", "chunks", "mark"}));
        assertEquals(1, DragonBackupCommands.execute(server, host, new String[] {"cancel"}));
        assertTrue(host.last().contains("Stopped marking corners"), host.last());
        assertEquals(0, DragonBackupCommands.execute(server, host, new String[] {"mark"}));
        assertEquals(0, DragonBackupCommands.execute(server, FakeSender.console(), new String[] {"start", "chunks", "mark"}));
    }

    private static String repeat(char c, int n) {
        char[] chars = new char[n];
        Arrays.fill(chars, c);
        return new String(chars);
    }
}
