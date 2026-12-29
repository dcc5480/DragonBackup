package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.DragonBackupPermissionsTest.FakeSender;
import io.github.dcc5480.dragonbackup.DragonBackupPermissionsTest.FakeServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The list of recent problems, what operators who join are told, and scheduled backups on an empty server. */
class RecentProblemsTest {
    @TempDir
    Path dir;
    private FakeServer server;

    @BeforeEach
    void setUp() throws Exception {
        DragonBackupConfig.setModDirectory(dir.resolve("dragonbackup"));
        DragonBackupWorldSettings.forget();
        server = new FakeServer(dir);
        Files.createDirectories(dir.resolve("world"));
        Files.write(dir.resolve("world").resolve("level.dat"), new byte[] {1});
        BackupScheduler.onServerStarted();
    }

    private static final String SEE = ": see /dragonbackup problems";

    @Test
    void anErrorOfTheLatestBackupIsToldUntilOneGoesWell() {
        FakeSender op = FakeSender.player("Op", 4);
        long first = RecentProblems.nextRun();
        long id = RecentProblems.add(server, RecentProblems.BACKUP, first, true, false, "Backup failed: no space");
        RecentProblems.finished(server, RecentProblems.BACKUP, first);
        String told = "§c[DragonBackup] The latest backup had 1 error" + SEE;
        assertEquals(told, RecentProblems.notice(server, op));
        RecentProblems.seen(server, id, Collections.singletonList(op));
        assertEquals(told, RecentProblems.notice(server, op), "still failing, so told again");
        RecentProblems.finished(server, RecentProblems.RESTORE, RecentProblems.nextRun());
        assertEquals(told, RecentProblems.notice(server, op), "a restore says nothing of backups");
        RecentProblems.finished(server, RecentProblems.BACKUP, RecentProblems.nextRun());
        assertNull(RecentProblems.notice(server, op));
        List<String> lines = RecentProblems.lines(server, op);
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).startsWith("§7") && lines.get(0).endsWith(" backup error: Backup failed: no space"), lines.get(0));
    }

    @Test
    void warningsAreToldUntilSeenAndThoseGivenOnceOutliveLaterBackups() {
        FakeSender op = FakeSender.player("Op", 4);
        FakeSender other = FakeSender.player("Other", 4);
        long run = RecentProblems.nextRun();
        long mirror = RecentProblems.add(server, RecentProblems.BACKUP, run, false, false, "a mirror is not connected");
        RecentProblems.add(server, RecentProblems.BACKUP, run, false, true, "a new link");
        RecentProblems.seen(server, mirror, Collections.singletonList(op));
        assertEquals("§e[DragonBackup] The latest backup had 1 warning" + SEE, RecentProblems.notice(server, op));
        assertEquals("§e[DragonBackup] The latest backup had 2 warnings" + SEE, RecentProblems.notice(server, other));
        RecentProblems.finished(server, RecentProblems.BACKUP, RecentProblems.nextRun());
        assertEquals("§e[DragonBackup] The latest backup had 1 warning" + SEE, RecentProblems.notice(server, other), "the link is still there");
        assertTrue(RecentProblems.lines(server, op).get(0).startsWith("§e"));
        assertNull(RecentProblems.notice(server, other), "someone read it");
    }

    @Test
    void theSameProblemAgainIsCountedAndOnlySomeAreKept() {
        for (int i = 0; i < 3; i++) {
            RecentProblems.add(server, RecentProblems.BACKUP, RecentProblems.nextRun(), true, false, "same");
        }
        assertEquals(1, RecentProblems.lines(server, FakeSender.console()).size());
        assertTrue(RecentProblems.lines(server, FakeSender.console()).get(0).endsWith("same (3 times)"));
        for (int i = 0; i < 2 * RecentProblems.KEPT; i++) {
            RecentProblems.add(server, RecentProblems.RESTORE, RecentProblems.nextRun(), true, false, "problem " + i);
        }
        List<String> lines = RecentProblems.lines(server, FakeSender.console());
        assertEquals(RecentProblems.KEPT, lines.size());
        assertTrue(lines.get(0).endsWith("problem " + (2 * RecentProblems.KEPT - 1)), "newest first");
        // Kept in the file, by world.
        DragonBackupConfig.setModDirectory(dir.resolve("elsewhere"));
        assertTrue(RecentProblems.lines(server, FakeSender.console()).isEmpty());
        DragonBackupConfig.setModDirectory(dir.resolve("dragonbackup"));
        assertEquals(RecentProblems.KEPT, RecentProblems.lines(server, FakeSender.console()).size());
    }

    @Test
    void operatorsWhoJoinAreToldOnceAfterAMoment() {
        RecentProblems.add(server, RecentProblems.BACKUP, RecentProblems.nextRun(), true, false, "failed");
        FakeSender op = server.join(FakeSender.player("Op", 4));
        FakeSender visitor = server.join(FakeSender.player("Visitor", 0));
        tick(40);
        assertTrue(op.messages.isEmpty(), "not among the join messages");
        tick(200);
        assertEquals(1, op.messages.size());
        assertTrue(visitor.messages.isEmpty());
        server.online.remove(op);
        tick(40);
        server.online.add(op);
        tick(200);
        assertEquals(2, op.messages.size(), "told again at the next join");
    }

    private void tick(int n) {
        for (int i = 0; i < n; i++) {
            RecentProblems.onServerTick(server);
        }
    }

    @Test
    void aScheduledBackupIsSkippedWhenNobodyPlayed() {
        BackupScheduler.setTickAvailable(true);
        BackupScheduler.setSchedule(server, 0, 1);  // due at tick 1200
        BackupScheduler.playedSinceBackup = false;
        assertTrue(BackupScheduler.describeSchedule(server).contains("if anyone comes online by then"));
        for (server.time = 1; server.time <= 1200; server.time++) {
            BackupScheduler.onServerTick(server);
        }
        assertFalse(BackupProcess.isBackupRunning());
        assertEquals(2400, DragonBackupWorldSettings.resolve(server).schedulerNextRunTick, "the next is an interval later");
        FakeSender player = server.join(FakeSender.player("Player", 0));
        for (int i = 0; i < 20; i++) {
            BackupScheduler.onServerTick(server);
        }
        server.online.remove(player);
        assertTrue(BackupScheduler.playedSinceBackup, "someone was there");
        assertFalse(BackupScheduler.describeSchedule(server).contains("if anyone"));
        BackupScheduler.playedSinceBackup = false;
        BackupScheduler.backupStillDue();
        assertTrue(BackupScheduler.playedSinceBackup, "one that failed is made again");
    }
}
