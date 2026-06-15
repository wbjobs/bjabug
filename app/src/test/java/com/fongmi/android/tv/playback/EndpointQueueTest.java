package com.fongmi.android.tv.playback;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class EndpointQueueTest {

    private EndpointQueue queue;

    @Before
    public void setUp() {
        queue = new EndpointQueue();
    }

    @After
    public void tearDown() {
        queue.shutdown();
    }

    /**
     * Regression guard for the playback-webhook reorder race. A periodic progress that has already
     * been handed to the queue (here, an intentionally slow task) must always be delivered BEFORE the
     * finalize batch [progress-final, ended] for the same address, so a last-write-wins server never
     * regresses to the stale progress. A non-FIFO dispatcher would let the second task overtake the
     * slow first one and produce [progress-final, ended, progress-old].
     */
    @Test
    public void deliversInSubmissionOrderForOneKey() throws InterruptedException {
        List<String> recorded = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(3);
        queue.submit("A", () -> {
            sleep(150);
            recorded.add("progress-old");
            done.countDown();
        });
        queue.submit("A", () -> {
            recorded.add("progress-final");
            done.countDown();
            recorded.add("ended");
            done.countDown();
        });
        assertTrue("tasks did not finish in time", done.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("progress-old", "progress-final", "ended"), new ArrayList<>(recorded));
    }

    @Test
    public void preservesFifoOrderUnderManySubmissions() throws InterruptedException {
        int count = 100;
        List<Integer> recorded = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(count);
        for (int i = 0; i < count; i++) {
            int index = i;
            queue.submit("B", () -> {
                recorded.add(index);
                done.countDown();
            });
        }
        assertTrue("tasks did not finish in time", done.await(5, TimeUnit.SECONDS));
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < count; i++) expected.add(i);
        assertEquals(expected, new ArrayList<>(recorded));
    }

    @Test
    public void runsDifferentKeysIndependently() throws InterruptedException {
        List<String> recorded = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(2);
        queue.submit("C", () -> {
            recorded.add("c");
            done.countDown();
        });
        queue.submit("D", () -> {
            recorded.add("d");
            done.countDown();
        });
        assertTrue("tasks did not finish in time", done.await(5, TimeUnit.SECONDS));
        assertTrue(recorded.contains("c"));
        assertTrue(recorded.contains("d"));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
