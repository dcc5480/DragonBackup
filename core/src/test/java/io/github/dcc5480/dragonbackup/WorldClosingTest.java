package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import io.github.dcc5480.dragonbackup.platform.ServerTaskQueue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A world or server that closes while a backup has its saving paused, or is about to (BackupProcess.onServerStopping). */
class WorldClosingTest {
    @TempDir
    Path dir;
    private final ServerTaskQueue tasks = new ServerTaskQueue();
    /** What the server was asked to do with saving. */
    private final List<String> saving = Collections.synchronizedList(new ArrayList<String>());
    private ServerPlatform server;

    @BeforeEach
    void setUp() {
        DragonBackupConfig.setModDirectory(dir.resolve("dragonbackup"));
        DragonBackupPermissionsTest.FakeServer fake = new DragonBackupPermissionsTest.FakeServer(dir);
        server = (ServerPlatform) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ServerPlatform.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "execute":
                    tasks.add((Runnable) args[0]);
                    return null;
                case "flushAndPauseSaving":
                    saving.add("pause");
                    return null;
                case "resumeSaving":
                    saving.add("resume");
                    return null;
                case "equals":
                    return proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                default:
                    try {
                        return method.invoke(fake, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
            }
        });
    }

    private CompletableFuture<Void> pause(BackupProcess.AbstractBackupTask task) {
        return CompletableFuture.runAsync(() -> {
            try {
                task.pauseSavingAndWait("test");
            } catch (Exception e) {
                throw new RuntimeException(e.getMessage(), e);
            }
        });
    }

    private void runUntilPaused(CompletableFuture<Void> paused) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!paused.isDone() && System.nanoTime() < deadline) {
            tasks.runPending();
            Thread.sleep(5);
        }
        paused.get(1, TimeUnit.SECONDS);
    }

    @Test
    void savingIsResumedBeforeTheWorldIsSavedAndTheCopyCancelled() throws Exception {
        BackupProcess.AbstractBackupTask task = new BackupProcess.AbstractBackupTask(server);
        runUntilPaused(pause(task));
        assertEquals(Arrays.asList("pause"), saving);
        BackupProcess.onServerStopping(server);
        assertEquals(Arrays.asList("pause", "resume"), saving, "on the stopping server's own thread");
        assertTrue(task.canceller.stopping() && task.canceller.closing());
        BackupProcess.onServerStopping(server);
        assertEquals(2, saving.size(), "once");
    }

    @Test
    void aBackupWaitingForItsSaveEndsAtOnce() throws Exception {
        BackupProcess.AbstractBackupTask task = new BackupProcess.AbstractBackupTask(server);
        CompletableFuture<Void> paused = pause(task);
        Thread.sleep(100);
        BackupProcess.onServerStopping(server);  // its task never ran
        ExecutionException e = assertThrows(ExecutionException.class, () -> paused.get(5, TimeUnit.SECONDS));
        assertTrue(e.getMessage().contains("closing"), e.getMessage());
        tasks.runPending();  // Minecraft may still run queued tasks as it shuts down
        assertFalse(saving.contains("pause"), saving.toString());
        // One that starts only now is refused.
        assertThrows(ExecutionException.class, () -> pause(new BackupProcess.AbstractBackupTask(server)).get(5, TimeUnit.SECONDS));
        assertEquals(Collections.emptyList(), saving);
    }

    @Test
    void aRestoreReadyToSwapGoesAhead() throws Exception {
        BackupProcess.AbstractBackupTask task = new BackupProcess.AbstractBackupTask(server);
        runUntilPaused(pause(task));
        assertTrue(task.canceller.commit());
        BackupProcess.onServerStopping(server);
        assertFalse(task.canceller.cancelled());
        assertEquals(Arrays.asList("pause"), saving);
    }

    @Test
    void schedulesWaitWhileBackupsAreTurnedOff() throws Exception {
        java.nio.file.Files.createDirectories(dir.resolve("world"));
        java.nio.file.Files.write(dir.resolve("world/level.dat"), new byte[] {1});
        DragonBackupWorldSettings.forget();
        BackupScheduler.setTickAvailable(true);
        BackupScheduler.setSchedule(server, 1, 0);
        DragonBackupWorldSettings.update(server, settings -> settings.schedulerNextRunTick = Long.valueOf(0L));  // due
        DragonBackupConfig.load().backupEnabled = false;
        BackupScheduler.onServerTick(server);
        assertFalse(BackupProcess.isBackupRunning());
        assertEquals(0L, DragonBackupWorldSettings.resolve(server).schedulerNextRunTick);
        assertTrue(BackupScheduler.describeSchedule(server).contains("backupEnabled"));
    }
}
