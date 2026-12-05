package dev.osrsmcp;

import javax.inject.Singleton;
import java.util.ArrayList;
import java.util.List;

/**
 * Events waiting for the next sync. Added from the client thread, drained by the sync on a
 * background thread, and put back if that sync fails so nothing is lost.
 */
@Singleton
public class PendingEvents {
    /** Mirrors the server's per-sync cap; past it the oldest events are dropped. */
    static final int MAX_EVENTS = 200;

    private final List<SyncEvent> events = new ArrayList<>();

    public synchronized void add(SyncEvent event) {
        events.add(event);
        trim();
    }

    /**
     * Takes every queued event for {@code playerName}. Events for any other character are
     * discarded: they can't be sent under this character's token, and the logout flush means
     * there normally aren't any.
     */
    public synchronized List<SyncEvent> drain(String playerName) {
        List<SyncEvent> drained = new ArrayList<>();
        for (SyncEvent event : events) {
            if (playerName.equals(event.owner())) {
                drained.add(event);
            }
        }
        events.clear();
        return drained;
    }

    /** Puts events from a failed sync back at the front of the queue, ahead of anything newer. */
    public synchronized void restore(List<SyncEvent> failed) {
        events.addAll(0, failed);
        trim();
    }

    public synchronized int size() {
        return events.size();
    }

    private void trim() {
        while (events.size() > MAX_EVENTS) {
            events.remove(0);
        }
    }
}
