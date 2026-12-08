package com.aptos.inventory.api;

/** The request can never succeed as sent. Handlers turn it into a 400 INVALID_REQUEST result. */
public class BadRequest extends RuntimeException {

    public BadRequest(String message) {
        super(message);
    }
}
