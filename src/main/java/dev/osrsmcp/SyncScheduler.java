package dev.osrsmcp;

import java.util.function.LongSupplier;

/**
 * Decides when the plugin syncs. Pure timing logic with an injectable clock - no threads, no
 * client access - so it can be unit tested.
 * <ul>
 *     <li>First sync about a minute after logging in, so new users see data straight away.</li>
 *     <li>Then hourly. The interval is fixed on purpose: there is no setting to make it real time.</li>
 *     <li>After a failed sync, the next scheduled attempt waits 5 minutes (or the server's
 *     {@code Retry-After} when it rate limits).</li>
 *     <li>Manual "Sync now" presses are only debounced, to absorb double-clicks.</li>
 * </ul>
 * Not thread safe on its own; {@link SyncController} guards every call.
 */
public class SyncScheduler {
    static final long INITIAL_DELAY_MS = 60_000;
    static final long INTERVAL_MS = 60 * 60_000;
    static final long RETRY_AFTER_FAILURE_MS = 5 * 60_000;
    static final long MANUAL_DEBOUNCE_MS = 5_000;

    private final LongSupplier clock;
    private long sessionStartedAt = -1;
    private boolean syncedThisSession;
    private long lastSuccessAt = -1;
    private long notBefore;
    private long lastManualAt = Long.MIN_VALUE / 2;

    public SyncScheduler(LongSupplier clock) {
        this.clock = clock;
    }

    public long now() {
        return clock.getAsLong();
    }

    /** Idempotent: only the first call of a session (until {@link #onLoggedOut()}) starts it. */
    public void onLoggedIn() {
        if (sessionStartedAt < 0) {
            sessionStartedAt = now();
            syncedThisSession = false;
        }
    }

    public void onLoggedOut() {
        sessionStartedAt = -1;
    }

    public boolean isLoggedIn() {
        return sessionStartedAt >= 0;
    }

    /** Whether the scheduled (not manual) sync should run now. */
    public boolean isDue() {
        if (!isLoggedIn()) return false;
        long now = now();
        return now >= notBefore && now >= nextDueAt();
    }

    /** When the next scheduled sync is due, ignoring failure back-off; -1 when logged out. */
    public long nextDueAt() {
        if (!isLoggedIn()) return -1;
        long due = syncedThisSession ? lastSuccessAt + INTERVAL_MS : sessionStartedAt + INITIAL_DELAY_MS;
        return Math.max(due, notBefore);
    }

    public boolean canSyncManually() {
        return now() - lastManualAt >= MANUAL_DEBOUNCE_MS;
    }

    /** When the debounce lets the next manual sync start. */
    public long manualAvailableAt() {
        return lastManualAt + MANUAL_DEBOUNCE_MS;
    }

    public void onManualStarted() {
        lastManualAt = now();
    }

    public void onResult(SyncResult result) {
        long now = now();
        if (result.isSuccess()) {
            lastSuccessAt = now;
            syncedThisSession = true;
            notBefore = 0;
        } else if (result.getStatus() == SyncResult.Status.RATE_LIMITED) {
            notBefore = now + Math.max(1, result.getRetryAfterSeconds()) * 1000L;
        } else {
            notBefore = now + RETRY_AFTER_FAILURE_MS;
        }
    }

    /** Time of the last successful sync (this or an earlier session); -1 if there hasn't been one. */
    public long lastSuccessAt() {
        return lastSuccessAt;
    }
}
