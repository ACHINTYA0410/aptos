package com.aptos.inventory.allocation;

import java.util.List;

/** Either a plan that covers the whole order, or the first SKU the candidates cannot cover. */
public sealed interface AllocationResult {

    /**
     * @param totalDistanceKm sum over shipments of node-to-customer distance (one trip per shipment)
     */
    record Plan(List<Shipment> shipments, double totalDistanceKm, String explanation) implements AllocationResult {}

    record Shortage(String sku) implements AllocationResult {}
}
