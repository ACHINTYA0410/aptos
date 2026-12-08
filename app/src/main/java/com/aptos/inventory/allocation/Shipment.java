package com.aptos.inventory.allocation;

import java.util.List;

/** Everything one node ships for an order. */
public record Shipment(String nodeId, double distanceKm, List<OrderLine> lines) {}
