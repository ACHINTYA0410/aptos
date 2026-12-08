package com.aptos.inventory.allocation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

import com.aptos.inventory.allocation.AllocationResult.Plan;
import com.aptos.inventory.allocation.AllocationResult.Shortage;

/**
 * Random small networks: the optimizer must agree with brute force and never lose to greedy.
 * One Random with a fixed seed generates every case in order, so a failing case number
 * comes back on every run.
 */
class AllocatorPropertiesTest {

    static final long SEED = 20261208L;
    static final int CASES = 2000;
    static final int MAX_LINES = 4;
    static final int MAX_NODES = 12;
    static final List<String> SKUS = List.of("A", "B", "C", "D", "E", "F");

    record Case(List<OrderLine> lines, List<Candidate> nodes) {}

    final OptimalAllocator optimal = new OptimalAllocator(Duration.ofSeconds(5));
    final GreedyAllocator greedy = new GreedyAllocator();

    @Test
    void optimizerMatchesBruteForceAndNeverLosesToGreedy() {
        Random random = new Random(SEED);
        for (int caseNo = 0; caseNo < CASES; caseNo++) {
            Case c = generate(random);
            try {
                check(c);
            } catch (AssertionError e) {
                throw new AssertionError("seed=" + SEED + " case=" + caseNo + " " + c, e);
            }
        }
    }

    private void check(Case c) {
        AllocationResult result = optimal.allocate(c.lines(), c.nodes());
        BruteForce.Best best = BruteForce.solve(c.lines(), c.nodes());

        if (best == null) {
            assertThat(result).isInstanceOf(Shortage.class);
            assertThat(greedy.allocate(c.lines(), c.nodes())).isInstanceOf(Shortage.class);
            return;
        }
        Plan plan = (Plan) result;
        long metres = plan.shipments().stream().mapToLong(s -> Math.round(s.distanceKm() * 1000)).sum();
        List<String> ids = plan.shipments().stream().map(Shipment::nodeId).sorted().toList();
        assertThat(new BruteForce.Best(plan.shipments().size(), metres, ids)).isEqualTo(best);

        Plan baseline = (Plan) greedy.allocate(c.lines(), c.nodes());
        assertThat(plan.shipments().size()).isLessThanOrEqualTo(baseline.shipments().size());
        assertNeverOverAllocatesAndCovers(plan, c);
        assertNeverOverAllocatesAndCovers(baseline, c);
    }

    private static void assertNeverOverAllocatesAndCovers(Plan plan, Case c) {
        Map<String, Candidate> byId = new HashMap<>();
        c.nodes().forEach(n -> byId.put(n.nodeId(), n));
        Map<String, Integer> shipped = new HashMap<>();
        for (Shipment s : plan.shipments()) {
            for (OrderLine line : s.lines()) {
                assertThat(line.qty()).isPositive().isLessThanOrEqualTo(byId.get(s.nodeId()).available(line.sku()));
                shipped.merge(line.sku(), line.qty(), Integer::sum);
            }
        }
        for (OrderLine line : c.lines()) {
            assertThat(shipped.get(line.sku())).isEqualTo(line.qty());
        }
    }

    /** 1-4 distinct SKUs of qty 1-4; 1-12 nodes at 0-200 whole km, each holding 0-4 of every SKU. */
    private static Case generate(Random random) {
        List<String> skus = new ArrayList<>(SKUS);
        Collections.shuffle(skus, random);
        int lineCount = 1 + random.nextInt(MAX_LINES);
        List<OrderLine> lines = new ArrayList<>();
        for (String sku : skus.subList(0, lineCount)) {
            lines.add(new OrderLine(sku, 1 + random.nextInt(4)));
        }

        int nodeCount = 1 + random.nextInt(MAX_NODES);
        List<Candidate> nodes = new ArrayList<>();
        for (int i = 0; i < nodeCount; i++) {
            int km = random.nextInt(201);
            Map<String, Integer> available = new LinkedHashMap<>();
            for (String sku : SKUS) {
                int qty = random.nextInt(5);
                if (qty > 0) {
                    available.put(sku, qty);
                }
            }
            nodes.add(new Candidate(String.format("N%02d", i), km, available));
        }
        return new Case(lines, nodes);
    }
}
