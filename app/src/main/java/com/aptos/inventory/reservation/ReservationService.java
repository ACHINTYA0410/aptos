package com.aptos.inventory.reservation;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.aptos.inventory.allocation.AllocationResult.Plan;
import com.aptos.inventory.allocation.AllocationResult.Shortage;
import com.aptos.inventory.allocation.Allocator;
import com.aptos.inventory.allocation.Candidate;
import com.aptos.inventory.allocation.Geo;
import com.aptos.inventory.allocation.OrderLine;
import com.aptos.inventory.allocation.Shipment;
import com.aptos.inventory.stock.HeldLine;
import com.aptos.inventory.stock.StockRepository;
import com.aptos.inventory.stock.StockRepository.SellableRow;

/**
 * Places a hold on specific (node, sku) rows for a cart, all lines or none.
 *
 * The plan is made from a snapshot of committed stock without locks, so by the time we
 * UPDATE, another cart may have taken the units. The conditional UPDATE then matches 0 rows;
 * we roll back to a savepoint (undoing this attempt's holds and releasing their row locks),
 * re-read, re-plan and try again. OUT_OF_STOCK comes from the snapshot itself reporting a
 * shortage, i.e. the stock is really gone.
 *
 * Bound: every lost race means another cart took at least one unit this cart could use, so
 * after at most as many lost races as there were units in the first snapshot, the snapshot
 * reports the shortage. {@value #RETRY_SLACK} extra attempts cover units that come back from
 * released holds mid-race. A fixed small limit (we had 3) turned lost races into false 409s
 * while other nodes still had stock.
 */
@Service
public class ReservationService {

    static final int RETRY_SLACK = 3;
    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);

    public sealed interface Outcome {
        record Reserved(UUID reservationId, String expiresAt, List<HeldLine> lines) implements Outcome {}

        record OutOfStock(String sku) implements Outcome {}
    }

    private final StockRepository stock;
    private final JdbcTemplate jdbc;
    private final Allocator allocator;
    private final TransactionTemplate savepoint;

    public ReservationService(StockRepository stock, JdbcTemplate jdbc, Allocator allocator,
                              PlatformTransactionManager transactions) {
        this.stock = stock;
        this.jdbc = jdbc;
        this.allocator = allocator;
        // NESTED = a savepoint inside the caller's transaction; rolling it back keeps the rest.
        this.savepoint = new TransactionTemplate(transactions);
        this.savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    /** Runs inside the caller's transaction, so the caller can commit the hold together with its own writes. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome reserve(Cart cart) {
        int maxAttempts = 0;  // set from the first snapshot
        for (int attempt = 1; ; attempt++) {
            List<Candidate> candidates = candidates(cart);
            if (attempt == 1) {
                maxAttempts = unitsIn(candidates) + RETRY_SLACK;
            }
            switch (allocator.allocate(cart.lines(), candidates)) {
                case Shortage shortage -> {
                    // Committed stock can't cover it: the units are really gone.
                    return new Outcome.OutOfStock(shortage.sku());
                }
                case Plan plan -> {
                    List<HeldLine> lines = StockRepository.inLockOrder(toHeldLines(plan));
                    String contendedSku = savepoint.execute(status -> holdAll(lines, status));
                    if (contendedSku == null) {
                        return insertReservation(cart, lines, plan.explanation());
                    }
                    if (attempt >= maxAttempts) {
                        log.warn("OUT_OF_STOCK after {} lost races on {}: the last snapshot still showed enough stock",
                                attempt, contendedSku);
                        return new Outcome.OutOfStock(contendedSku);
                    }
                }
            }
        }
    }

    /** Sellable units of the cart's SKUs across all nodes: the most races this cart can lose. */
    private static int unitsIn(List<Candidate> candidates) {
        return candidates.stream().mapToInt(c -> c.availableBySku().values().stream().mapToInt(Integer::intValue).sum()).sum();
    }

    /** Holds every line or, on the first 0-row UPDATE, rolls the savepoint back and names that SKU. */
    private String holdAll(List<HeldLine> lines, TransactionStatus status) {
        for (HeldLine line : lines) {
            if (!stock.hold(line.nodeId(), line.sku(), line.qty())) {
                status.setRollbackOnly();
                return line.sku();
            }
        }
        return null;
    }

    private List<Candidate> candidates(Cart cart) {
        List<String> skus = cart.lines().stream().map(OrderLine::sku).toList();
        Map<String, Map<String, Integer>> availableByNode = new LinkedHashMap<>();
        Map<String, Double> distanceByNode = new LinkedHashMap<>();
        for (SellableRow row : stock.sellable(skus)) {
            availableByNode.computeIfAbsent(row.nodeId(), k -> new LinkedHashMap<>()).put(row.sku(), row.sellable());
            distanceByNode.computeIfAbsent(row.nodeId(),
                    k -> Geo.distanceKm(cart.customerLat(), cart.customerLon(), row.lat(), row.lon()));
        }
        List<Candidate> candidates = new ArrayList<>();
        availableByNode.forEach((nodeId, available) ->
                candidates.add(new Candidate(nodeId, distanceByNode.get(nodeId), available)));
        return candidates;
    }

    private static List<HeldLine> toHeldLines(Plan plan) {
        List<HeldLine> lines = new ArrayList<>();
        for (Shipment shipment : plan.shipments()) {
            for (OrderLine line : shipment.lines()) {
                lines.add(new HeldLine(shipment.nodeId(), line.sku(), line.qty()));
            }
        }
        return lines;
    }

    private Outcome.Reserved insertReservation(Cart cart, List<HeldLine> lines, String explanation) {
        UUID id = UUID.randomUUID();
        // Expiry is computed from the database clock, never this replica's.
        String expiresAt = jdbc.queryForObject("""
                INSERT INTO reservations (id, status, expires_at, customer_lat, customer_lon, allocation_explanation)
                VALUES (?, 'HELD', now() + interval '5 minutes', ?, ?, ?)
                RETURNING expires_at
                """,
                (rs, i) -> rs.getObject(1, OffsetDateTime.class).toString(),
                id, cart.customerLat(), cart.customerLon(), explanation);
        for (HeldLine line : lines) {
            jdbc.update("INSERT INTO reservation_lines (reservation_id, node_id, sku, qty) VALUES (?, ?, ?, ?)",
                    id, line.nodeId(), line.sku(), line.qty());
        }
        return new Outcome.Reserved(id, expiresAt, lines);
    }
}
