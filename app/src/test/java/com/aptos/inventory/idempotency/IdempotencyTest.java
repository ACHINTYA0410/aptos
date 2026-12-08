package com.aptos.inventory.idempotency;

import static com.aptos.inventory.HttpTestSupport.cart;
import static com.aptos.inventory.HttpTestSupport.post;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;

import com.aptos.inventory.HttpTestSupport.Reply;
import com.aptos.inventory.PostgresTestBase;

class IdempotencyTest extends PostgresTestBase {

    static final String BODY = cart(12.97, 77.59, "A:2");

    @Autowired
    TestRestTemplate http;

    @BeforeEach
    void seed() {
        resetDatabase();
        node("W1", "WAREHOUSE", 12.99, 77.59);
        stock("W1", "A", 10, 0);
    }

    @Test
    void writeWithoutKeyIsRejected() {
        Reply reply = post(http, "/reservations", null, BODY);

        assertThat(reply.status()).isEqualTo(400);
        assertThat(reply.json().get("error").asText()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(reservations()).isZero();
    }

    @Test
    void twentyConcurrentCallsRunTheHandlerOnce() throws Exception {
        int threads = 20;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Reply>> replies = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            replies.add(pool.submit(() -> {
                startGate.await();
                return post(http, "/reservations", "same-key", BODY);
            }));
        }
        startGate.countDown();

        Set<String> distinct = new HashSet<>();
        for (Future<Reply> f : replies) {
            Reply r = f.get();
            distinct.add(r.status() + " " + r.body());
        }
        pool.shutdown();

        assertThat(distinct).hasSize(1);
        assertThat(distinct.iterator().next()).startsWith("201 ");
        assertThat(reservations()).isEqualTo(1);
        assertThat(column("reserved", "W1", "A")).isEqualTo(2);
    }

    @Test
    void replayAfterCompletionIsByteIdentical() {
        Reply first = post(http, "/reservations", "k-replay", BODY);
        Reply second = post(http, "/reservations", "k-replay", BODY);

        assertThat(second.status()).isEqualTo(first.status()).isEqualTo(201);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(reservations()).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() {
        post(http, "/reservations", "k-reuse", BODY);

        Reply reply = post(http, "/reservations", "k-reuse", cart(12.97, 77.59, "A:3"));

        assertThat(reply.status()).isEqualTo(422);
        assertThat(reply.json().get("error").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(reservations()).isEqualTo(1);
    }

    @Test
    void anErrorResultIsReplayedToo() {
        String tooMany = cart(12.97, 77.59, "A:50");
        Reply first = post(http, "/reservations", "k-409", tooMany);
        // Stock arrives after the first call. The replay must still be the original 409.
        jdbc.update("UPDATE stock SET initial = 100, available = 100 WHERE sku = 'A'");

        Reply replay = post(http, "/reservations", "k-409", tooMany);

        assertThat(first.status()).isEqualTo(409);
        assertThat(replay.status()).isEqualTo(409);
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(reservations()).isZero();
    }

    @Test
    void abandonedClaimIsTakenOverAndCompletesOnce() {
        // A replica claimed this key and died before writing a result: no response, lease expired.
        jdbc.update("""
                INSERT INTO idempotency_keys (key, endpoint, request_hash, status, lease_until)
                VALUES ('k-orphan', '/reservations', ?, 'IN_PROGRESS', now() - interval '1 second')
                """, Idempotency.sha256(BODY.getBytes()));

        Reply first = post(http, "/reservations", "k-orphan", BODY);
        Reply replay = post(http, "/reservations", "k-orphan", BODY);

        assertThat(first.status()).isEqualTo(201);
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(reservations()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM idempotency_keys WHERE key = 'k-orphan'", String.class))
                .isEqualTo("COMPLETED");
    }

    @Test
    void liveClaimIsNotTakenOverAndTheCallerIsToldToRetry() {
        // The owner is still within its lease: wait (10 s max), then 409 with Retry-After.
        jdbc.update("""
                INSERT INTO idempotency_keys (key, endpoint, request_hash, status, lease_until)
                VALUES ('k-live', '/reservations', ?, 'IN_PROGRESS', now() + interval '1 minute')
                """, Idempotency.sha256(BODY.getBytes()));

        Reply reply = post(http, "/reservations", "k-live", BODY);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.json().get("error").asText()).isEqualTo("REQUEST_IN_PROGRESS");
        assertThat(reservations()).isZero();
        // A "please retry" is not a result: nothing was stored.
        assertThat(jdbc.queryForObject("SELECT status FROM idempotency_keys WHERE key = 'k-live'", String.class))
                .isEqualTo("IN_PROGRESS");
    }

    private int reservations() {
        return jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class);
    }
}
