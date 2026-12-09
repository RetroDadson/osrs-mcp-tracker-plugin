package dev.osrsmcp;

import lombok.extern.slf4j.Slf4j;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Runs syncs. Callers (the client thread, the panel) only ever <em>request</em> a sync. Gathering
 * the changes runs as a short task on RuneLite's shared executor, and the HTTP itself is queued on
 * OkHttp's own dispatcher, so nothing ever waits on the network: not the game, not the UI, and not
 * the executor other plugins share.
 * <p>
 * Only one sync runs at a time. A non-scheduled request that arrives while one is in flight (a
 * Slayer task change, a quest or diary completion, a level-up, a logout) is remembered and sent shortly after, so it isn't lost; a
 * scheduled request is simply dropped, since the in-flight sync already covers it.
 */
@Slf4j
@Singleton
public class SyncController {
    public enum Trigger {
        SCHEDULED,
        MANUAL,
        SLAYER_TASK_CHANGE,
        QUEST_COMPLETED,
        DIARY_PROGRESS,
        LEVEL_UP,
        LOGOUT,
        FOLLOW_UP
    }

    /** Leaves room for the server's per-login abuse guard (one update a second) before a follow-up. */
    static final long FOLLOW_UP_DELAY_MS = 1_500;

    private final DataManager dataManager;
    private final ScheduledExecutorService executor;
    private final SyncScheduler scheduler;

    private boolean inFlight;
    /** The sync in flight, or the last one; completes once its result has been recorded. */
    private CompletableFuture<Void> current = CompletableFuture.completedFuture(null);
    @Nullable
    private String followUpPlayerName;
    @Nullable
    private SyncResult lastResult;
    @Nullable
    private Runnable listener;

    @Inject
    SyncController(DataManager dataManager, ScheduledExecutorService executor) {
        this(dataManager, executor, new SyncScheduler(System::currentTimeMillis));
    }

    SyncController(DataManager dataManager, ScheduledExecutorService executor, SyncScheduler scheduler) {
        this.dataManager = dataManager;
        this.executor = executor;
        this.scheduler = scheduler;
    }

    /** Called (from any thread) whenever sync state changes, so the panel can refresh. */
    public synchronized void setListener(@Nullable Runnable listener) {
        this.listener = listener;
    }

    public synchronized void onLoggedIn() {
        scheduler.onLoggedIn();
    }

    public void onLoggedOut() {
        synchronized (this) {
            scheduler.onLoggedOut();
        }
        notifyListener();
    }

    /** Called on the scheduler tick: syncs only when the hourly (or first-of-session) sync is due. */
    public void maybeSyncScheduled(String playerName) {
        boolean due;
        synchronized (this) {
            due = scheduler.isDue();
        }
        if (due) {
            request(playerName, Trigger.SCHEDULED);
        }
    }

    /**
     * Starts a sync for {@code playerName} in the background, unless one is already running.
     * Returns whether it started. Never blocks.
     */
    public boolean request(String playerName, Trigger trigger) {
        synchronized (this) {
            if (trigger == Trigger.MANUAL && !scheduler.canSyncManually()) {
                return false;
            }
            if (inFlight) {
                if (trigger != Trigger.SCHEDULED) {
                    followUpPlayerName = playerName;
                }
                return false;
            }
            inFlight = true;
            if (trigger == Trigger.MANUAL) {
                scheduler.onManualStarted();
            }
            log.debug("Sync starting ({})", trigger);
            current = run(playerName);
        }
        notifyListener();
        return true;
    }

    /**
     * The client is closing: queues one last sync and returns its future, so the caller can hold
     * the shutdown until it's sent. It's chained behind any sync already in flight rather than
     * racing it.
     */
    public Future<Void> flushOnExit(String playerName) {
        synchronized (this) {
            inFlight = true;
            log.debug("Sync starting (EXIT)");
            current = current.handle((ignored, error) -> null).thenCompose(ignored -> run(playerName));
            return current;
        }
    }

    /**
     * Gathers the changes on the shared executor (a short task), then lets the request complete on
     * OkHttp's dispatcher. The returned future completes once the result has been recorded.
     */
    private CompletableFuture<Void> run(String playerName) {
        CompletableFuture<SyncResult> sync;
        try {
            sync = CompletableFuture
                    .supplyAsync(() -> dataManager.submitToApi(playerName), executor)
                    .thenCompose(pending -> pending);
        } catch (RejectedExecutionException e) {
            // The executor is shutting down; record a failure rather than staying "in flight" forever.
            sync = CompletableFuture.failedFuture(e);
        }
        return sync
                .exceptionally(e -> {
                    log.warn("Sync failed: {}", e.toString());
                    return SyncResult.of(SyncResult.Status.FAILED);
                })
                .thenAccept(this::finish);
    }

    private void finish(SyncResult result) {
        String followUp;
        synchronized (this) {
            scheduler.onResult(result);
            lastResult = result;
            inFlight = false;
            followUp = followUpPlayerName;
            followUpPlayerName = null;
        }
        log.debug("Sync finished: {}", result.getStatus());
        notifyListener();

        if (followUp != null) {
            String name = followUp;
            executor.schedule(() -> request(name, Trigger.FOLLOW_UP), FOLLOW_UP_DELAY_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void notifyListener() {
        Runnable l;
        synchronized (this) {
            l = listener;
        }
        if (l != null) {
            l.run();
        }
    }

    /** A consistent snapshot of sync state for the panel to render. */
    public synchronized Status status() {
        return new Status(
                scheduler.now(),
                scheduler.isLoggedIn(),
                inFlight,
                scheduler.lastSuccessAt(),
                scheduler.nextDueAt(),
                scheduler.manualAvailableAt(),
                lastResult);
    }

    public static final class Status {
        public final long now;
        public final boolean loggedIn;
        public final boolean inFlight;
        /** -1 if there has never been a successful sync. */
        public final long lastSuccessAt;
        /** -1 when logged out. */
        public final long nextDueAt;
        public final long manualAvailableAt;
        @Nullable
        public final SyncResult lastResult;

        Status(long now, boolean loggedIn, boolean inFlight, long lastSuccessAt, long nextDueAt,
               long manualAvailableAt, @Nullable SyncResult lastResult) {
            this.now = now;
            this.loggedIn = loggedIn;
            this.inFlight = inFlight;
            this.lastSuccessAt = lastSuccessAt;
            this.nextDueAt = nextDueAt;
            this.manualAvailableAt = manualAvailableAt;
            this.lastResult = lastResult;
        }

        public boolean canSyncNow() {
            return loggedIn && !inFlight && now >= manualAvailableAt;
        }
    }
}
