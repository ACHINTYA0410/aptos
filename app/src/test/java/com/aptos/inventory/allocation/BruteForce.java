package com.aptos.inventory.allocation;

import java.util.ArrayList;
import java.util.List;

/**
 * Test-only reference solver: tries every node subset (2^n, so small n only) and keeps the
 * best by (shipments, metres, sorted node ids). Returns null if no subset covers the order.
 */
final class BruteForce {

    record Best(int shipments, long metres, List<String> ids) {}

    private BruteForce() {}

    static Best solve(List<OrderLine> lines, List<Candidate> nodes) {
        Best best = null;
        for (int mask = 1; mask < (1 << nodes.size()); mask++) {
            List<Candidate> subset = new ArrayList<>();
            for (int i = 0; i < nodes.size(); i++) {
                if ((mask & (1 << i)) != 0) {
                    subset.add(nodes.get(i));
                }
            }
            if (!covers(lines, subset)) {
                continue;
            }
            long metres = subset.stream().mapToLong(c -> Math.round(c.distanceKm() * 1000)).sum();
            List<String> ids = subset.stream().map(Candidate::nodeId).sorted().toList();
            Best candidate = new Best(subset.size(), metres, ids);
            if (best == null || better(candidate, best)) {
                best = candidate;
            }
        }
        return best;
    }

    private static boolean covers(List<OrderLine> lines, List<Candidate> subset) {
        for (OrderLine line : lines) {
            if (subset.stream().mapToInt(c -> c.available(line.sku())).sum() < line.qty()) {
                return false;
            }
        }
        return true;
    }

    private static boolean better(Best a, Best b) {
        if (a.shipments() != b.shipments()) {
            return a.shipments() < b.shipments();
        }
        if (a.metres() != b.metres()) {
            return a.metres() < b.metres();
        }
        return String.join(",", a.ids()).compareTo(String.join(",", b.ids())) < 0;
    }
}
