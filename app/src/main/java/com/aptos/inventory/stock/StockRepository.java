package com.aptos.inventory.stock;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Every stock change is a conditional UPDATE on one (node, sku) row. A multi-row change
 * touches rows in {@link HeldLine#LOCK_ORDER}, so two transactions can never wait on each
 * other in a cycle (no deadlocks), and no statement ever locks the whole table.
 */
@Repository
public class StockRepository {

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public StockRepository(JdbcTemplate jdbc, NamedParameterJdbcTemplate named) {
        this.jdbc = jdbc;
        this.named = named;
    }

    /** A node's online-sellable units of one SKU, with the node's location. */
    public record SellableRow(String nodeId, double lat, double lon, String sku, int sellable) {}

    /** Committed stock for these SKUs that may be sold online (above safety stock). No locks. */
    public List<SellableRow> sellable(Collection<String> skus) {
        return named.query("""
                SELECT s.node_id, n.lat, n.lon, s.sku, s.available - s.safety_stock AS sellable
                FROM stock s JOIN nodes n ON n.id = s.node_id
                WHERE s.sku IN (:skus) AND s.available > s.safety_stock
                """,
                Map.of("skus", skus),
                (rs, i) -> new SellableRow(rs.getString("node_id"), rs.getDouble("lat"), rs.getDouble("lon"),
                        rs.getString("sku"), rs.getInt("sellable")));
    }

    /**
     * available -> reserved, only if that leaves available >= safety_stock.
     * Returns false (0 rows) when another cart got there first.
     */
    public boolean hold(String nodeId, String sku, int qty) {
        return jdbc.update("""
                UPDATE stock SET available = available - ?, reserved = reserved + ?
                WHERE node_id = ? AND sku = ? AND available - safety_stock >= ?
                """, qty, qty, nodeId, sku, qty) == 1;
    }

    /** reserved -> available for these held lines (expiry, decline, compensation). */
    public void release(List<HeldLine> lines) {
        for (HeldLine line : inLockOrder(lines)) {
            int rows = jdbc.update("""
                    UPDATE stock SET reserved = reserved - ?, available = available + ?
                    WHERE node_id = ? AND sku = ? AND reserved >= ?
                    """, line.qty(), line.qty(), line.nodeId(), line.sku(), line.qty());
            requireOneRow(rows, "release", line);
        }
    }

    /** reserved -> sold for these held lines (the order is paid and allocated). */
    public void sell(List<HeldLine> lines) {
        for (HeldLine line : inLockOrder(lines)) {
            int rows = jdbc.update("""
                    UPDATE stock SET reserved = reserved - ?, sold = sold + ?
                    WHERE node_id = ? AND sku = ? AND reserved >= ?
                    """, line.qty(), line.qty(), line.nodeId(), line.sku(), line.qty());
            requireOneRow(rows, "sell", line);
        }
    }

    /** Exactly what these reservations hold. */
    public List<HeldLine> heldBy(Collection<UUID> reservationIds) {
        return named.query("""
                SELECT node_id, sku, qty FROM reservation_lines WHERE reservation_id IN (:ids)
                """,
                Map.of("ids", reservationIds),
                (rs, i) -> new HeldLine(rs.getString("node_id"), rs.getString("sku"), rs.getInt("qty")));
    }

    /** One entry per (node, sku), quantities summed, sorted in lock order. */
    public static List<HeldLine> inLockOrder(List<HeldLine> lines) {
        // LOCK_ORDER compares only (node, sku), so the map holds one key per stock row.
        Map<HeldLine, Integer> byRow = new TreeMap<>(HeldLine.LOCK_ORDER);
        for (HeldLine line : lines) {
            byRow.merge(new HeldLine(line.nodeId(), line.sku(), 0), line.qty(), Integer::sum);
        }
        List<HeldLine> sorted = new ArrayList<>();
        byRow.forEach((row, qty) -> sorted.add(new HeldLine(row.nodeId(), row.sku(), qty)));
        return sorted;
    }

    /**
     * Held units are always in `reserved`, so 0 rows here means the books disagree with the
     * holds. Throwing rolls the whole transaction back instead of moving the wrong units.
     */
    private static void requireOneRow(int rows, String action, HeldLine line) {
        if (rows != 1) {
            throw new IllegalStateException("cannot " + action + " " + line + ": not enough reserved units");
        }
    }
}
