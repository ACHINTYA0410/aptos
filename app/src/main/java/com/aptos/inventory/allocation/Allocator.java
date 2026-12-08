package com.aptos.inventory.allocation;

import java.util.List;

/** Decides which nodes ship which units. Pure: no database, no clock-dependent results. */
public interface Allocator {

    AllocationResult allocate(List<OrderLine> lines, List<Candidate> candidates);
}
