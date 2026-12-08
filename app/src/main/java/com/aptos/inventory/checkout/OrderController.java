package com.aptos.inventory.checkout;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Read side of the saga: current state plus the full transition history. */
@RestController
public class OrderController {

    private final JdbcTemplate jdbc;

    public OrderController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record EventView(String from, String to, String at, String detail) {}

    public record OrderView(String orderId, String state, String reservationId, String lastError, List<EventView> events) {}

    @GetMapping("/orders/{id}")
    public ResponseEntity<OrderView> order(@PathVariable UUID id) {
        List<OrderView> orders = jdbc.query("SELECT state, reservation_id, last_error FROM orders WHERE id = ?",
                (rs, i) -> new OrderView(id.toString(), rs.getString("state"), rs.getString("reservation_id"),
                        rs.getString("last_error"), events(id)),
                id);
        return orders.isEmpty() ? ResponseEntity.notFound().build() : ResponseEntity.ok(orders.get(0));
    }

    public record AllocationView(String orderId, String reservationId, String explanation) {}

    @GetMapping("/orders/{id}/allocation")
    public ResponseEntity<AllocationView> allocation(@PathVariable UUID id) {
        List<AllocationView> found = jdbc.query("""
                SELECT o.reservation_id, r.allocation_explanation
                FROM orders o JOIN reservations r ON r.id = o.reservation_id
                WHERE o.id = ?
                """,
                (rs, i) -> new AllocationView(id.toString(), rs.getString("reservation_id"),
                        rs.getString("allocation_explanation")),
                id);
        return found.isEmpty() ? ResponseEntity.notFound().build() : ResponseEntity.ok(found.get(0));
    }

    private List<EventView> events(UUID orderId) {
        return jdbc.query("SELECT from_state, to_state, at, detail FROM order_events WHERE order_id = ? ORDER BY id",
                (rs, i) -> new EventView(rs.getString("from_state"), rs.getString("to_state"),
                        rs.getObject("at", OffsetDateTime.class).toString(), rs.getString("detail")),
                orderId);
    }
}
