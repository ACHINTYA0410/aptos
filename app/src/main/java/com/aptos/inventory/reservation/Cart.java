package com.aptos.inventory.reservation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.aptos.inventory.allocation.OrderLine;
import com.aptos.inventory.api.BadRequest;

/** A validated cart: where the customer is and what they want. */
public record Cart(double customerLat, double customerLon, List<OrderLine> lines) {

    static final int MAX_LINES = 20;
    static final int MAX_QTY = 100;

    /** The JSON shape: {"customer": {"lat": .., "lon": ..}, "lines": [{"sku": .., "qty": ..}]}. */
    public record Request(Customer customer, List<Line> lines) {}

    public record Customer(Double lat, Double lon) {}

    public record Line(String sku, Integer qty) {}

    /** Rejects anything the allocator should never see. One SKU per line, so lines never merge silently. */
    public static Cart from(Request request) {
        if (request == null || request.customer() == null
                || request.customer().lat() == null || request.customer().lon() == null) {
            throw new BadRequest("customer.lat and customer.lon are required");
        }
        double lat = request.customer().lat();
        double lon = request.customer().lon();
        if (lat < -90 || lat > 90 || lon < -180 || lon > 180) {
            throw new BadRequest("customer location out of range");
        }
        if (request.lines() == null || request.lines().isEmpty() || request.lines().size() > MAX_LINES) {
            throw new BadRequest("lines must have 1 to " + MAX_LINES + " entries");
        }
        List<OrderLine> lines = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Line line : request.lines()) {
            if (line == null || line.sku() == null || line.sku().isBlank()) {
                throw new BadRequest("every line needs a sku");
            }
            if (line.qty() == null || line.qty() < 1 || line.qty() > MAX_QTY) {
                throw new BadRequest("qty must be 1 to " + MAX_QTY + " for sku " + line.sku());
            }
            if (!seen.add(line.sku())) {
                throw new BadRequest("sku " + line.sku() + " appears on more than one line");
            }
            lines.add(new OrderLine(line.sku(), line.qty()));
        }
        return new Cart(lat, lon, List.copyOf(lines));
    }
}
