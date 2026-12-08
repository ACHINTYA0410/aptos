package com.aptos.inventory.allocation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

import com.aptos.inventory.allocation.AllocationResult.Plan;
import com.aptos.inventory.allocation.AllocationResult.Shortage;

class OptimalAllocatorTest {

    final OptimalAllocator optimal = new OptimalAllocator();
    final GreedyAllocator greedy = new GreedyAllocator();

    static Candidate node(String id, double km, Object... skuQty) {
        Map<String, Integer> available = new HashMap<>();
        for (int i = 0; i < skuQty.length; i += 2) {
            available.put((String) skuQty[i], (Integer) skuQty[i + 1]);
        }
        return new Candidate(id, km, available);
    }

    static List<OrderLine> order(Object... skuQty) {
        List<OrderLine> lines = new ArrayList<>();
        for (int i = 0; i < skuQty.length; i += 2) {
            lines.add(new OrderLine((String) skuQty[i], (Integer) skuQty[i + 1]));
        }
        return lines;
    }

    static List<String> nodesOf(AllocationResult result) {
        return ((Plan) result).shipments().stream().map(Shipment::nodeId).toList();
    }

    @Test
    void briefExampleShipsOnceFromTheFartherWarehouse() {
        List<Candidate> nodes = List.of(
                node("W1", 10, "A", 5, "B", 5),
                node("S7", 5, "C", 5),
                node("W2", 40, "A", 5, "B", 5, "C", 5));
        List<OrderLine> lines = order("A", 1, "B", 1, "C", 1);

        AllocationResult ours = optimal.allocate(lines, nodes);
        AllocationResult baseline = greedy.allocate(lines, nodes);

        assertThat(nodesOf(ours)).containsExactly("W2");
        assertThat(nodesOf(baseline)).containsExactlyInAnyOrder("W1", "S7");
        assertThat(((Plan) ours).explanation())
                .contains("1 shipment from W2")
                .contains("Runner-up: 2 shipments from S7+W1 (15.0 km), lost: 2 shipments vs 1");
    }

    @Test
    void safetyStockExampleSkipsTheStoreThatCanOnlyPartlyServe() {
        // S7 has 3 of A with safety stock 2, so only 1 is sellable (the caller subtracts safety stock).
        List<Candidate> nodes = List.of(node("S7", 1, "A", 1), node("W2", 40, "A", 5));

        assertThat(nodesOf(optimal.allocate(order("A", 2), nodes))).containsExactly("W2");
    }

    @Test
    void shortageNamesTheSkuNoSubsetCanCover() {
        List<Candidate> nodes = List.of(node("W1", 1, "A", 5, "B", 1), node("W2", 2, "B", 1));

        assertThat(optimal.allocate(order("A", 2, "B", 3), nodes)).isEqualTo(new Shortage("B"));
    }

    @Test
    void twoWeakNodesTogetherBeatSplittingThreeWays() {
        // Nobody has 4 of A alone; S1 and S2 are each "dominated" by W1 but together they cover it.
        List<Candidate> nodes = List.of(node("W1", 50, "A", 3), node("S1", 1, "A", 2), node("S2", 2, "A", 2));

        assertThat(nodesOf(optimal.allocate(order("A", 4), nodes))).containsExactly("S1", "S2");
    }

    @Test
    void sameShipmentsLosesOnDistance() {
        List<Candidate> nodes = List.of(node("W1", 10, "A", 1), node("W2", 28, "A", 1));

        Plan plan = (Plan) optimal.allocate(order("A", 1), nodes);

        assertThat(nodesOf(plan)).containsExactly("W1");
        assertThat(plan.explanation()).contains("lost: same shipments, +18.0 km");
    }

    @Test
    void equalScoresAlwaysPickTheSamePlan() {
        List<Candidate> nodes = new ArrayList<>(List.of(
                node("N3", 10, "A", 1), node("N1", 10, "A", 1), node("N2", 10, "A", 1), node("N4", 10, "A", 1)));
        Random random = new Random(1);
        for (int run = 0; run < 1000; run++) {
            Collections.shuffle(nodes, random);
            assertThat(nodesOf(optimal.allocate(order("A", 2), nodes))).containsExactly("N1", "N2");
        }
    }

    @Test
    void largeNetworkFinishesWithinBudget() {
        Random random = new Random(7);
        List<Candidate> nodes = new ArrayList<>();
        for (int n = 0; n < 205; n++) {
            Map<String, Integer> available = new HashMap<>();
            for (int s = 0; s < 50; s++) {
                if (random.nextInt(4) == 0) {
                    available.put("SKU" + s, random.nextInt(3));
                }
            }
            nodes.add(new Candidate("N" + n, random.nextDouble() * 500, available));
        }
        List<OrderLine> lines = order("SKU1", 2, "SKU7", 1, "SKU13", 2, "SKU21", 1, "SKU42", 2);
        optimal.allocate(lines, nodes); // warm up the JIT

        long started = System.nanoTime();
        AllocationResult result = optimal.allocate(lines, nodes);
        long millis = (System.nanoTime() - started) / 1_000_000;

        assertThat(result).isInstanceOf(Plan.class);
        assertThat(millis).isLessThan(50 + 25); // the budget plus slack for building the plan
    }

    @Test
    void budgetExhaustionFallsBackAndSaysSo() {
        // A zero budget can't finish any search: the explanation must admit the fallback.
        OptimalAllocator noTime = new OptimalAllocator(java.time.Duration.ZERO);
        List<Candidate> nodes = new ArrayList<>();
        for (int n = 0; n < 30; n++) {
            nodes.add(node("N" + n, n, "A", 1, "B", 1));
        }

        Plan plan = (Plan) noTime.allocate(order("A", 5, "B", 5), nodes);

        assertThat(plan.explanation()).contains("budget");
        assertThat(plan.shipments().stream().flatMap(s -> s.lines().stream()).mapToInt(OrderLine::qty).sum()).isEqualTo(10);
    }

    @Test
    void cappedSearchThatLosesToGreedyOnDistanceReturnsGreedy() {
        // G1 and G2 are close but each holds only part of a line, so the shortlist ranks them
        // below MAX_CANDIDATES far nodes that each cover one line whole. The search never sees
        // G1/G2 and finds a 2-shipment plan 200 km away; greedy finds 2 shipments 3 km away.
        // Same shipment count, greedy shorter: comparePlans must hand back greedy's plan.
        List<Candidate> nodes = new ArrayList<>();
        nodes.add(node("G1", 1, "A", 1, "B", 1));
        nodes.add(node("G2", 2, "A", 1, "B", 1));
        for (int n = 0; n < OptimalAllocator.MAX_CANDIDATES; n++) {
            nodes.add(node(String.format("D%02d", n), 100, n % 2 == 0 ? "A" : "B", 2));
        }
        OptimalAllocator ampleTime = new OptimalAllocator(java.time.Duration.ofSeconds(5));

        Plan plan = (Plan) ampleTime.allocate(order("A", 2, "B", 2), nodes);

        assertThat(nodesOf(plan)).containsExactly("G1", "G2");
        assertThat(plan.totalDistanceKm()).isEqualTo(3.0);
        assertThat(plan.explanation()).contains("greedy beat the bounded search (capped node list)");
    }
}
