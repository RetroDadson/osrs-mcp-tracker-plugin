package dev.osrsmcp;

import com.google.gson.annotations.SerializedName;

/** A {@code clue_completed} entry in the {@code /api/update} {@code events} array. */
public class ClueCompletion implements SyncEvent {
    private final transient String playerName;
    /** The event discriminator on the wire - an instance field because Gson skips statics. */
    public final String type;
    @SerializedName("occurred_at")
    public final String occurredAt;
    public final String tier;

    public ClueCompletion(String playerName, String tier) {
        this(playerName, tier, SyncEvent.now());
    }

    ClueCompletion(String playerName, String tier, String occurredAt) {
        this.playerName = playerName;
        this.type = "clue_completed";
        this.tier = tier;
        this.occurredAt = occurredAt;
    }

    @Override
    public String owner() {
        return playerName;
    }
}
