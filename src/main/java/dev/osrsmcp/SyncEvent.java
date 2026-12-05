package dev.osrsmcp;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Something that happened in-game between syncs (a clue or Slayer task completed). Queued in
 * {@link PendingEvents} and sent in the next {@code /api/update} payload's {@code events} array,
 * stamped with when it happened so the server records the real time, not the time of the sync.
 */
public interface SyncEvent {
    /** The character this happened to - events are only ever sent under that character's sync. */
    String owner();

    static String now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
    }
}
