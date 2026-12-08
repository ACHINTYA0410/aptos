package com.aptos.inventory.allocation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.aptos.inventory.allocation.AllocationResult.Plan;
import com.aptos.inventory.allocation.AllocationResult.Shortage;

/**
 * The baseline: line by line, take units from the nearest node that still has some.
 * Fast and simple, but blind to shipment count: it happily splits an order that one
 * farther node could have shipped whole.
 */
public class GreedyAllocator implements Allocator {

    @Override
    public AllocationResult allocate(List<OrderLine> lines, List<Candidate> candidates) {
        List<Candidate> nearestFirst = new ArrayList<>(candidates);
        nearestFirst.sort(Comparator.comparingDouble(Candidate::distanceKm).thenComparing(Candidate::nodeId));

        // Units already promised to earlier lines, per node and SKU.
        Map<String, Map<String, Integer>> used = new HashMap<>();
        Map<Candidate, List<OrderLine>> taken = new LinkedHashMap<>();

        for (OrderLine line : lines) {
            int need = line.qty();
            for (Candidate node : nearestFirst) {
                if (need == 0) {
                    break;
                }
                int alreadyUsed = used.computeIfAbsent(node.nodeId(), k -> new HashMap<>()).getOrDefault(line.sku(), 0);
                int take = Math.min(need, node.available(line.sku()) - alreadyUsed);
                if (take > 0) {
                    used.get(node.nodeId()).merge(line.sku(), take, Integer::sum);
                    taken.computeIfAbsent(node, k -> new ArrayList<>()).add(new OrderLine(line.sku(), take));
                    need -= take;
                }
            }
            if (need > 0) {
                return new Shortage(line.sku());
            }
        }

        List<Shipment> shipments = new ArrayList<>();
        double total = 0;
        for (Map.Entry<Candidate, List<OrderLine>> e : taken.entrySet()) {
            shipments.add(new Shipment(e.getKey().nodeId(), e.getKey().distanceKm(), e.getValue()));
            total += e.getKey().distanceKm();
        }
        shipments.sort(Comparator.comparingDouble(Shipment::distanceKm).thenComparing(Shipment::nodeId));
        return new Plan(shipments, total, "greedy: nearest node with stock, line by line");
    }
}
