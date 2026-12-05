package dev.osrsmcp;

import com.google.inject.Provides;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.events.*;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ClientShutdown;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.task.Schedule;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.util.ImageUtil;
import javax.inject.Inject;
import java.awt.image.BufferedImage;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

@Slf4j
@PluginDescriptor(
        name = "OSRS MCP Tracker"
)
public class OsrsMcpPlugin extends Plugin {
    @Inject
    private Client client;
    @Inject
    private DataManager dataManager;
    @Inject
    private ItemManager itemManager;
    @Inject
    private CollectionLogWidgetSubscriber collectionLogWidgetSubscriber;
    @Inject
    private SyncController syncController;
    @Inject
    private ClientThread clientThread;
    @Inject
    private ClientToolbar clientToolbar;
    private OsrsMcpPanel panel;
    private NavigationButton navigationButton;
    private int itemsDeposited = 0;
    private boolean cachePotions = false;
    private Set<Integer> potionStoreVars;
    // Cached every tick on the client thread, so the logout flush (and a shutdown, which isn't on
    // the client thread) still know whose data they're sending after the local player has gone.
    private String lastPlayerName;
    private boolean lastWorldWasBad;
    /**
     * Game ticks since logging in (or hopping). Varps arrive in a burst just after login, which
     * would look like quest/diary progress, so completions are only acted on once this settles.
     */
    private int ticksSinceLogin = 0;
    private static final int SETTLE_TICKS = 5;
    /** Last real (unboosted) level seen per skill, to tell a level-up apart from ordinary XP gain. */
    private final Map<Skill, Integer> lastLevels = new EnumMap<>(Skill.class);
    /**
     * How often polled state is re-read and the scheduler asked whether a sync is due. The sync
     * itself is hourly (see {@link SyncScheduler}); this only sets how promptly it fires.
     */
    private static final int SECONDS_BETWEEN_SYNC_CHECKS = 30;
    private static final int DEPOSIT_ITEM = 12582914;
    private static final int DEPOSIT_INVENTORY = 12582916;
    private static final int DEPOSIT_EQUIPMENT = 12582918;
    private static final int CHATBOX_ENTERED = 681;
    private static final int GROUP_STORAGE_LOADER = 293;

    @Override
    protected void startUp() throws Exception {
        collectionLogWidgetSubscriber.startUp();

        panel = new OsrsMcpPanel(syncController, this::syncNow);
        BufferedImage icon = ImageUtil.resizeImage(ImageUtil.loadImageResource(getClass(), "panel_icon.png"), 16, 16);
        navigationButton = NavigationButton.builder()
                .tooltip("OSRS MCP Tracker")
                .icon(icon)
                .priority(10)
                .panel(panel)
                .build();
        clientToolbar.addNavigation(navigationButton);

        log.info("OSRS MCP Tracker v{} started!", PluginVersion.get());
    }

    @Override
    protected void shutDown() throws Exception {
        // Turning the plugin off mid-session counts as a logout: send what hasn't been synced yet.
        flushAndEndSession();
        collectionLogWidgetSubscriber.shutDown();
        clientToolbar.removeNavigation(navigationButton);
        panel.shutDown();
        cachePotions = false;
        potionStoreVars = null;
        log.info("OSRS MCP Tracker stopped!");
    }

    /**
     * Runs on the client thread (no {@code asynchronous}), where reading varbits/varps is allowed and
     * takes microseconds. Re-reads the polled state, then hands off to {@link SyncController}, which
     * does any HTTP on a background thread - so this never blocks the game.
     */
    @Schedule(
            period = SECONDS_BETWEEN_SYNC_CHECKS,
            unit = ChronoUnit.SECONDS
    )
    public void pollAndMaybeSync() {
        if (doNotUseThisData())
            return;
        String playerName = client.getLocalPlayer().getName();
        refreshPolledState(playerName);
        // Miniquests award no quest points, so the QP varp doesn't catch them - this poll does.
        syncOnMilestone(playerName, refreshQuests(playerName), refreshDiary(playerName));
        syncController.onLoggedIn();
        if (!dataManager.isBadWorldType()) {
            syncController.maybeSyncScheduled(playerName);
        }
    }

    /** "Sync now" from the panel (EDT): read fresh state on the client thread, then sync in the background. */
    private void syncNow() {
        clientThread.invokeLater(() -> {
            if (doNotUseThisData() || dataManager.isBadWorldType()) return;
            String playerName = client.getLocalPlayer().getName();
            refreshPolledState(playerName);
            refreshQuests(playerName);
            refreshDiary(playerName);
            syncController.request(playerName, SyncController.Trigger.MANUAL);
        });
    }

    private void refreshPolledState(String playerName) {
        dataManager.getRunePouch().update(new RunePouchState(playerName, client));
        dataManager.getQuiver().update(new QuiverState(playerName, client, itemManager));
        dataManager.getCombatAchievements().update(new CombatAchievementsState(playerName, client));
        dataManager.getFarmingPatches().update(FarmingPatchState.fromClient(playerName, client));
        refreshSlayerTask(playerName);
        refreshAccountType(playerName);
    }

    /** Re-reads quest states; true if a quest was finished since the last (settled) read. */
    private boolean refreshQuests(String playerName) {
        QuestState previous = (QuestState) dataManager.getQuests().mostRecentState();
        QuestState current = new QuestState(playerName, client);
        dataManager.getQuests().update(current);
        return isSettled() && current.completedAnySince(previous);
    }

    /** Re-reads diary progress; true if a diary task was completed since the last (settled) read. */
    private boolean refreshDiary(String playerName) {
        AchievementDiaryState previous = (AchievementDiaryState) dataManager.getAchievementDiary().mostRecentState();
        AchievementDiaryState current = new AchievementDiaryState(playerName, client);
        dataManager.getAchievementDiary().update(current);
        return isSettled() && current.progressedSince(previous);
    }

    /** A finished quest or diary task is worth syncing straight away rather than waiting for the hour. */
    private void syncOnMilestone(String playerName, boolean questCompleted, boolean diaryProgressed) {
        if (dataManager.isBadWorldType()) return;
        if (questCompleted) {
            syncController.request(playerName, SyncController.Trigger.QUEST_COMPLETED);
        } else if (diaryProgressed) {
            syncController.request(playerName, SyncController.Trigger.DIARY_PROGRESS);
        }
    }

    private boolean isSettled() {
        return ticksSinceLogin >= SETTLE_TICKS;
    }

    @Subscribe
    public void onGameStateChanged(GameStateChanged event) {
        GameState state = event.getGameState();
        if (state == GameState.LOGIN_SCREEN || state == GameState.HOPPING) {
            ticksSinceLogin = 0;
        }
        if (state == GameState.LOGIN_SCREEN) {
            lastLevels.clear(); // the next login may be a different character
        }
        if (state == GameState.LOGGED_IN) {
            syncController.onLoggedIn();
        } else if (state == GameState.LOGIN_SCREEN) {
            // Hopping and loading screens pass through other states, never LOGIN_SCREEN, so this
            // is a real logout (or a disconnect that dropped back to the login screen).
            flushAndEndSession();
        }
    }

    /**
     * Closing the window while logged in never reaches the login screen, and RuneLite doesn't shut
     * plugins down on exit - so without this the most common way of quitting would lose the flush.
     */
    @Subscribe
    public void onClientShutdown(ClientShutdown event) {
        String playerName = lastPlayerName;
        lastPlayerName = null;
        if (playerName != null && !lastWorldWasBad) {
            event.waitFor(syncController.flushOnExit(playerName));
        }
    }

    private void flushAndEndSession() {
        String playerName = lastPlayerName;
        if (playerName != null && !lastWorldWasBad) {
            syncController.request(playerName, SyncController.Trigger.LOGOUT);
        }
        syncController.onLoggedOut();
        lastPlayerName = null;
    }

    @Subscribe
    public void onVarbitChanged(VarbitChanged event) {
        if (doNotUseThisData()) return;

        if (event.getVarbitId() == VarbitID.IRONMAN) {
            refreshAccountType(client.getLocalPlayer().getName());
        }

        final int varpId = event.getVarpId();
        if (varpId == VarPlayerID.DIZANAS_QUIVER_TEMP_AMMO || varpId == VarPlayerID.DIZANAS_QUIVER_TEMP_AMMO_AMOUNT) {
            String playerName = client.getLocalPlayer().getName();
            dataManager.getQuiver().update(new QuiverState(playerName, client, itemManager));
        }

        boolean questPointsChanged = varpId == VarPlayerID.QP;
        boolean diaryChanged = AchievementDiaryState.isDiaryVarp(varpId)
                || AchievementDiaryState.isDiaryVarbit(event.getVarbitId());
        if (isSettled() && (questPointsChanged || diaryChanged)) {
            // Deferred: reading quest states runs client scripts, which shouldn't happen inside a
            // var-change callback. invokeLater still runs on the client thread, later this tick.
            clientThread.invokeLater(() -> {
                if (doNotUseThisData()) return;
                String playerName = client.getLocalPlayer().getName();
                syncOnMilestone(playerName,
                        questPointsChanged && refreshQuests(playerName),
                        diaryChanged && refreshDiary(playerName));
            });
        }

        if (varpId == VarPlayerID.SLAYER_TARGET) {
            handleSlayerTaskChange(client.getLocalPlayer().getName());
        } else if (varpId == VarPlayerID.SLAYER_COUNT) {
            refreshSlayerTask(client.getLocalPlayer().getName());
        }

        if (potionStoreVars != null && potionStoreVars.contains(varpId)) {
            cachePotions = true;
        }
    }

    @Subscribe
    public void onClientTick(ClientTick event) {
        if (cachePotions) {
            cachePotions = false;
            updatePotionStorage();

            Widget w = client.getWidget(InterfaceID.Bankmain.POTIONSTORE_ITEMS);
            if (w != null && potionStoreVars == null) {
                int[] trigger = w.getVarTransmitTrigger();
                potionStoreVars = new HashSet<>();
                for (int varId : trigger) {
                    potionStoreVars.add(varId);
                }
            }
        }
    }

    @Subscribe
    public void onGameTick(GameTick gameTick) {
        --itemsDeposited;
        Player localPlayer = client.getLocalPlayer();
        if (localPlayer != null && localPlayer.getName() != null) {
            lastPlayerName = localPlayer.getName();
            lastWorldWasBad = dataManager.isBadWorldType();
            if (ticksSinceLogin < SETTLE_TICKS - 1) {
                ++ticksSinceLogin;
            } else if (ticksSinceLogin == SETTLE_TICKS - 1) {
                // The login var burst is over: take a clean quest/diary baseline to diff against
                // (still unsettled while reading, so this never counts as a completion).
                refreshQuests(lastPlayerName);
                refreshDiary(lastPlayerName);
                ticksSinceLogin = SETTLE_TICKS;
            }
        }

        Widget groupStorageLoaderText = client.getWidget(GROUP_STORAGE_LOADER, 1);
        if (groupStorageLoaderText != null) {
            if (groupStorageLoaderText.getText().equalsIgnoreCase("saving...")) {
                dataManager.getSharedBank().commitTransaction();
            }
        }
    }

    @Subscribe
    public void onStatChanged(StatChanged statChanged) {
        if (doNotUseThisData())
            return;
        String playerName = client.getLocalPlayer().getName();
        dataManager.getSkills().update(new SkillState(playerName, client));

        // Every XP drop fires this; only a real level going up is worth an immediate sync. The
        // login burst (each skill reported once) just records the baseline.
        Integer previousLevel = lastLevels.put(statChanged.getSkill(), statChanged.getLevel());
        boolean levelledUp = previousLevel != null && statChanged.getLevel() > previousLevel;
        if (levelledUp && isSettled() && !dataManager.isBadWorldType()) {
            syncController.request(playerName, SyncController.Trigger.LEVEL_UP);
        }
    }

    @Subscribe
    public void onItemContainerChanged(ItemContainerChanged event) {
        if (doNotUseThisData())
            return;
        String playerName = client.getLocalPlayer().getName();
        final int id = event.getContainerId();
        ItemContainer container = event.getItemContainer();

        if (id == InventoryID.BANK) {
            dataManager.getDeposited().reset();
            dataManager.getBank().update(new ItemContainerState(playerName, container, itemManager));
        } else if (id == InventoryID.SEED_VAULT) {
            dataManager.getSeedVault().update(new ItemContainerState(playerName, container, itemManager));
        } else if (id == InventoryID.INV) {
            ItemContainerState previousInventoryState = (ItemContainerState) dataManager.getInventory().mostRecentState();
            ItemContainerState newInventoryState = new ItemContainerState(playerName, container, itemManager, 28);
            if (itemsDeposited > 0) {
                updateDeposited(newInventoryState, previousInventoryState);
            }
            if (previousInventoryState != null) {
                detectClueCompletions(playerName, previousInventoryState, newInventoryState);
            }

            dataManager.getInventory().update(newInventoryState);
        } else if (id == InventoryID.WORN) {
            ItemContainerState newEquipmentState = new ItemContainerState(playerName, container, itemManager, 14);
            if (itemsDeposited > 0) {
                updateDeposited(newEquipmentState, (ItemContainerState) dataManager.getEquipment().mostRecentState());
            }

            dataManager.getEquipment().update(newEquipmentState);
        } else if (id == InventoryID.INV_GROUP_TEMP) {
            dataManager.getSharedBank().update(new ItemContainerState(playerName, container, itemManager));
        }
    }

    @Subscribe
    private void onScriptPreFired(ScriptPreFired event) {
        if (doNotUseThisData()) return;
        if (event.getScriptId() == ScriptID.BANKMAIN_FINISHBUILDING) {
            cachePotions = true;
        }
    }

    @Subscribe
    private void onScriptPostFired(ScriptPostFired event) {
        if (event.getScriptId() == CHATBOX_ENTERED && client.getWidget(InterfaceID.BankDepositbox.INVENTORY) != null) {
            itemsMayHaveBeenDeposited();
        }
    }

    @Subscribe
    private void onMenuOptionClicked(MenuOptionClicked event) {
        final int param1 = event.getParam1();
        final MenuAction menuAction = event.getMenuAction();
        if (menuAction == MenuAction.CC_OP) {
            if (param1 == DEPOSIT_ITEM || param1 == DEPOSIT_INVENTORY || param1 == DEPOSIT_EQUIPMENT) {
                itemsMayHaveBeenDeposited();
            }
        }
    }

    private void itemsMayHaveBeenDeposited() {
        // NOTE: In order to determine if an item has gone through the deposit box we first detect if any of the menu
        // actions were performed OR a custom amount was entered while the deposit box inventory widget was opened.
        // Then we allow up to two game ticks were an inventory changed event can occur and at that point we assume
        // it must have been caused by the action detected just before. We can't check the inventory at the time of
        // either interaction since the inventory may have not been updated yet. We also cannot just check that the deposit
        // box window is open in the item container event since it is possible for a player to close the widget before
        // the event handler is called.
        itemsDeposited = 2;
    }

    private void handleSlayerTaskChange(String playerName) {
        SlayerTaskState previousTask = (SlayerTaskState) dataManager.getSlayerTask().mostRecentState();
        int newTaskId = client.getVarpValue(VarPlayerID.SLAYER_TARGET);

        boolean taskChanged = previousTask != null && previousTask.taskId != newTaskId;
        if (taskChanged) {
            int amountCompleted = previousTask.getInitialAmount() - previousTask.getAmountRemaining();
            String outcome = SlayerTaskState.inferOutcome(previousTask.getAmountRemaining());
            dataManager.reportSlayerTaskCompletion(new SlayerTaskCompletion(
                    playerName, previousTask.getTask(), previousTask.getMaster(), amountCompleted, outcome));
        }

        refreshSlayerTask(playerName);

        // A new (or finished) task is worth syncing straight away rather than waiting for the hour.
        // Kill-by-kill SLAYER_COUNT changes don't come through here, and the first varp load after
        // logging in has no previous task, so neither triggers a sync.
        if (taskChanged && !dataManager.isBadWorldType()) {
            syncController.request(playerName, SyncController.Trigger.SLAYER_TASK_CHANGE);
        }
    }

    private void refreshSlayerTask(String playerName) {
        SlayerTaskState newTask = SlayerTaskState.fromClient(playerName, client);
        if (newTask != null) {
            dataManager.getSlayerTask().update(newTask);
        }
    }

    private void refreshAccountType(String playerName) {
        AccountTypeState accountType = AccountTypeState.fromClient(playerName, client);
        if (accountType != null) {
            dataManager.getAccountType().update(accountType);
        }
    }

    private void detectClueCompletions(String playerName, ItemContainerState previous, ItemContainerState current) {
        ItemContainerState added = previous.whatGotRemoved(current);
        if (added == null) return;

        for (Integer itemId : added.getItemMap().keySet()) {
            String tier = ClueTierMapper.tierForCasketItemId(itemId);
            if (tier != null) {
                dataManager.reportClueCompletion(new ClueCompletion(playerName, tier));
            }
        }
    }

    private void updateDeposited(ItemContainerState newState, ItemContainerState previousState) {
        ItemContainerState deposited = newState.whatGotRemoved(previousState);
        dataManager.getDeposited().update(deposited);
    }

    private void updatePotionStorage() {
        Player player = client.getLocalPlayer();

        if (player != null) {
            PotionStorageState potionStorageState = PotionStorageState.fromClient(player.getName(), client, itemManager);
            dataManager.getPotionStorage().update(potionStorageState);
        }
    }

    private boolean doNotUseThisData() {
        return client.getGameState() != GameState.LOGGED_IN || client.getLocalPlayer() == null;
    }

    @Provides
    OsrsMcpConfig provideConfig(ConfigManager configManager) {
        return configManager.getConfig(OsrsMcpConfig.class);
    }
}
