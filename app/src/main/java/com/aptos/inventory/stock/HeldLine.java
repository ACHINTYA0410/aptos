package com.aptos.inventory.stock;

import java.util.Comparator;

/** Units of one SKU held (or sold) at one node. */
public record HeldLine(String nodeId, String sku, int qty) {

    /** The one lock order used everywhere a transaction touches several stock rows. */
    public static final Comparator<HeldLine> LOCK_ORDER =
            Comparator.comparing(HeldLine::nodeId).thenComparing(HeldLine::sku);
}
