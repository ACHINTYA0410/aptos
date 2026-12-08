package com.aptos.inventory.reservation;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.aptos.inventory.api.ApiError;
import com.aptos.inventory.api.ApiResponse;
import com.aptos.inventory.api.BadRequest;
import com.aptos.inventory.api.Json;
import com.aptos.inventory.idempotency.Idempotency;
import com.aptos.inventory.stock.HeldLine;

@RestController
public class ReservationController {

    private final ReservationService reservations;
    private final Idempotency idempotency;
    private final Json json;

    public ReservationController(ReservationService reservations, Idempotency idempotency, Json json) {
        this.reservations = reservations;
        this.idempotency = idempotency;
        this.json = json;
    }

    public record ReservationView(String reservationId, String status, String expiresAt, List<HeldLine> lines) {}

    /** The body is taken as raw bytes: its SHA-256 identifies the request for idempotency. */
    @PostMapping("/reservations")
    public ResponseEntity<byte[]> reserve(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                          @RequestBody byte[] body) {
        return idempotency.execute(key, "/reservations", body, () -> handle(body));
    }

    /** Runs inside the transaction that also stores the response. */
    private ApiResponse handle(byte[] body) {
        Cart cart;
        try {
            cart = Cart.from(json.read(body, Cart.Request.class));
        } catch (BadRequest e) {
            return json.response(400, ApiError.withMessage("INVALID_REQUEST", e.getMessage()));
        }
        return switch (reservations.reserve(cart)) {
            case ReservationService.Outcome.Reserved r -> json.response(201,
                    new ReservationView(r.reservationId().toString(), "HELD", r.expiresAt(), r.lines()));
            case ReservationService.Outcome.OutOfStock o -> json.response(409, ApiError.outOfStock(o.sku()));
        };
    }
}
