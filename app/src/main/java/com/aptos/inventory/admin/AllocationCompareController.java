package com.aptos.inventory.admin;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.aptos.inventory.allocation.AllocationResult;
import com.aptos.inventory.allocation.Allocator;
import com.aptos.inventory.allocation.Candidate;
import com.aptos.inventory.allocation.GreedyAllocator;
import com.aptos.inventory.allocation.OrderLine;

/**
 * For harness/alloc_bench.py: runs the production allocator and the greedy baseline on a
 * caller-supplied network. Pure computation, no database, no state change, so it takes no
 * Idempotency-Key (it is a POST only because the input is a JSON document).
 */
@RestController
public class AllocationCompareController {

    private final Allocator allocator;
    private final GreedyAllocator greedy = new GreedyAllocator();

    public AllocationCompareController(Allocator allocator) {
        this.allocator = allocator;
    }

    public record CandidateInput(String nodeId, double distanceKm, Map<String, Integer> available) {}

    public record CompareRequest(List<OrderLine> lines, List<CandidateInput> candidates) {}

    public record CompareResponse(AllocationResult optimal, AllocationResult greedy, long planningMicros) {}

    @PostMapping("/admin/allocation/compare")
    public CompareResponse compare(@RequestBody CompareRequest request) {
        List<Candidate> candidates = request.candidates().stream()
                .map(c -> new Candidate(c.nodeId(), c.distanceKm(), c.available()))
                .toList();
        long started = System.nanoTime();
        AllocationResult optimal = allocator.allocate(request.lines(), candidates);
        long micros = (System.nanoTime() - started) / 1_000;
        return new CompareResponse(optimal, greedy.allocate(request.lines(), candidates), micros);
    }
}
