package dev.osrsmcp;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SyncControllerTest {

    /** Each sync waits until the test completes the future it handed out. */
    private static class FakeDataManager extends DataManager {
        final BlockingQueue<CompletableFuture<SyncResult>> syncs = new LinkedBlockingQueue<>();
        volatile RuntimeException throwOnSubmit;

        @Override
        public CompletableFuture<SyncResult> submitToApi(String playerName) {
            if (throwOnSubmit != null) {
                throw throwOnSubmit;
            }
            CompletableFuture<SyncResult> sync = new CompletableFuture<>();
            syncs.add(sync);
            return sync;
        }

        CompletableFuture<SyncResult> nextSync() throws InterruptedException {
            CompletableFuture<SyncResult> sync = syncs.poll(5, TimeUnit.SECONDS);
            assertNotNull("expected a sync to start", sync);
            return sync;
        }
    }

    private static final SyncResult SUCCESS = SyncResult.of(SyncResult.Status.SUCCESS);

    private ScheduledExecutorService executor;
    private FakeDataManager dataManager;
    private SyncController controller;

    @Before
    public void setUp() {
        executor = Executors.newSingleThreadScheduledExecutor();
        dataManager = new FakeDataManager();
        controller = new SyncController(dataManager, executor, new SyncScheduler(System::currentTimeMillis));
        controller.onLoggedIn();
    }

    @After
    public void tearDown() {
        executor.shutdownNow();
    }

    private static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertTrue("timed out waiting for " + what, System.nanoTime() < deadline);
            Thread.yield();
        }
    }

    @Test
    public void requestReturnsWithoutWaitingForTheServer() throws Exception {
        long start = System.nanoTime();
        assertTrue(controller.request("Zezima", SyncController.Trigger.MANUAL));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertTrue("request blocked for " + elapsedMs + "ms", elapsedMs < 1000);
        CompletableFuture<SyncResult> sync = dataManager.nextSync();
        assertTrue(controller.status().inFlight);

        sync.complete(SUCCESS);
        await("the sync to finish", () -> !controller.status().inFlight);
        assertEquals(SyncResult.Status.SUCCESS, controller.status().lastResult.getStatus());
    }

    @Test
    public void sharedExecutorStaysFreeWhileTheServerIsSlow() throws Exception {
        controller.request("Zezima", SyncController.Trigger.MANUAL);
        CompletableFuture<SyncResult> sync = dataManager.nextSync();

        // Another plugin's task gets the executor straight away, though the sync hasn't been answered.
        Future<String> otherPluginsTask = executor.submit(() -> "ran");
        assertEquals("ran", otherPluginsTask.get(1, TimeUnit.SECONDS));
        assertFalse(sync.isDone());

        sync.complete(SUCCESS);
    }

    @Test
    public void eventDuringASyncIsSentAsAFollowUp() throws Exception {
        controller.request("Zezima", SyncController.Trigger.MANUAL);
        CompletableFuture<SyncResult> first = dataManager.nextSync();

        assertFalse(controller.request("Zezima", SyncController.Trigger.LEVEL_UP));
        first.complete(SUCCESS);

        dataManager.nextSync().complete(SUCCESS);
        await("the follow-up to finish", () -> !controller.status().inFlight);
    }

    @Test
    public void scheduledRequestDuringASyncIsDropped() throws Exception {
        controller.request("Zezima", SyncController.Trigger.MANUAL);
        CompletableFuture<SyncResult> first = dataManager.nextSync();

        assertFalse(controller.request("Zezima", SyncController.Trigger.SCHEDULED));
        first.complete(SUCCESS);
        await("the sync to finish", () -> !controller.status().inFlight);

        assertNull(dataManager.syncs.poll(SyncController.FOLLOW_UP_DELAY_MS + 500, TimeUnit.MILLISECONDS));
    }

    @Test
    public void exitFlushWaitsBehindTheSyncInFlight() throws Exception {
        controller.request("Zezima", SyncController.Trigger.MANUAL);
        CompletableFuture<SyncResult> first = dataManager.nextSync();

        Future<Void> flush = controller.flushOnExit("Zezima");
        assertNull("the flush must not race the sync in flight", dataManager.syncs.poll(200, TimeUnit.MILLISECONDS));
        assertFalse(flush.isDone());

        first.complete(SUCCESS);
        dataManager.nextSync().complete(SUCCESS);
        flush.get(5, TimeUnit.SECONDS);
    }

    @Test
    public void failureWhileGatheringIsRecordedAndDoesNotWedgeTheController() throws Exception {
        dataManager.throwOnSubmit = new IllegalStateException("boom");
        controller.request("Zezima", SyncController.Trigger.MANUAL);

        await("the failure to be recorded", () -> !controller.status().inFlight);
        assertEquals(SyncResult.Status.FAILED, controller.status().lastResult.getStatus());

        // A later sync still starts.
        dataManager.throwOnSubmit = null;
        assertTrue(controller.request("Zezima", SyncController.Trigger.QUEST_COMPLETED));
        dataManager.nextSync().complete(SUCCESS);
    }
}
