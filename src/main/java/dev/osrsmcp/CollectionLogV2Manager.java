package dev.osrsmcp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.inject.Singleton;

/**
 * Collection log items seen since the last successful sync. They build up until that sync
 * succeeds (and survive a failed one); the logout flush sends them before the character changes,
 * and anything left for a different character is discarded rather than sent under the wrong one.
 */
@Singleton
public class CollectionLogV2Manager {
    // item id -> quantity
    private final Map<Integer, Integer> clogItems = new HashMap<>();
    private String owner;

    public synchronized void storeClogItem(String playerName, int itemId, int quantity) {
        if (quantity <= 0 || playerName == null) return;
        if (!playerName.equals(owner)) {
            clogItems.clear();
            owner = playerName;
        }
        clogItems.put(itemId, quantity);
    }

    public synchronized void consumeClogItems(Map<String, Object> updates) {
        if (clogItems.isEmpty()) return;
        if (!Objects.equals(owner, updates.get("name"))) {
            clogItems.clear();
            return;
        }
        List<Integer> result = new ArrayList<>(clogItems.size() * 2);
        for (Map.Entry<Integer, Integer> item : clogItems.entrySet()) {
            result.add(item.getKey());
            result.add(item.getValue());
        }
        updates.put("collection_log_v2", result);
    }

    public synchronized void clearClogItems() {
        clogItems.clear();
    }
}
