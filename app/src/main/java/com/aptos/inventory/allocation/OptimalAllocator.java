package com.aptos.inventory.allocation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import com.aptos.inventory.allocation.AllocationResult.Plan;
import com.aptos.inventory.allocation.AllocationResult.Shortage;

/**
 * Fewest shipments first, then the shortest total distance, then the lowest node ids.
 *
 * A shipment is one node sending its part of the order, and total distance counts one trip
 * per shipment (node to customer). So the plan is really a choice of node SUBSET; once the
 * subset is fixed, filling each SKU from its nearest node in the subset is optimal.
 *
 * Search: iterative deepening on the subset size k = 1, 2, 3, ... The first k that has any
 * feasible subset is the minimum number of shipments. Within that k a depth-first search with
 * two prunes finds the shortest one:
 * - coverage: if the nodes still available to pick cannot supply what is missing, stop;
 * - distance: if this branch's lower bound is already worse than the runner-up, stop.
 * Bound: at most {@value #MAX_CANDIDATES} candidate nodes and a time budget (50 ms by
 * default). Past either, we keep the best plan found so far or fall back to greedy, and the
 * explanation says so. The result is never worse than greedy.
 */
public class OptimalAllocator implements Allocator {

    static final int MAX_CANDIDATES = 30;

    private final long budgetNanos;
    private final GreedyAllocator greedy = new GreedyAllocator();

    public OptimalAllocator() {
        this(Duration.ofMillis(50));
    }

    public OptimalAllocator(Duration budget) {
        this.budgetNanos = budget.toNanos();
    }

    @Override
    public AllocationResult allocate(List<OrderLine> lines, List<Candidate> candidates) {
        // Not enough stock anywhere: no subset can help.
        for (OrderLine line : lines) {
            int total = candidates.stream().mapToInt(c -> c.available(line.sku())).sum();
            if (total < line.qty()) {
                return new Shortage(line.sku());
            }
        }
        // Totals suffice, so greedy (which may split lines) always covers the order.
        Plan greedyPlan = (Plan) greedy.allocate(lines, candidates);

        List<Candidate> nodes = shortlist(lines, candidates);
        Search search = new Search(lines, nodes, System.nanoTime() + budgetNanos);
        int k = search.run();

        if (search.best == null) {
            String why = search.timedOut ? "search budget exhausted before any plan was found"
                    : "the " + nodes.size() + " shortlisted nodes cannot cover the order";
            return new Plan(greedyPlan.shipments(), greedyPlan.totalDistanceKm(), "fallback to greedy: " + why);
        }
        Plan plan = fill(lines, search.best.nodes);
        if (comparePlans(greedyPlan, plan) < 0) {
            return new Plan(greedyPlan.shipments(), greedyPlan.totalDistanceKm(),
                    "greedy beat the bounded search (" + (search.timedOut ? "budget exhausted" : "capped node list") + ")");
        }
        return new Plan(plan.shipments(), plan.totalDistanceKm(),
                explain(plan, k, search, greedyPlan, lines));
    }

    // ---- shortlist ------------------------------------------------------------------------

    /**
     * Drops nodes that hold none of the order's SKUs, then keeps the {@value #MAX_CANDIDATES}
     * most useful: most lines fully covered, then most units, then nearest, then id.
     * Dominated nodes are NOT dropped: two weaker nodes together may be needed.
     */
    private static List<Candidate> shortlist(List<OrderLine> lines, List<Candidate> candidates) {
        List<Candidate> useful = new ArrayList<>();
        for (Candidate c : candidates) {
            if (lines.stream().anyMatch(l -> c.available(l.sku()) > 0)) {
                useful.add(c);
            }
        }
        useful.sort(Comparator
                .comparingInt((Candidate c) -> -linesCovered(lines, c))
                .thenComparingInt(c -> -unitsCovered(lines, c))
                .thenComparingDouble(Candidate::distanceKm)
                .thenComparing(Candidate::nodeId));
        return useful.size() > MAX_CANDIDATES ? useful.subList(0, MAX_CANDIDATES) : useful;
    }

    private static int linesCovered(List<OrderLine> lines, Candidate c) {
        return (int) lines.stream().filter(l -> c.available(l.sku()) >= l.qty()).count();
    }

    private static int unitsCovered(List<OrderLine> lines, Candidate c) {
        return lines.stream().mapToInt(l -> Math.min(l.qty(), c.available(l.sku()))).sum();
    }

    // ---- search ---------------------------------------------------------------------------

    /** A feasible node subset and its score. Distances are whole metres so ties compare exactly. */
    private record Choice(List<Candidate> nodes, long meters, List<String> ids) {

        int compareTo(Choice other) {
            int byDistance = Long.compare(meters, other.meters);
            return byDistance != 0 ? byDistance : compareIds(ids, other.ids);
        }
    }

    private static final class Search {
        private final List<OrderLine> lines;
        private final List<Candidate> nodes;
        private final long deadline;
        private final int[] need;
        private final int[][] supply;          // supply[node][line] = min(available, qty)
        private final int[][] supplyFrom;      // supplyFrom[i][line] = sum of supply over nodes i..n-1
        private final long[] meters;
        private final long[] minMetersFrom;    // smallest distance among nodes i..n-1

        Choice best;
        Choice runnerUp;
        boolean timedOut;
        private long visits;

        Search(List<OrderLine> lines, List<Candidate> nodes, long deadline) {
            this.lines = lines;
            this.nodes = nodes;
            this.deadline = deadline;
            int n = nodes.size();
            int m = lines.size();
            need = new int[m];
            supply = new int[n][m];
            supplyFrom = new int[n + 1][m];
            meters = new long[n];
            minMetersFrom = new long[n + 1];
            minMetersFrom[n] = Long.MAX_VALUE;
            for (int j = 0; j < m; j++) {
                need[j] = lines.get(j).qty();
            }
            for (int i = n - 1; i >= 0; i--) {
                meters[i] = Math.round(nodes.get(i).distanceKm() * 1000);
                minMetersFrom[i] = Math.min(meters[i], minMetersFrom[i + 1]);
                for (int j = 0; j < m; j++) {
                    supply[i][j] = Math.min(need[j], nodes.get(i).available(lines.get(j).sku()));
                    supplyFrom[i][j] = supply[i][j] + supplyFrom[i + 1][j];
                }
            }
        }

        /** Returns the subset size of the best plan (0 if none was found). */
        int run() {
            for (int k = 1; k <= nodes.size() && !timedOut; k++) {
                dfs(0, k, new int[lines.size()], 0, new ArrayList<>());
                if (best != null) {
                    return k;
                }
            }
            return 0;
        }

        private void dfs(int from, int slots, int[] covered, long metersSoFar, List<Integer> chosen) {
            if (timedOut || (++visits % 256 == 0 && System.nanoTime() > deadline)) {
                timedOut = true;
                return;
            }
            if (slots == 0) {
                if (coversAll(covered)) {
                    consider(chosen, metersSoFar);
                }
                return;
            }
            if (nodes.size() - from < slots) {
                return;
            }
            for (int j = 0; j < need.length; j++) {
                if (covered[j] + supplyFrom[from][j] < need[j]) {
                    return; // coverage prune: the remaining nodes can't make up the shortfall
                }
            }
            if (runnerUp != null && metersSoFar + slots * minMetersFrom[from] > runnerUp.meters) {
                return; // distance prune: can't beat the plans we already have
            }
            for (int i = from; i < nodes.size(); i++) {
                for (int j = 0; j < need.length; j++) {
                    covered[j] += supply[i][j];
                }
                chosen.add(i);
                dfs(i + 1, slots - 1, covered, metersSoFar + meters[i], chosen);
                chosen.remove(chosen.size() - 1);
                for (int j = 0; j < need.length; j++) {
                    covered[j] -= supply[i][j];
                }
                if (timedOut) {
                    return;
                }
            }
        }

        private boolean coversAll(int[] covered) {
            for (int j = 0; j < need.length; j++) {
                if (covered[j] < need[j]) {
                    return false;
                }
            }
            return true;
        }

        /** Keeps the best and the runner-up seen so far. */
        private void consider(List<Integer> chosen, long total) {
            List<Candidate> picked = chosen.stream().map(nodes::get).toList();
            Choice choice = new Choice(picked, total, picked.stream().map(Candidate::nodeId).sorted().toList());
            if (best == null || choice.compareTo(best) < 0) {
                runnerUp = best;
                best = choice;
            } else if (runnerUp == null || choice.compareTo(runnerUp) < 0) {
                runnerUp = choice;
            }
        }
    }

    // ---- building and explaining the plan -------------------------------------------------

    /** Within the chosen nodes, fill each line from the nearest node first. */
    private static Plan fill(List<OrderLine> lines, List<Candidate> chosen) {
        List<Candidate> nearestFirst = new ArrayList<>(chosen);
        nearestFirst.sort(Comparator.comparingDouble(Candidate::distanceKm).thenComparing(Candidate::nodeId));
        List<Shipment> shipments = new ArrayList<>();
        double total = 0;
        int[] remaining = lines.stream().mapToInt(OrderLine::qty).toArray();
        for (Candidate node : nearestFirst) {
            List<OrderLine> taken = new ArrayList<>();
            for (int j = 0; j < lines.size(); j++) {
                int take = Math.min(remaining[j], node.available(lines.get(j).sku()));
                if (take > 0) {
                    taken.add(new OrderLine(lines.get(j).sku(), take));
                    remaining[j] -= take;
                }
            }
            if (!taken.isEmpty()) {
                shipments.add(new Shipment(node.nodeId(), node.distanceKm(), taken));
                total += node.distanceKm();
            }
        }
        return new Plan(shipments, total, "");
    }

    private String explain(Plan plan, int k, Search search, Plan greedyPlan, List<OrderLine> lines) {
        StringBuilder text = new StringBuilder();
        text.append(describe(plan)).append(search.timedOut
                ? "; best found within the " + budgetNanos / 1_000_000 + " ms budget (minimum shipments proven, distance may not be)"
                : "; optimal");
        Plan rival = search.runnerUp != null ? fill(lines, search.runnerUp.nodes)
                : sameNodes(plan, greedyPlan) ? null : greedyPlan;
        if (rival == null) {
            text.append(". No alternative plan exists.");
        } else {
            text.append(". Runner-up: ").append(describe(rival)).append(", lost: ");
            int rivalShipments = rival.shipments().size();
            if (rivalShipments != k) {
                text.append(rivalShipments).append(" shipments vs ").append(k);
            } else if (metres(rival) != metres(plan)) {
                text.append(String.format(Locale.ROOT, "same shipments, +%.1f km", rival.totalDistanceKm() - plan.totalDistanceKm()));
            } else {
                text.append("same shipments and distance, higher node ids");
            }
            text.append('.');
        }
        return text.toString();
    }

    private static String describe(Plan plan) {
        List<String> ids = plan.shipments().stream().map(Shipment::nodeId).toList();
        return String.format(Locale.ROOT, "%d shipment%s from %s (%.1f km)", ids.size(),
                ids.size() == 1 ? "" : "s", String.join("+", ids), plan.totalDistanceKm());
    }

    private static boolean sameNodes(Plan a, Plan b) {
        return sortedIds(a).equals(sortedIds(b));
    }

    /** Fewer shipments, then fewer metres, then lower node ids. Negative if {@code a} is better. */
    static int comparePlans(Plan a, Plan b) {
        int byShipments = Integer.compare(a.shipments().size(), b.shipments().size());
        if (byShipments != 0) {
            return byShipments;
        }
        int byDistance = Long.compare(metres(a), metres(b));
        if (byDistance != 0) {
            return byDistance;
        }
        return compareIds(sortedIds(a), sortedIds(b));
    }

    private static long metres(Plan plan) {
        return plan.shipments().stream().mapToLong(s -> Math.round(s.distanceKm() * 1000)).sum();
    }

    private static List<String> sortedIds(Plan plan) {
        return plan.shipments().stream().map(Shipment::nodeId).sorted().toList();
    }

    private static int compareIds(List<String> a, List<String> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = a.get(i).compareTo(b.get(i));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    }
}
