package com.aptos.inventory.idempotency;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.aptos.inventory.api.ApiError;
import com.aptos.inventory.api.ApiResponse;
import com.aptos.inventory.api.Json;

/**
 * Idempotency-Key handling for every write endpoint.
 *
 * One row per key. Whoever INSERTs the row owns the request; everyone else with that key
 * waits for the owner's stored response. The response is written in the same transaction as
 * the business write, so "the work happened" and "the result is stored" can never disagree.
 * A COMPLETED row is never changed again (also enforced by a trigger).
 */
@Component
public class Idempotency {

    static final long POLL_MILLIS = 50;
    static final long MAX_WAIT_MILLIS = 10_000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Json json;

    public Idempotency(JdbcTemplate jdbc, TransactionTemplate tx, Json json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
    }

    /**
     * The standard flow, used by POST /reservations:
     * 1. claim the key in its own short transaction (committed, so the other replica sees it),
     *    with a 30 s lease;
     * 2. run the handler and store its response in one transaction.
     * If the key already exists: replay, wait, or take over an abandoned claim.
     */
    public ResponseEntity<byte[]> execute(String key, String endpoint, byte[] body, Supplier<ApiResponse> handler) {
        if (!isValidKey(key)) {
            return json.response(400, ApiError.of("IDEMPOTENCY_KEY_REQUIRED")).toEntity();
        }
        String hash = sha256(body);
        Boolean claimed = tx.execute(status -> jdbc.update("""
                INSERT INTO idempotency_keys (key, endpoint, request_hash, status, lease_until)
                VALUES (?, ?, ?, 'IN_PROGRESS', now() + interval '30 seconds')
                ON CONFLICT (key) DO NOTHING
                """, key, endpoint, hash) == 1);
        if (Boolean.TRUE.equals(claimed)) {
            return runAndStore(key, handler);
        }
        return awaitResult(key, endpoint, hash, () -> runAndStore(key, handler));
    }

    /**
     * For flows that must create the claim together with their own first row (checkout: one
     * key = one order). The claim has no lease, so it is never taken over by a request;
     * the saga, or its recovery worker, completes it. Returns false if the key already exists.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean claimWithoutLease(String key, String endpoint, String hash) {
        return jdbc.update("""
                INSERT INTO idempotency_keys (key, endpoint, request_hash, status)
                VALUES (?, ?, ?, 'IN_PROGRESS')
                ON CONFLICT (key) DO NOTHING
                """, key, endpoint, hash) == 1;
    }

    /**
     * Stores the response, in the caller's transaction, if nobody has yet. Returns false if
     * the key was already COMPLETED (then the caller must not commit a second result).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean complete(String key, ApiResponse response) {
        return jdbc.update("""
                UPDATE idempotency_keys
                SET status = 'COMPLETED', response_code = ?, response_body = ?, lease_until = NULL, updated_at = now()
                WHERE key = ? AND status = 'IN_PROGRESS'
                """, response.status(), response.body(), key) == 1;
    }

    /**
     * Someone else owns this key. Poll every 50 ms for up to 10 s:
     * - different endpoint or body -> 422 (the key was reused for another request);
     * - COMPLETED -> the stored response, byte for byte;
     * - lease expired (owner died) and {@code takeover} given -> take the claim over and run it;
     * - still running after 10 s -> 409 REQUEST_IN_PROGRESS with Retry-After (not stored).
     * The 10 s is how long this HTTP call waits, so it is measured locally; every
     * correctness check (lease expiry) is done with the database clock.
     */
    public ResponseEntity<byte[]> awaitResult(String key, String endpoint, String hash,
                                              Supplier<ResponseEntity<byte[]>> takeover) {
        long deadline = System.nanoTime() + MAX_WAIT_MILLIS * 1_000_000;
        while (true) {
            KeyRow row = load(key);
            if (!row.endpoint().equals(endpoint) || !row.requestHash().equals(hash)) {
                return json.response(422, ApiError.of("IDEMPOTENCY_KEY_REUSED")).toEntity();
            }
            if (row.completed()) {
                return new ApiResponse(row.responseCode(), row.responseBody()).toEntity();
            }
            if (takeover != null && row.leaseExpired() && takeOver(key)) {
                return takeover.get();
            }
            if (System.nanoTime() > deadline) {
                HttpHeaders retryAfter = new HttpHeaders();
                retryAfter.set(HttpHeaders.RETRY_AFTER, "1");
                return json.response(409, ApiError.of("REQUEST_IN_PROGRESS")).toEntity(retryAfter);
            }
            sleep(POLL_MILLIS);
        }
    }

    /** A missing, blank or oversized key is a 400 and is never stored. */
    public static boolean isValidKey(String key) {
        return key != null && !key.isBlank() && key.length() <= 200;
    }

    public static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Business write and stored response in one transaction. If someone else stored a
     * response first (we were slow and our claim was taken over), roll back our write and
     * return theirs.
     */
    private ResponseEntity<byte[]> runAndStore(String key, Supplier<ApiResponse> handler) {
        try {
            return tx.execute(status -> {
                ApiResponse response = handler.get();
                if (!complete(key, response)) {
                    throw new AlreadyCompleted();
                }
                return response;
            }).toEntity();
        } catch (AlreadyCompleted e) {
            KeyRow row = load(key);
            return new ApiResponse(row.responseCode(), row.responseBody()).toEntity();
        } catch (RuntimeException e) {
            // Nothing was committed. Expire our lease so the client's retry runs at once.
            jdbc.update("UPDATE idempotency_keys SET lease_until = now() WHERE key = ? AND status = 'IN_PROGRESS'", key);
            throw e;
        }
    }

    /** Only one caller can win this: the WHERE re-checks the lease under the row lock. NULL leases never expire. */
    private boolean takeOver(String key) {
        return jdbc.update("""
                UPDATE idempotency_keys SET lease_until = now() + interval '30 seconds', updated_at = now()
                WHERE key = ? AND status = 'IN_PROGRESS' AND lease_until < now()
                """, key) == 1;
    }

    private record KeyRow(String endpoint, String requestHash, boolean completed, boolean leaseExpired,
                          Integer responseCode, byte[] responseBody) {}

    private KeyRow load(String key) {
        List<KeyRow> rows = jdbc.query("""
                SELECT endpoint, request_hash, status = 'COMPLETED' AS completed,
                       coalesce(lease_until < now(), false) AS lease_expired, response_code, response_body
                FROM idempotency_keys WHERE key = ?
                """,
                (rs, i) -> new KeyRow(rs.getString("endpoint"), rs.getString("request_hash"),
                        rs.getBoolean("completed"), rs.getBoolean("lease_expired"),
                        (Integer) rs.getObject("response_code"), rs.getBytes("response_body")),
                key);
        if (rows.isEmpty()) {
            // Keys are never deleted, so a key that conflicted on INSERT always has a row.
            throw new IllegalStateException("idempotency key vanished: " + key);
        }
        return rows.get(0);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for idempotency key", e);
        }
    }

    private static final class AlreadyCompleted extends RuntimeException {}
}
