package dev.osrsmcp;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SyncSchedulerTest {
    private long now = 1_000_000;
    private final SyncScheduler scheduler = new SyncScheduler(() -> now);

    private void advance(long ms) {
        now += ms;
    }

    private static final SyncResult OK = SyncResult.of(SyncResult.Status.SUCCESS);
    private static final SyncResult FAILED = SyncResult.of(SyncResult.Status.FAILED);

    @Test
    public void neverDueWhileLoggedOut() {
        advance(SyncScheduler.INTERVAL_MS * 2);
        assertFalse(scheduler.isDue());
        assertEquals(-1, scheduler.nextDueAt());
    }

    @Test
    public void firstSyncIsAboutAMinuteAfterLogin() {
        scheduler.onLoggedIn();
        advance(SyncScheduler.INITIAL_DELAY_MS - 1);
        assertFalse(scheduler.isDue());
        advance(1);
        assertTrue(scheduler.isDue());
    }

    @Test
    public void thenHourly() {
        scheduler.onLoggedIn();
        advance(SyncScheduler.INITIAL_DELAY_MS);
        scheduler.onResult(OK);

        advance(SyncScheduler.INTERVAL_MS - 1);
        assertFalse(scheduler.isDue());
        advance(1);
        assertTrue(scheduler.isDue());
    }

    @Test
    public void aManualSyncResetsTheHour() {
        scheduler.onLoggedIn();
        advance(SyncScheduler.INITIAL_DELAY_MS);
        scheduler.onResult(OK);
        advance(SyncScheduler.INTERVAL_MS / 2);
        scheduler.onResult(OK); // e.g. "Sync now"

        advance(SyncScheduler.INTERVAL_MS / 2);
        assertFalse(scheduler.isDue());
    }

    @Test
    public void retriesFiveMinutesAfterAFailure() {
        scheduler.onLoggedIn();
        advance(SyncScheduler.INITIAL_DELAY_MS);
        scheduler.onResult(FAILED);

        advance(SyncScheduler.RETRY_AFTER_FAILURE_MS - 1);
        assertFalse(scheduler.isDue());
        advance(1);
        assertTrue(scheduler.isDue());
    }

    @Test
    public void honoursTheServersRetryAfterWhenRateLimited() {
        scheduler.onLoggedIn();
        advance(SyncScheduler.INITIAL_DELAY_MS);
        scheduler.onResult(SyncResult.rateLimited(2));

        advance(1_999);
        assertFalse(scheduler.isDue());
        advance(1);
        assertTrue(scheduler.isDue());
    }

    @Test
    public void hoppingWorldsDoesNotRestartTheSession() {
        scheduler.onLoggedIn();
        advance(SyncScheduler.INITIAL_DELAY_MS);
        scheduler.onResult(OK);

        advance(10_000);
        scheduler.onLoggedIn(); // LOGGED_IN fires again after a hop
        advance(SyncScheduler.INITIAL_DELAY_MS);
        assertFalse(scheduler.isDue());
    }

    @Test
    public void aNewSessionGetsItsOwnInitialSync() {
        scheduler.onLoggedIn();
        advance(SyncScheduler.INITIAL_DELAY_MS);
        scheduler.onResult(OK);
        scheduler.onLoggedOut();

        advance(5 * 60_000);
        scheduler.onLoggedIn();
        advance(SyncScheduler.INITIAL_DELAY_MS);
        assertTrue(scheduler.isDue());
    }

    @Test
    public void manualSyncIsOnlyDebounced() {
        assertTrue(scheduler.canSyncManually());
        scheduler.onManualStarted();
        assertFalse(scheduler.canSyncManually());
        advance(SyncScheduler.MANUAL_DEBOUNCE_MS);
        assertTrue(scheduler.canSyncManually());
    }
}
