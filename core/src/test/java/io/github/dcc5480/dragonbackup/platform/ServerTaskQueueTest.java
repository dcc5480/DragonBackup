package io.github.dcc5480.dragonbackup.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class ServerTaskQueueTest {
    @Test
    void aHeldThreadRunsTasksAsTheyComeUntilReleased() throws Exception {
        ServerTaskQueue queue = new ServerTaskQueue();
        AtomicBoolean holding = new AtomicBoolean(true);
        AtomicInteger ran = new AtomicInteger();
        Thread server = new Thread(() -> queue.runWhile(holding::get));
        server.start();
        CountDownLatch done = new CountDownLatch(1);
        long queued = System.nanoTime();
        queue.add(() -> {
            ran.incrementAndGet();
            done.countDown();
        });
        assertTrue(done.await(5, TimeUnit.SECONDS), "a task queued while held runs");
        assertTrue((System.nanoTime() - queued) / 1_000_000L < 1000, "at once, not on a later tick");
        holding.set(false);
        server.join(2000);
        assertTrue(!server.isAlive(), "released");
        queue.add(ran::incrementAndGet);
        assertEquals(1, ran.get(), "tasks queued after the hold wait for the next tick");
        queue.runPending();
        assertEquals(2, ran.get());
    }

    @Test
    void aTaskThatFailsDoesNotTakeTheNextWithIt() {
        ServerTaskQueue queue = new ServerTaskQueue();
        AtomicInteger ran = new AtomicInteger();
        queue.add(() -> {
            throw new IllegalArgumentException("on purpose");
        });
        queue.add(ran::incrementAndGet);
        queue.runPending();
        assertEquals(1, ran.get());
    }
}
