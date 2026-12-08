package com.aptos.inventory.api;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * A finished HTTP result: status code plus the exact JSON bytes. The body is serialised once;
 * the same bytes are stored for idempotent replays and sent to the client, so a replay is
 * byte-identical by construction.
 */
public record ApiResponse(int status, byte[] body) {

    public ResponseEntity<byte[]> toEntity() {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    public ResponseEntity<byte[]> toEntity(HttpHeaders extraHeaders) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).headers(extraHeaders).body(body);
    }
}
