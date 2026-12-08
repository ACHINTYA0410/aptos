package com.aptos.inventory.admin;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Read-only view of every stock row, for the harness and for debugging. */
@RestController
public class StockController {

    private final JdbcTemplate jdbc;

    public StockController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record StockRow(String nodeId, String sku, int initial, int available, int reserved,
                           int sold, int safetyStock) {}

    @GetMapping("/admin/stock")
    public List<StockRow> stock() {
        return jdbc.query("""
                SELECT node_id, sku, initial, available, reserved, sold, safety_stock
                FROM stock
                ORDER BY node_id, sku
                """,
                (rs, i) -> new StockRow(rs.getString("node_id"), rs.getString("sku"), rs.getInt("initial"),
                        rs.getInt("available"), rs.getInt("reserved"), rs.getInt("sold"),
                        rs.getInt("safety_stock")));
    }
}
