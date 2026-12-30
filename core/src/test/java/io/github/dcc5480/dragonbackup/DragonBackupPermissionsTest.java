package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.Position;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Dragon Backup permission levels, dragonbackup-ops.json and /dragonbackup op and deop (mod-common, no Minecraft). */
class DragonBackupPermissionsTest {
    @TempDir
    Path dir;
    private FakeServer server;

    @BeforeEach
    void setUp() {
        DragonBackupConfig.setModDirectory(dir.resolve("dragonbackup"));
        server = new FakeServer(dir);
    }

    @Test
    void opLevelsMapToDragonBackupLevels() {
        assertEquals(-1, DragonBackupPermissions.fromOpLevel(0));
        assertEquals(-1, DragonBackupPermissions.fromOpLevel(1));
        assertEquals(0, DragonBackupPermissions.fromOpLevel(2));
        assertEquals(2, DragonBackupPermissions.fromOpLevel(3));
        assertEquals(4, DragonBackupPermissions.fromOpLevel(4));
        // A level includes those below it; above 4, only dragonbackup-ops.json gives it.
        DragonBackupConfig.load().minecraftOpLevels = new int[] {3, 0, 2, 4, 5};
        assertEquals(-1, DragonBackupPermissions.fromOpLevel(2));
        assertEquals(2, DragonBackupPermissions.fromOpLevel(3));
        assertEquals(3, DragonBackupPermissions.fromOpLevel(4));
        // -1 or 5: no op level reaches that level, nor those above it.
        DragonBackupConfig.load().minecraftOpLevels = new int[] {2, 3, 3, 4, -1};
        assertEquals(3, DragonBackupPermissions.fromOpLevel(4));
        DragonBackupConfig.load().minecraftOpLevels = new int[] {2, -1, 3, 4, 4};
        assertEquals(0, DragonBackupPermissions.fromOpLevel(4));
        DragonBackupConfig.load().minecraftOpLevels = new int[] {5, 5, 5, 5, 5};
        assertEquals(-1, DragonBackupPermissions.fromOpLevel(4));
        DragonBackupConfig.load().minecraftOpLevels = new int[] {1};  // malformed: defaults
        assertEquals(0, DragonBackupPermissions.fromOpLevel(2));
    }

    @Test
    void consoleAndHostHaveEveryLevelAndHardcoreHasNone() {
        assertEquals(DragonBackupPermissions.OWNER, DragonBackupPermissions.level(server, FakeSender.console()));
        server.singleplayer = true;
        FakeSender host = FakeSender.player("Host", 0);
        host.host = true;
        assertEquals(DragonBackupPermissions.OWNER, DragonBackupPermissions.level(server, host));
        assertEquals(-1, DragonBackupPermissions.level(server, FakeSender.player("Guest", 0)));
        assertEquals(0, DragonBackupPermissions.level(server, FakeSender.player("Cheater", 4)),
            "a LAN guest with cheats allowed gets lanGuestLevel, not op level 4's mapping");
        DragonBackupConfig.load().lanGuestLevel = -1;
        assertEquals(-1, DragonBackupPermissions.level(server, FakeSender.player("Cheater", 4)));
        DragonBackupConfig.load().lanGuestLevel = 0;
        server.hardcore = true;
        assertEquals(-1, DragonBackupPermissions.level(server, host));
    }

    @Test
    void opsFileOverridesOpLevelBothWays() throws Exception {
        FakeSender op = FakeSender.player("Op", 4);
        FakeSender visitor = FakeSender.player("Visitor", 0);
        Files.createDirectories(DragonBackupPermissions.opsFile(server).getParent());
        Files.write(DragonBackupPermissions.opsFile(server), ("[{\"uuid\": \"" + op.uuid + "\", \"name\": \"Op\", \"level\": -1},"
            + " {\"name\": \"visitor\", \"level\": 1}]").getBytes(StandardCharsets.UTF_8));
        assertEquals(-1, DragonBackupPermissions.level(server, op));
        assertEquals(1, DragonBackupPermissions.level(server, visitor), "an entry without a UUID matches by name");
        FakeSender sameName = FakeSender.player("Op", 4);  // another account that took the name
        assertEquals(4, DragonBackupPermissions.level(server, sameName));
        // An unreadable file must not hand back what it took away.
        Files.write(DragonBackupPermissions.opsFile(server), "[{".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(DragonBackupPermissions.opsFile(server), java.nio.file.attribute.FileTime.fromMillis(1000L));
        assertEquals(-1, DragonBackupPermissions.level(server, sameName));
        assertEquals(DragonBackupPermissions.OWNER, DragonBackupPermissions.level(server, FakeSender.console()));
    }

    @Test
    void anUnreadableOpsFileIsNotWrittenOver() throws Exception {
        Path file = DragonBackupPermissions.opsFile(server);
        Files.createDirectories(file.getParent());
        Files.write(file, "[{".getBytes(StandardCharsets.UTF_8));
        FakeSender player = server.join(FakeSender.player("Someone", 2));
        assertEquals(0, DragonBackupCommands.execute(server, FakeSender.console(), new String[] {"op", player.name, "1"}));
        assertEquals("[{", new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    @Test
    void whoIsOfferedTheCommandByOpLevelAlone() throws Exception {
        assertFalse(DragonBackupPermissions.offered(server, level -> level <= 0), "a player");
        assertFalse(DragonBackupPermissions.offered(server, level -> level <= 1));
        assertTrue(DragonBackupPermissions.offered(server, level -> level <= 2), "level 0 needs op level 2");
        DragonBackupConfig.load().minecraftOpLevels = new int[] {-1, -1, -1, -1, -1};
        assertFalse(DragonBackupPermissions.offered(server, level -> level <= 3));
        assertTrue(DragonBackupPermissions.offered(server, level -> true), "the console, whatever the settings");
        Files.createDirectories(DragonBackupPermissions.opsFile(server).getParent());
        Files.write(DragonBackupPermissions.opsFile(server), "[{\"name\": \"Op\", \"level\": -1}]".getBytes(StandardCharsets.UTF_8));
        assertFalse(DragonBackupPermissions.offered(server, level -> false), "a level taken away gives nobody one");
        Files.write(DragonBackupPermissions.opsFile(server), "[{\"name\": \"Alex\", \"level\": 0}]".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(DragonBackupPermissions.opsFile(server), java.nio.file.attribute.FileTime.fromMillis(1000L));
        assertTrue(DragonBackupPermissions.offered(server, level -> false), "someone has a level of their own");
        server.singleplayer = true;
        assertTrue(DragonBackupPermissions.offered(server, level -> false), "a host needs no op level");
    }

    @Test
    void commandsNeedTheirLevel() {
        FakeSender helper = FakeSender.player("Helper", 3);  // level 2
        assertEquals(0, DragonBackupCommands.execute(server, helper, new String[] {"restore", "5"}));
        assertTrue(helper.last().contains("level 4"), helper.messages.toString());
        assertEquals(0, DragonBackupCommands.execute(server, helper, new String[] {"prune", "orphaned", "all"}));
        assertEquals(0, DragonBackupCommands.execute(server, helper, new String[] {"restore", "chunks", "5", "0", "0", "15", "15"}));
        assertTrue(helper.last().contains("level 3"), helper.messages.toString());
        FakeSender none = FakeSender.player("None", 0);
        assertFalse(DragonBackupCommands.canUse(server, none));
        assertEquals(0, DragonBackupCommands.execute(server, none, new String[] {"status"}));
        assertEquals(3, DragonBackupCommands.requiredLevel(new String[] {"restore", "chunks", "1"}));
        assertEquals(0, DragonBackupCommands.requiredLevel(new String[] {"schedule"}));
        assertEquals(3, DragonBackupCommands.requiredLevel(new String[] {"schedule", "off"}));
        assertEquals(3, DragonBackupCommands.requiredLevel(new String[] {"schedule", "6"}));
        assertEquals(0, DragonBackupCommands.requiredLevel(new String[] {"quiet"}));
        assertEquals(3, DragonBackupCommands.requiredLevel(new String[] {"quiet", "on"}));
        assertEquals(0, DragonBackupCommands.requiredLevel(new String[] {"progress", "on"}));
    }

    @Test
    void quietScheduledBackupsNeedLevelThree() {
        DragonBackupConfig.load().quietScheduledBackups = false;
        FakeSender helper = FakeSender.player("Helper", 3);  // level 2: backups, not the schedule
        assertEquals(0, DragonBackupCommands.execute(server, helper, new String[] {"quiet", "on"}));
        assertTrue(helper.last().contains("level 3"), helper.messages.toString());
        assertFalse(DragonBackupConfig.load().quietScheduledBackups);
        assertEquals(0, DragonBackupCommands.execute(server, helper, new String[] {"schedule", "6"}));
        FakeSender admin = FakeSender.player("Admin", 4);  // level 4
        assertEquals(1, DragonBackupCommands.execute(server, admin, new String[] {"quiet", "on"}));
        assertTrue(DragonBackupConfig.load().quietScheduledBackups);
        assertEquals(1, DragonBackupCommands.execute(server, helper, new String[] {"quiet"}));
        assertTrue(helper.last().contains("quiet"), helper.messages.toString());
        assertEquals(1, DragonBackupCommands.execute(server, admin, new String[] {"quiet", "off"}));
        assertFalse(DragonBackupConfig.load().quietScheduledBackups);
    }

    @Test
    void eachPlayerChoosesTheirProgressBar() {
        FakeSender viewer = FakeSender.player("Viewer", 2);  // level 0
        assertTrue(DragonBackupPlayers.showsProgress(viewer, true), "restores show a bar by default");
        assertFalse(DragonBackupPlayers.showsProgress(viewer, false), "backups do not");
        assertEquals(1, DragonBackupCommands.execute(server, viewer, new String[] {"progress", "on"}));
        assertTrue(DragonBackupPlayers.showsProgress(viewer, false));
        assertEquals(1, DragonBackupCommands.execute(server, viewer, new String[] {"progress", "off"}));
        assertFalse(DragonBackupPlayers.showsProgress(viewer, true));
        assertTrue(Files.isRegularFile(DragonBackupPlayers.file()));
        FakeSender other = FakeSender.player("Other", 2);
        assertTrue(DragonBackupPlayers.showsProgress(other, true), "a choice is the player's own");
        assertEquals(0, DragonBackupCommands.execute(server, FakeSender.console(), new String[] {"progress", "on"}));
        assertEquals(0, DragonBackupCommands.execute(server, viewer, new String[] {"progress", "maybe"}));
    }

    @Test
    void chunkRangeLimitsApplyBelowTheFullLevel() {
        FakeSender sender = FakeSender.player("Builder", 0);
        assertTrue(DragonBackupCommands.withinChunkLimit(sender, 3, 32, 1, true));
        assertFalse(DragonBackupCommands.withinChunkLimit(sender, 3, 33, 1, true));
        assertTrue(DragonBackupCommands.withinChunkLimit(sender, 4, 1000, 1000, true));
        assertFalse(DragonBackupCommands.withinChunkLimit(sender, 1, 1, 40, false));
        assertTrue(DragonBackupCommands.withinChunkLimit(sender, 2, 1, 40, false));
        DragonBackupConfig.load().chunkRangeRestoreLimit = -1;
        assertTrue(DragonBackupCommands.withinChunkLimit(sender, 3, 1000, 1000, true));
    }

    @Test
    void opAndDeopFollowTheOneBelowRule() {
        FakeSender alex = server.join(FakeSender.player("Alex", 0));
        FakeSender sam = server.join(FakeSender.player("Sam", 0));
        FakeSender admin = server.join(FakeSender.player("Admin", 4));  // level 4 by op level
        FakeSender console = FakeSender.console();

        assertEquals(1, DragonBackupCommands.execute(server, console, new String[] {"op", "alex", "3"}));
        assertEquals(3, DragonBackupPermissions.level(server, alex));
        assertTrue(alex.last().contains("level to 3"), alex.messages.toString());
        assertEquals(1, alex.refreshes, "the client gets its command list again");

        // Level 3 may give up to 2, not 3, and may not touch level 3 or 4 players.
        assertEquals(1, DragonBackupCommands.execute(server, alex, new String[] {"op", "Sam"}));
        assertEquals(2, DragonBackupPermissions.level(server, sam));
        assertEquals(0, DragonBackupCommands.execute(server, alex, new String[] {"op", "Sam", "3"}));
        assertEquals(0, DragonBackupCommands.execute(server, alex, new String[] {"deop", "Admin"}));
        assertEquals(4, DragonBackupPermissions.level(server, admin));
        assertEquals(1, DragonBackupCommands.execute(server, alex, new String[] {"deop", "Sam", "0"}));
        assertEquals(0, DragonBackupPermissions.level(server, sam));
        assertEquals(0, DragonBackupCommands.execute(server, alex, new String[] {"deop", "Sam", "1"}), "deop only lowers");

        // Level 4 (from op level) may not give or take level 4: the console may.
        assertEquals(0, DragonBackupCommands.execute(server, admin, new String[] {"op", "Sam", "4"}));
        assertEquals(1, DragonBackupCommands.execute(server, admin, new String[] {"deop", "Alex"}));
        assertEquals(-1, DragonBackupPermissions.level(server, alex));
        assertEquals(1, DragonBackupCommands.execute(server, console, new String[] {"deop", "Admin"}));
        assertEquals(-1, DragonBackupPermissions.level(server, admin), "an op can be shut out");
        assertEquals(1, DragonBackupCommands.execute(server, console, new String[] {"op", "Admin", "default"}));
        assertEquals(4, DragonBackupPermissions.level(server, admin), "default: the op level decides again");
        assertEquals(0, DragonBackupCommands.execute(server, alex, new String[] {"op", "Admin", "default"}));
        assertEquals(1, DragonBackupCommands.execute(server, console, new String[] {"deop", "Admin", "1"}));
        assertEquals(1, DragonBackupCommands.execute(server, console, new String[] {"deop", "Admin", "default"}));
        assertEquals(4, DragonBackupPermissions.level(server, admin), "deop default does what op default does");

        // Offline players: only those already listed can be changed.
        server.online.remove(sam);
        assertEquals(1, DragonBackupCommands.execute(server, console, new String[] {"op", "Sam", "2"}));
        assertEquals(0, DragonBackupCommands.execute(server, console, new String[] {"op", "Nobody"}));
        assertEquals(1, DragonBackupCommands.execute(server, console, new String[] {"op", "list"}));
    }

    @Test
    void singleplayerHostCanGiveLevelFourButNotBeChanged() {
        server.singleplayer = true;
        FakeSender host = server.join(FakeSender.player("Host", 4));
        host.host = true;
        FakeSender guest = server.join(FakeSender.player("Guest", 0));
        assertEquals(1, DragonBackupCommands.execute(server, host, new String[] {"op", "Guest", "4"}));
        assertEquals(4, DragonBackupPermissions.level(server, guest));
        assertEquals(0, DragonBackupCommands.execute(server, guest, new String[] {"deop", "Host"}));
        assertEquals(DragonBackupPermissions.OWNER, DragonBackupPermissions.level(server, host));
        // Back to the default: the LAN guest level (Guest has no cheats here), not op level 0's mapping.
        FakeSender cheater = server.join(FakeSender.player("Cheater", 4));
        assertEquals(1, DragonBackupCommands.execute(server, host, new String[] {"deop", "Cheater", "-1"}));
        assertEquals(1, DragonBackupCommands.execute(server, host, new String[] {"deop", "Cheater", "default"}));
        assertTrue(host.last().contains("gives: 0"), host.messages.toString());
        assertEquals(0, DragonBackupPermissions.level(server, cheater));
    }

    @Test
    void singleplayerLevelsBelongToTheWorld() {
        server.singleplayer = true;
        FakeSender host = server.join(FakeSender.player("Host", 4));
        host.host = true;
        FakeSender guest = server.join(FakeSender.player("Guest", 0));
        assertEquals(1, DragonBackupCommands.execute(server, host, new String[] {"op", "Guest", "3"}));
        assertEquals(dir.resolve("world").resolve("dragonbackup").resolve("dragonbackup-ops.json"),
            DragonBackupPermissions.opsFile(server));
        assertTrue(Files.exists(DragonBackupPermissions.opsFile(server)));
        server.world = "other";
        assertEquals(-1, DragonBackupPermissions.level(server, guest), "a level given in one world is not given in another");
        server.world = "world";
        assertEquals(3, DragonBackupPermissions.level(server, guest));
        server.singleplayer = false;
        assertEquals(dir.resolve("dragonbackup").resolve("dragonbackup-ops.json"), DragonBackupPermissions.opsFile(server));
    }

    @Test
    void notificationsGoToLevelZeroAndUp() {
        FakeSender op = server.join(FakeSender.player("Op", 2));
        FakeSender player = server.join(FakeSender.player("Player", 0));
        DragonBackupPermissions.broadcast(server, "hello", true);
        assertEquals(Collections.singletonList("hello"), op.messages);
        assertTrue(player.messages.isEmpty());
        DragonBackupPermissions.broadcast(server, "everyone", false);
        assertEquals("everyone", player.last());
        assertTrue(DragonBackupPermissions.hasRecipients(server, true));
        server.online.remove(op);
        assertFalse(DragonBackupPermissions.hasRecipients(server, true));
    }

    static final class FakeSender implements CommandSender {
        final String name;
        final String uuid;
        final int opLevel;
        final boolean console;
        boolean host;
        int refreshes;
        Position position = new Position(0, 64, 0, "minecraft:overworld");
        // Told by the command's own thread too, while a test reads it.
        final List<String> messages = new java.util.concurrent.CopyOnWriteArrayList<String>();

        private FakeSender(String name, String uuid, int opLevel, boolean console) {
            this.name = name;
            this.uuid = uuid;
            this.opLevel = opLevel;
            this.console = console;
        }

        static FakeSender player(String name, int opLevel) {
            return new FakeSender(name, java.util.UUID.randomUUID().toString(), opLevel, false);
        }

        static FakeSender console() {
            return new FakeSender("Server", null, 4, true);
        }

        String last() {
            return messages.isEmpty() ? "" : messages.get(messages.size() - 1);
        }

        @Override
        public void sendMessage(String message) {
            messages.add(message);
        }

        @Override
        public boolean sendActionBar(String message) {
            return false;
        }

        @Override
        public Position position() {
            return console ? null : position;
        }

        @Override
        public boolean isPlayer() {
            return !console;
        }

        @Override
        public boolean isWorldHost() {
            return host;
        }

        @Override
        public boolean isConsole() {
            return console;
        }

        @Override
        public int permissionLevel() {
            return opLevel;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String uuid() {
            return uuid;
        }

        @Override
        public void refreshCommands() {
            refreshes++;
        }

        @Override
        public void disconnect(String reason) {
        }
    }

    static final class FakeServer implements ServerPlatform {
        final Path root;
        final List<FakeSender> online = new ArrayList<FakeSender>();
        boolean singleplayer;
        boolean hardcore;
        String world = "world";
        long time;

        FakeServer(Path root) {
            this.root = root;
        }

        FakeSender join(FakeSender player) {
            online.add(player);
            return player;
        }

        @Override
        public String loaderName() {
            return "test";
        }

        @Override
        public String minecraftVersion() {
            return "1.21.11";
        }

        @Override
        public String modVersion() {
            return "0";
        }

        @Override
        public Path gameRoot() {
            return root;
        }

        @Override
        public Path worldRoot() {
            return root.resolve(world);
        }

        @Override
        public List<Path> additionalWorldRoots() {
            return Collections.emptyList();
        }

        @Override
        public List<Path> worldFoldersToExcludeFromEnvironment() {
            return Collections.emptyList();
        }

        @Override
        public boolean isSingleplayer() {
            return singleplayer;
        }

        @Override
        public boolean isClient() {
            return singleplayer;
        }

        @Override
        public boolean isHardcore() {
            return hardcore;
        }

        @Override
        public void execute(Runnable task) {
            task.run();
        }

        @Override
        public List<CommandSender> onlinePlayers() {
            return new ArrayList<CommandSender>(online);
        }

        @Override
        public void flushAndPauseSaving() {
        }

        @Override
        public void resumeSaving() {
        }

        @Override
        public long worldTime() {
            return time;
        }

        @Override
        public boolean requestServerStop() {
            return false;
        }

        @Override
        public boolean requestClientExit() {
            return false;
        }

        @Override
        public boolean requestLeaveToTitle(String worldFolder, boolean reopen) {
            return false;
        }
    }
}
