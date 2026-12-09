package dev.osrsmcp;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.WorldType;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

@Slf4j
@Singleton
public class DataManager {
    @Inject
    Client client;
    @Inject
    OsrsMcpConfig config;
    @Inject
    private CollectionLogV2Manager collectionLogV2Manager;
    @Inject
    private HttpRequestService httpRequestService;
    @Inject
    private Gson gson;
    @Inject
    private PendingEvents pendingEvents;
    // Volatile: written on OkHttp's callback threads, read when the next sync starts.
    private volatile String lastVerifiedPlayerName = null;
    /** The server + token pair {@link #lastVerifiedPlayerName} was confirmed against. */
    private volatile String lastVerifiedTarget = null;

    @Getter
    private final DataState inventory = new DataState("inventory", false);
    @Getter
    private final DataState bank = new DataState("bank", false);
    @Getter
    private final DataState equipment = new DataState("equipment", false);
    @Getter
    private final DataState sharedBank = new DataState("shared_bank", true);
    @Getter
    private final DataState skills = new DataState("skills", false);
    @Getter
    private final DataState quests = new DataState("quests", false);
    @Getter
    private final DataState runePouch = new DataState("rune_pouch", false);
    @Getter
    private final DataState quiver = new DataState("quiver", false);
    @Getter
    private final DataState seedVault = new DataState("seed_vault", false);
    @Getter
    private final DataState potionStorage = new DataState("potion_storage", false);
    @Getter
    private final DataState achievementDiary = new DataState("diary_vars", false);
    @Getter
    private final DataState slayerTask = new DataState("slayer_task", false);
    @Getter
    private final DataState combatAchievements = new DataState("combat_achievements", false);
    @Getter
    private final DataState farmingPatches = new DataState("farming_patches", false);
    @Getter
    private final DataState accountType = new DataState("account_type", false);
    @Getter
    private final DepositedItems deposited = new DepositedItems();

    /**
     * Sends everything that changed since the last successful sync, plus any queued events, in one
     * {@code /api/update}. Non-blocking: it only gathers the changes and queues the request, and the
     * future completes when the server answers. Only {@link SyncController} calls it, one sync at a
     * time. Doesn't touch the game client: {@code playerName} is captured on the client thread by the
     * caller, which also lets the logout flush run after the local player has gone.
     * <p>
     * Sends even when nothing changed, so the server's {@code last_synced} still moves and the AI
     * knows the snapshot is current.
     */
    public CompletableFuture<SyncResult> submitToApi(String playerName) {
        String token = config.authorizationToken().trim();
        if (token.isEmpty()) return CompletableFuture.completedFuture(SyncResult.of(SyncResult.Status.NO_TOKEN));

        // NOTE: The token could be repointed at another login at any time from the website, so
        // this re-verifies whenever the character, the token or the server differs from the last
        // one confirmed (and after any 401), rather than once per session.
        String target = baseUrl() + " " + token;
        if (!needsVerification(playerName, target)) {
            return sendUpdate(playerName, token);
        }
        return verifyLoginName(token).thenCompose(verifiedName -> {
            if (verifiedName == null || !verifiedName.equalsIgnoreCase(playerName)) {
                return CompletableFuture.completedFuture(SyncResult.of(SyncResult.Status.NOT_VERIFIED));
            }
            lastVerifiedPlayerName = playerName;
            lastVerifiedTarget = target;
            // Only changes are normally sent, so a server (or login) that's new to us would never get
            // anything that hasn't changed since the last sync elsewhere - send the full snapshot.
            resendSnapshot();
            return sendUpdate(playerName, token);
        });
    }

    private CompletableFuture<SyncResult> sendUpdate(String playerName, String token) {
        Map<String, Object> updates = new HashMap<>();
        updates.put("name", playerName);
        inventory.consumeState(updates);
        bank.consumeState(updates);
        equipment.consumeState(updates);
        sharedBank.consumeState(updates);
        skills.consumeState(updates);
        quests.consumeState(updates);
        runePouch.consumeState(updates);
        quiver.consumeState(updates);
        deposited.consumeState(updates);
        seedVault.consumeState(updates);
        potionStorage.consumeState(updates);
        achievementDiary.consumeState(updates);
        slayerTask.consumeState(updates);
        combatAchievements.consumeState(updates);
        farmingPatches.consumeState(updates);
        accountType.consumeState(updates);
        collectionLogV2Manager.consumeClogItems(updates);
        List<SyncEvent> events = pendingEvents.drain(playerName);
        if (!events.isEmpty()) {
            updates.put("events", events);
        }

        CompletableFuture<HttpRequestService.HttpResponse> request;
        try {
            request = httpRequestService.post(getUpdateUrl(), token, updates);
        } catch (RuntimeException e) {
            request = CompletableFuture.completedFuture(new HttpRequestService.HttpResponse(false, -1, e.toString(), 0));
        }
        return request.handle((response, error) -> {
            if (error == null && response.isSuccessful()) {
                collectionLogV2Manager.clearClogItems();
                return SyncResult.of(SyncResult.Status.SUCCESS);
            }

            // Not sent: queue it all again for the next sync.
            restoreStateIfNothingUpdated();
            pendingEvents.restore(events);
            if (error != null) {
                log.warn("Sync failed: {}", error.toString());
                return SyncResult.of(SyncResult.Status.FAILED);
            }
            // It is OK if the token is later revoked/rotated: the update gets a 401, which forces the
            // next sync to verify again.
            if (response.getCode() == 401) {
                lastVerifiedPlayerName = null;
            }
            if (response.getCode() == 429) {
                return SyncResult.rateLimited(response.getRetryAfterSeconds());
            }
            return SyncResult.of(SyncResult.Status.FAILED);
        });
    }

    private boolean needsVerification(String playerName, String target) {
        return !playerName.equalsIgnoreCase(lastVerifiedPlayerName) || !target.equals(lastVerifiedTarget);
    }

    /** Completes with the login_name the token resolves to server-side, or null if the token is invalid/unreachable. */
    private CompletableFuture<String> verifyLoginName(String token) {
        String url = baseUrl() + "/api/am-i-logged-in";

        return httpRequestService.get(url, token).thenApply(response -> {
            if (!response.isSuccessful()) return null;
            try {
                JsonObject body = gson.fromJson(response.getBody(), JsonObject.class);
                return body != null && body.has("login_name") ? body.get("login_name").getAsString() : null;
            } catch (Exception e) {
                log.warn("Failed to parse am-i-logged-in response: {}", e.toString());
                return null;
            }
        });
    }

    // NOTE: These states should only be restored if a new update did not come in at some point before calling this
    private void restoreStateIfNothingUpdated() {
        resendSnapshot();
        sharedBank.restoreState();
        deposited.restoreState();
    }

    /**
     * Queues every last-known value to be sent again. Leaves out the deposit-box accumulator (it
     * would double-count) and the shared bank (only sent once the game confirms a save).
     */
    private void resendSnapshot() {
        inventory.restoreState();
        bank.restoreState();
        equipment.restoreState();
        skills.restoreState();
        quests.restoreState();
        runePouch.restoreState();
        quiver.restoreState();
        seedVault.restoreState();
        potionStorage.restoreState();
        achievementDiary.restoreState();
        slayerTask.restoreState();
        combatAchievements.restoreState();
        farmingPatches.restoreState();
        accountType.restoreState();
    }

    public void reportSlayerTaskCompletion(SlayerTaskCompletion event) {
        pendingEvents.add(event);
    }

    public void reportClueCompletion(ClueCompletion event) {
        pendingEvents.add(event);
    }

    private String baseUrl() {
        return httpRequestService.getBaseUrl();
    }

    private String getUpdateUrl() {
        return String.format("%s/api/update", baseUrl());
    }

    /** Client-thread only. Seasonal, Deadman, beta and similar worlds are never synced. */
    public boolean isBadWorldType() {
        EnumSet<WorldType> worldTypes = client.getWorldType();
        for (WorldType worldType : worldTypes) {
            if (worldType == WorldType.SEASONAL ||
                    worldType == WorldType.DEADMAN ||
                    worldType == WorldType.TOURNAMENT_WORLD ||
                    worldType == WorldType.PVP_ARENA ||
                    worldType == WorldType.BETA_WORLD ||
                    worldType == WorldType.QUEST_SPEEDRUNNING) {
                return true;
            }
        }

        return false;
    }
}
