package com.aptos.inventory.checkout;

/**
 * Checkout saga states. Happy path:
 * PENDING -> RESERVATION_CONFIRMED -> PAYMENT_PENDING -> PAID -> ALLOCATED -> CONFIRMED.
 * Side exits: PAYMENT_DECLINED and FAILED (terminal), PAYMENT_UNKNOWN (waiting for the
 * provider; recovery resolves it).
 */
public enum OrderState {
    PENDING,
    RESERVATION_CONFIRMED,
    PAYMENT_PENDING,
    PAID,
    ALLOCATED,
    CONFIRMED,
    PAYMENT_DECLINED,
    PAYMENT_UNKNOWN,
    FAILED;

    public boolean isTerminal() {
        return this == CONFIRMED || this == PAYMENT_DECLINED || this == FAILED;
    }
}
