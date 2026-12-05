package dev.osrsmcp;

import lombok.Getter;

/** Outcome of one sync attempt, used for scheduling the next one and for the panel's status line. */
@Getter
public class SyncResult {
    public enum Status {
        SUCCESS,
        NO_TOKEN,
        NOT_VERIFIED,
        RATE_LIMITED,
        FAILED
    }

    private final Status status;
    private final int retryAfterSeconds;

    private SyncResult(Status status, int retryAfterSeconds) {
        this.status = status;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public static SyncResult of(Status status) {
        return new SyncResult(status, 0);
    }

    public static SyncResult rateLimited(int retryAfterSeconds) {
        return new SyncResult(Status.RATE_LIMITED, retryAfterSeconds);
    }

    public boolean isSuccess() {
        return status == Status.SUCCESS;
    }
}
