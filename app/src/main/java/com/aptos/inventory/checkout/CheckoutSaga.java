package com.aptos.inventory.checkout;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.aptos.inventory.api.ApiError;
import com.aptos.inventory.api.ApiResponse;
import com.aptos.inventory.api.Json;
import com.aptos.inventory.idempotency.Idempotency;
import com.aptos.inventory.payment.PaymentClient;
import com.aptos.inventory.stock.HeldLine;
import com.aptos.inventory.stock.StockRepository;

/**
 * The checkout saga as one explicit state machine.
 *
 * Rules that make it survive kill -9 at any line:
 * - Every transition is one transaction: the order's new state, its order_events row, the
 *   business writes of that step, and (for states the client sees) the stored
 *   Idempotency-Key response all commit together or not at all.
 * - Every external call (charge, query, refund) happens AFTER the state that says "about to
 *   call" has committed, so whoever resumes the saga knows a call may have been made.
 * - A saga is driven by whoever holds its lease (orders.lease_owner, lease_until on the
 *   database clock). Each transition re-checks the lease in its WHERE clause; a driver that
 *   lost its lease changes nothing. The request thread holds the first lease; if its
 *   replica dies, the RecoveryWorker on any replica takes over once the lease expires.
 */
@Component
public class CheckoutSaga {

    private static final Logger log = LoggerFactory.getLogger(CheckoutSaga.class);

    /** Pricing is out of scope: every unit costs the same nominal amount. */
    static final long UNIT_PRICE_CENTS = 1000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate savepoint;
    private final StockRepository stock;
    private final PaymentClient payment;
    private final Idempotency idempotency;
    private final Json json;
    private final CrashSwitch crash;

    public CheckoutSaga(JdbcTemplate jdbc, TransactionTemplate tx, PlatformTransactionManager transactions,
                        StockRepository stock, PaymentClient payment, Idempotency idempotency, Json json,
                        CrashSwitch crash) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.savepoint = new TransactionTemplate(transactions);
        this.savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.stock = stock;
        this.payment = payment;
        this.idempotency = idempotency;
        this.json = json;
        this.crash = crash;
    }

    record Order(UUID id, UUID reservationId, OrderState state, String idempotencyKey, String leaseOwner,
                 boolean pastDeadline) {}

    /**
     * What a step decided. {@code handBack}: give up the lease for a few seconds so the
     * recovery worker retries later (waiting on the provider). {@code error}: also record
     * the detail in orders.last_error.
     */
    private record Transition(OrderState to, String detail, ApiResponse response, boolean handBack, boolean error) {

        static Transition next(OrderState to, String detail) {
            return new Transition(to, detail, null, false, false);
        }

        static Transition finish(OrderState to, String detail, ApiResponse response, boolean error) {
            return new Transition(to, detail, response, false, error);
        }

        static Transition retryLater(OrderState state, String detail, ApiResponse response) {
            return new Transition(state, detail, response, true, true);
        }

        static Transition note(OrderState state, String detail) {
            return new Transition(state, detail, null, false, true);
        }
    }

    /** Thrown inside a step's transaction when our lease is gone; rolls the step back. */
    private static final class LeaseLost extends RuntimeException {
        LeaseLost(UUID orderId) {
            super("lease lost on order " + orderId);
        }
    }

    // ---- creation -------------------------------------------------------------------------

    /**
     * The first transition (none -> PENDING), in the caller's transaction together with the
     * Idempotency-Key claim. Returns false if this reservation already has an order.
     */
    public boolean create(UUID orderId, UUID reservationId, String idempotencyKey, String owner) {
        int rows = jdbc.update("""
                INSERT INTO orders (id, reservation_id, state, idempotency_key, lease_owner, lease_until)
                VALUES (?, ?, 'PENDING', ?, ?, now() + interval '30 seconds')
                ON CONFLICT (reservation_id) DO NOTHING
                """, orderId, reservationId, idempotencyKey, owner);
        if (rows == 0) {
            return false;
        }
        event(orderId, null, OrderState.PENDING, "checkout started");
        return true;
    }

    // ---- driving --------------------------------------------------------------------------

    /**
     * Moves the order forward until it is terminal, waits on the provider (lease handed
     * back), or someone else owns it.
     */
    public void drive(UUID orderId, String owner) {
        try {
            while (true) {
                Order order = load(orderId);
                if (order.state().isTerminal() || !owner.equals(order.leaseOwner())) {
                    return;
                }
                OrderState reached = switch (order.state()) {
                    case PENDING -> confirmReservation(order, owner);
                    case RESERVATION_CONFIRMED -> startPayment(order, owner);
                    case PAYMENT_PENDING -> charge(order, owner);
                    case PAYMENT_UNKNOWN -> resolvePayment(order, owner);
                    case PAID -> allocate(order, owner);
                    case ALLOCATED -> confirmOrder(order, owner);
                    case CONFIRMED, PAYMENT_DECLINED, FAILED -> throw new IllegalStateException("terminal");
                };
                crash.reached("AFTER_" + reached);
            }
        } catch (LeaseLost e) {
            log.info(e.getMessage());
        }
    }

    // ---- steps ----------------------------------------------------------------------------

    /** HELD -> CHECKING_OUT, only while the hold is unexpired. The sweeper never touches CHECKING_OUT. */
    private OrderState confirmReservation(Order order, String owner) {
        return step(order, owner, () -> {
            int rows = jdbc.update("""
                    UPDATE reservations SET status = 'CHECKING_OUT'
                    WHERE id = ? AND status = 'HELD' AND expires_at > now()
                    """, order.reservationId());
            if (rows == 1) {
                return Transition.next(OrderState.RESERVATION_CONFIRMED, "hold confirmed");
            }
            // Nothing was done yet, so there is nothing to undo. An unswept hold is left for the sweeper.
            return Transition.finish(OrderState.FAILED, "RESERVATION_EXPIRED",
                    json.response(409, ApiError.forOrder("RESERVATION_EXPIRED", order.id().toString())), true);
        });
    }

    /** Commits "about to charge" and the payment deadline BEFORE the provider is called. */
    private OrderState startPayment(Order order, String owner) {
        return step(order, owner, () -> {
            jdbc.update("UPDATE orders SET deadline_at = now() + interval '4 minutes', payment_ref = ? WHERE id = ?",
                    order.id().toString(), order.id());
            return Transition.next(OrderState.PAYMENT_PENDING, "charge_id " + order.id());
        });
    }

    /**
     * Sends the charge. Safe to repeat after a crash: the charge id is the order id and the
     * provider dedupes on it, returning the original outcome.
     */
    private OrderState charge(Order order, String owner) {
        if (order.pastDeadline()) {
            return step(order, owner, () -> Transition.retryLater(OrderState.PAYMENT_UNKNOWN,
                    "deadline passed before the charge was confirmed", unknownResponse(order)));
        }
        PaymentClient.ChargeResult result = payment.charge(order.id().toString(), amount(order));
        crash.reached("AFTER_CHARGE_CALL");
        return step(order, owner, () -> switch (result) {
            case CHARGED -> Transition.next(OrderState.PAID, "charged");
            case DECLINED -> {
                releaseHold(order);
                yield Transition.finish(OrderState.PAYMENT_DECLINED, "declined by provider",
                        json.response(402, ApiError.forOrder("PAYMENT_DECLINED", order.id().toString())), true);
            }
            case UNKNOWN -> Transition.retryLater(OrderState.PAYMENT_UNKNOWN,
                    "charge outcome unknown (timeout or provider error)", unknownResponse(order));
        });
    }

    /**
     * The charge's outcome is unknown. Before the deadline: ask the provider. After it: refund
     * (a no-op if nothing was taken; it also blocks a late charge) and release the hold.
     * Stock stays held the whole time, so nothing can be sold twice meanwhile.
     */
    private OrderState resolvePayment(Order order, String owner) {
        String chargeId = order.id().toString();
        if (order.pastDeadline()) {
            if (!payment.refund(chargeId)) {
                return step(order, owner, () -> Transition.retryLater(OrderState.PAYMENT_UNKNOWN,
                        "deadline passed; refund not confirmed yet", null));
            }
            return step(order, owner, () -> {
                releaseHold(order);
                return Transition.finish(OrderState.FAILED, "payment unresolved by deadline: refunded and released",
                        json.response(409, new ApiError("CHECKOUT_FAILED", null, chargeId,
                                "payment could not be confirmed in time; any charge was refunded")), true);
            });
        }
        return switch (payment.query(chargeId)) {
            case CHARGED -> step(order, owner, () -> Transition.next(OrderState.PAID, "provider confirms the charge"));
            case NOT_CHARGED -> step(order, owner, () -> {
                releaseHold(order);
                return Transition.finish(OrderState.PAYMENT_DECLINED, "provider reports no charge",
                        json.response(402, ApiError.forOrder("PAYMENT_DECLINED", chargeId)), true);
            });
            // NOT_FOUND is not "not charged": the original charge may still be in flight and
            // land later. Re-sending with the same charge_id forces a definite answer, and the
            // provider dedupes on that id, so a late original can't take money twice.
            case NOT_FOUND -> step(order, owner, () -> Transition.next(OrderState.PAYMENT_PENDING,
                    "provider never saw the charge; re-sending with the same charge id"));
            case UNKNOWN -> step(order, owner, () -> Transition.retryLater(OrderState.PAYMENT_UNKNOWN,
                    "provider unreachable", null));
        };
    }

    /**
     * Paid: the held units at their nodes become sold, and shipments are recorded. With
     * per-node holds this cannot run short; if it does, the books are wrong, so refund the
     * customer and stop loudly instead of shipping stock we don't have.
     */
    private OrderState allocate(Order order, String owner) {
        List<HeldLine> lines = stock.heldBy(List.of(order.reservationId()));
        try {
            return step(order, owner, () -> {
                requireOne(jdbc.update("UPDATE reservations SET status = 'CONSUMED' WHERE id = ? AND status = 'CHECKING_OUT'",
                        order.reservationId()), "reservation is not CHECKING_OUT");
                stock.sell(lines);
                createShipments(order.id(), lines);
                return Transition.next(OrderState.ALLOCATED, lines.size() + " held lines sold");
            });
        } catch (IllegalStateException e) {
            log.error("ALLOCATION FAILED AFTER PAYMENT for order {}: {}. Refunding.", order.id(), e.getMessage());
            step(order, owner, () -> Transition.note(OrderState.PAID, "ALLOCATION_FAILED: " + e.getMessage() + "; refunding"));
            if (!payment.refund(order.id().toString())) {
                return step(order, owner, () -> Transition.retryLater(OrderState.PAID, "ALLOCATION_FAILED; refund not confirmed yet", null));
            }
            return step(order, owner, () -> {
                releaseHoldIfPossible(order, lines);
                return Transition.finish(OrderState.FAILED, "ALLOCATION_FAILED: refunded",
                        json.response(409, new ApiError("CHECKOUT_FAILED", null, order.id().toString(),
                                "stock could not be allocated; the charge was refunded")), true);
            });
        }
    }

    private OrderState confirmOrder(Order order, String owner) {
        return step(order, owner, () -> Transition.finish(OrderState.CONFIRMED, "order confirmed",
                json.response(201, confirmation(order)), false));
    }

    // ---- transition plumbing --------------------------------------------------------------

    /**
     * One step = one transaction: fence on (state, lease owner), do the step's writes, record
     * the transition, store the client's response if this state has one.
     */
    private OrderState step(Order order, String owner, Supplier<Transition> work) {
        return tx.execute(status -> {
            // SELECT ... FOR UPDATE, not a dummy UPDATE: a second UPDATE of a row version this
            // transaction created makes Postgres re-run the FK check on reservation_id, which
            // KEY SHARE-locks the reservation and makes the sweeper's SKIP LOCKED pass it by.
            Boolean owned = jdbc.query("SELECT 1 FROM orders WHERE id = ? AND state = ? AND lease_owner = ? FOR UPDATE",
                    ResultSet::next, order.id(), order.state().name(), owner);
            if (!Boolean.TRUE.equals(owned)) {
                throw new LeaseLost(order.id());
            }
            Transition t = work.get();
            jdbc.update("""
                    UPDATE orders SET state = ?, updated_at = now(),
                        last_error = CASE WHEN ? THEN ? ELSE last_error END,
                        lease_owner = CASE WHEN ? THEN NULL ELSE lease_owner END,
                        lease_until = CASE WHEN ? THEN now() + interval '5 seconds' ELSE now() + interval '30 seconds' END
                    WHERE id = ?
                    """, t.to().name(), t.error(), t.detail(), t.handBack(), t.handBack(), order.id());
            if (t.to() != order.state()) {
                event(order.id(), order.state(), t.to(), t.detail());
            }
            if (t.response() != null) {
                // false = a response is already stored (e.g. the 202 for PAYMENT_UNKNOWN); keep it.
                idempotency.complete(order.idempotencyKey(), t.response());
            }
            return t.to();
        });
    }

    private void event(UUID orderId, OrderState from, OrderState to, String detail) {
        jdbc.update("INSERT INTO order_events (order_id, from_state, to_state, detail) VALUES (?, ?, ?, ?)",
                orderId, from == null ? null : from.name(), to.name(), detail);
    }

    Order load(UUID orderId) {
        return jdbc.queryForObject("""
                SELECT id, reservation_id, state, idempotency_key, lease_owner,
                       coalesce(deadline_at < now(), false) AS past_deadline
                FROM orders WHERE id = ?
                """,
                (rs, i) -> new Order(rs.getObject("id", UUID.class), rs.getObject("reservation_id", UUID.class),
                        OrderState.valueOf(rs.getString("state")), rs.getString("idempotency_key"),
                        rs.getString("lease_owner"), rs.getBoolean("past_deadline")),
                orderId);
    }

    // ---- business writes used by steps ----------------------------------------------------

    /** Compensation: exactly the held units go back to available. */
    private void releaseHold(Order order) {
        requireOne(jdbc.update("UPDATE reservations SET status = 'RELEASED' WHERE id = ? AND status = 'CHECKING_OUT'",
                order.reservationId()), "reservation is not CHECKING_OUT");
        stock.release(stock.heldBy(List.of(order.reservationId())));
    }

    /** After a failed allocation the hold may be unreleasable too; record that instead of looping forever. */
    private void releaseHoldIfPossible(Order order, List<HeldLine> lines) {
        try {
            savepoint.executeWithoutResult(s -> releaseHold(order));
        } catch (IllegalStateException e) {
            log.error("could not release hold {} of failed order {}: {}", lines, order.id(), e.getMessage());
        }
    }

    private void createShipments(UUID orderId, List<HeldLine> lines) {
        Map<String, List<HeldLine>> byNode = new TreeMap<>();
        for (HeldLine line : lines) {
            byNode.computeIfAbsent(line.nodeId(), k -> new ArrayList<>()).add(line);
        }
        byNode.forEach((nodeId, nodeLines) -> {
            UUID shipmentId = UUID.randomUUID();
            jdbc.update("INSERT INTO shipments (id, order_id, node_id) VALUES (?, ?, ?)", shipmentId, orderId, nodeId);
            for (HeldLine line : nodeLines) {
                jdbc.update("INSERT INTO shipment_lines (shipment_id, sku, qty) VALUES (?, ?, ?)",
                        shipmentId, line.sku(), line.qty());
            }
        });
    }

    private long amount(Order order) {
        Long units = jdbc.queryForObject("SELECT coalesce(sum(qty), 0) FROM reservation_lines WHERE reservation_id = ?",
                Long.class, order.reservationId());
        return units * UNIT_PRICE_CENTS;
    }

    private static void requireOne(int rows, String problem) {
        if (rows != 1) {
            throw new IllegalStateException(problem);
        }
    }

    // ---- response bodies ------------------------------------------------------------------

    public record OrderStatus(String orderId, String state) {}

    public record ShipmentView(String nodeId, List<LineView> lines) {}

    public record LineView(String sku, int qty) {}

    public record Confirmation(String orderId, String state, String reservationId, List<ShipmentView> shipments) {}

    private ApiResponse unknownResponse(Order order) {
        return json.response(202, new OrderStatus(order.id().toString(), OrderState.PAYMENT_UNKNOWN.name()));
    }

    private Confirmation confirmation(Order order) {
        List<ShipmentView> shipments = new ArrayList<>();
        Map<String, List<LineView>> byNode = new TreeMap<>();
        jdbc.query("""
                SELECT s.node_id, l.sku, l.qty FROM shipments s JOIN shipment_lines l ON l.shipment_id = s.id
                WHERE s.order_id = ? ORDER BY s.node_id, l.sku
                """,
                rs -> {
                    byNode.computeIfAbsent(rs.getString("node_id"), k -> new ArrayList<>())
                            .add(new LineView(rs.getString("sku"), rs.getInt("qty")));
                },
                order.id());
        byNode.forEach((nodeId, lines) -> shipments.add(new ShipmentView(nodeId, lines)));
        return new Confirmation(order.id().toString(), OrderState.CONFIRMED.name(), order.reservationId().toString(), shipments);
    }
}
