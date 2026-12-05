package dev.osrsmcp;

import com.google.gson.annotations.SerializedName;

import javax.annotation.Nullable;

/** A {@code slayer_task_completed} entry in the {@code /api/update} {@code events} array. */
public class SlayerTaskCompletion implements SyncEvent {
    private final transient String playerName;
    /** The event discriminator on the wire - an instance field because Gson skips statics. */
    public final String type;
    @SerializedName("occurred_at")
    public final String occurredAt;
    public final String task;
    @Nullable
    public final String master;
    @SerializedName("amount_completed")
    public final int amountCompleted;
    public final String outcome;

    public SlayerTaskCompletion(String playerName, String task, @Nullable String master, int amountCompleted, String outcome) {
        this.playerName = playerName;
        this.type = "slayer_task_completed";
        this.occurredAt = SyncEvent.now();
        this.task = task;
        this.master = master;
        this.amountCompleted = amountCompleted;
        this.outcome = outcome;
    }

    @Override
    public String owner() {
        return playerName;
    }
}
