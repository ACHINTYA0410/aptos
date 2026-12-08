package com.aptos.inventory.checkout;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.aptos.inventory.api.ApiError;
import com.aptos.inventory.api.ApiResponse;
import com.aptos.inventory.api.BadRequest;
import com.aptos.inventory.api.Json;
import com.aptos.inventory.idempotency.Idempotency;
import com.aptos.inventory.reservation.Cart;
import com.aptos.inventory.reservation.ReservationService;

/**
 * POST /checkout. The first transaction claims the Idempotency-Key, makes or finds the
 * reservation, and creates the order (PENDING): one key, one order, and a claim never exists
 * without the order that will complete it. Then the request thread drives the saga and
 * returns whatever response the saga stored for this key.
 */
@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);
    static final String ENDPOINT = "/checkout";

    /** {"reservationId": ".."} to buy an existing hold, or {"customer": .., "lines": ..} to reserve inline. */
    public record Request(String reservationId, Cart.Customer customer, List<Cart.Line> lines) {}

    private sealed interface Start {
        record AlreadyClaimed() implements Start {}

        record Finished(ApiResponse response) implements Start {}

        record Started(UUID orderId) implements Start {}
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Idempotency idempotency;
    private final ReservationService reservations;
    private final CheckoutSaga saga;
    private final CrashSwitch crash;
    private final Json json;
    private final String replicaId;

    public CheckoutService(JdbcTemplate jdbc, TransactionTemplate tx, Idempotency idempotency,
                           ReservationService reservations, CheckoutSaga saga, CrashSwitch crash, Json json,
                           @Value("${replica-id}") String replicaId) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.idempotency = idempotency;
        this.reservations = reservations;
        this.saga = saga;
        this.crash = crash;
        this.json = json;
        this.replicaId = replicaId;
    }

    public ResponseEntity<byte[]> checkout(String key, byte[] body) {
        if (!Idempotency.isValidKey(key)) {
            return json.response(400, ApiError.of("IDEMPOTENCY_KEY_REQUIRED")).toEntity();
        }
        String hash = Idempotency.sha256(body);
        // A fresh token per request: two drivers on the same replica are still told apart.
        String owner = replicaId + ":" + UUID.randomUUID();

        Start start = tx.execute(status -> begin(key, hash, body, owner));
        switch (start) {
            case Start.Finished finished -> {
                return finished.response().toEntity();
            }
            case Start.Started started -> {
                crash.reached("AFTER_ORDER_CREATED");
                try {
                    saga.drive(started.orderId(), owner);
                } catch (RuntimeException e) {
                    // The saga's last committed state stands; recovery resumes it when our lease expires.
                    log.error("checkout {} stopped: {}", started.orderId(), e.toString());
                }
            }
            case Start.AlreadyClaimed claimed -> {
                // Another call with this key owns the order; fall through to waiting for its result.
            }
        }
        return idempotency.awaitResult(key, ENDPOINT, hash, null);
    }

    private Start begin(String key, String hash, byte[] body, String owner) {
        if (!idempotency.claimWithoutLease(key, ENDPOINT, hash)) {
            return new Start.AlreadyClaimed();
        }
        UUID reservationId;
        try {
            Request request = json.read(body, Request.class);
            if (request.reservationId() != null) {
                if (request.lines() != null || request.customer() != null) {
                    throw new BadRequest("send either reservationId or customer + lines, not both");
                }
                reservationId = parseUuid(request.reservationId());
                if (!exists(reservationId)) {
                    return finish(key, json.response(404, ApiError.of("RESERVATION_NOT_FOUND")));
                }
            } else {
                Cart cart = Cart.from(new Cart.Request(request.customer(), request.lines()));
                switch (reservations.reserve(cart)) {
                    case ReservationService.Outcome.OutOfStock o -> {
                        return finish(key, json.response(409, ApiError.outOfStock(o.sku())));
                    }
                    case ReservationService.Outcome.Reserved r -> reservationId = r.reservationId();
                }
            }
        } catch (BadRequest e) {
            return finish(key, json.response(400, ApiError.withMessage("INVALID_REQUEST", e.getMessage())));
        }
        UUID orderId = UUID.randomUUID();
        if (!saga.create(orderId, reservationId, key, owner)) {
            return finish(key, json.response(409, ApiError.of("RESERVATION_ALREADY_CHECKED_OUT")));
        }
        return new Start.Started(orderId);
    }

    private Start finish(String key, ApiResponse response) {
        idempotency.complete(key, response);
        return new Start.Finished(response);
    }

    private boolean exists(UUID reservationId) {
        return jdbc.queryForObject("SELECT count(*) FROM reservations WHERE id = ?", Integer.class, reservationId) == 1;
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new BadRequest("reservationId is not a UUID");
        }
    }
}
