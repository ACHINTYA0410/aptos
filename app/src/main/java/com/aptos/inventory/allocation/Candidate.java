package com.aptos.inventory.allocation;

import java.util.Map;

/**
 * A node that could ship part of the order.
 *
 * @param availableBySku units the node may sell online right now: safety stock and existing
 *                       holds are already subtracted
 */
public record Candidate(String nodeId, double distanceKm, Map<String, Integer> availableBySku) {

    public int available(String sku) {
        return availableBySku.getOrDefault(sku, 0);
    }
}
