package com.aptos.inventory.checkout;

import static com.aptos.inventory.HttpTestSupport.cart;
import static com.aptos.inventory.HttpTestSupport.get;
import static com.aptos.inventory.HttpTestSupport.post;
import static com.aptos.inventory.HttpTestSupport.reserve;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.aptos.inventory.HttpTestSupport.Reply;
import com.aptos.inventory.InventoryApplication;
import com.aptos.inventory.MockPayment;
import com.aptos.inventory.PostgresTestBase;
import com.aptos.inventory.TestCrashSwitch;
import com.aptos.inventory.reservation.ExpirySweeper;

class CheckoutTest extends PostgresTestBase {

    static final double LAT = 12.97;
    static final double LON = 77.59;

    @Autowired
    TestRestTemplate http;

    @Autowired
    RecoveryWorker recovery;

    @Autowired
    ExpirySweeper sweeper;

    @BeforeEach
    void seed() {
        resetDatabase();
        TestCrashSwitch.crashAt = null;
        MockPayment.alwaysOutcome("CHARGED");
        node("W1", "WAREHOUSE", 12.99, 77.59);
        stock("W1", "A", 10, 0);
    }

    @AfterEach
    void noCrash() {
        TestCrashSwitch.crashAt = null;
        MockPayment.alwaysOutcome(null);
    }

    @Test
    void declineReturnsStockToItsExactPriorLevel() {
        String reservationId = holdThree();
        MockPayment.alwaysOutcome("DECLINED");

        Reply reply = checkout("k-decline", reservationId);

        assertThat(reply.status()).isEqualTo(402);
        assertThat(reply.json().get("error").asText()).isEqualTo("PAYMENT_DECLINED");
        assertThat(column("available", "W1", "A")).isEqualTo(10);
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(column("sold", "W1", "A")).isZero();
        assertThat(count("shipments")).isZero();
        assertThat(reservationStatus(reservationId)).isEqualTo("RELEASED");
        assertThat(orderState()).isEqualTo("PAYMENT_DECLINED");
        assertThat(MockPayment.timesCharged(orderId())).isZero();
    }

    @Test
    void successSellsTheHeldUnitsAndRecordsShipments() {
        String reservationId = holdThree();

        Reply reply = checkout("k-ok", reservationId);

        assertThat(reply.status()).isEqualTo(201);
        assertThat(reply.json().get("state").asText()).isEqualTo("CONFIRMED");
        assertThat(reply.json().get("shipments").get(0).get("nodeId").asText()).isEqualTo("W1");
        assertThat(column("sold", "W1", "A")).isEqualTo(3);
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(column("available", "W1", "A")).isEqualTo(7);
        assertUnitsConserved();
        assertThat(reservationStatus(reservationId)).isEqualTo("CONSUMED");
        assertThat(MockPayment.timesCharged(orderId())).isEqualTo(1);
        assertThat(get(http, "/orders/" + orderId()).json().get("events").size()).isEqualTo(6);
        assertThat(get(http, "/orders/" + orderId() + "/allocation").json().get("explanation").asText())
                .startsWith("1 shipment from W1");
    }

    @Test
    void replayReturnsTheSameBytesAndCreatesNoSecondOrder() {
        String reservationId = holdThree();

        Reply first = checkout("k-replay", reservationId);
        Reply second = checkout("k-replay", reservationId);

        assertThat(second.status()).isEqualTo(first.status());
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(count("orders")).isEqualTo(1);
        assertThat(MockPayment.timesCharged(orderId())).isEqualTo(1);
    }

    @Test
    void expiredReservationIsRejectedAndNothingIsCharged() {
        String reservationId = holdThree();
        jdbc.update("UPDATE reservations SET expires_at = now() - interval '1 second'");

        Reply reply = checkout("k-expired", reservationId);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.json().get("error").asText()).isEqualTo("RESERVATION_EXPIRED");
        assertThat(MockPayment.timesCharged(orderId())).isZero();
        // The hold is still HELD; the sweeper returns it, not the checkout.
        sweeper.sweepOnce();
        assertThat(column("available", "W1", "A")).isEqualTo(10);
    }

    @Test
    void twoKeysCheckingOutOneReservationMakeOneOrder() throws Exception {
        String reservationId = holdThree();
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<Reply> a = pool.submit(() -> {
            startGate.await();
            return checkout("k-a", reservationId);
        });
        Future<Reply> b = pool.submit(() -> {
            startGate.await();
            return checkout("k-b", reservationId);
        });
        startGate.countDown();
        List<Integer> statuses = new ArrayList<>(List.of(a.get().status(), b.get().status()));
        pool.shutdown();

        assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        assertThat(count("orders")).isEqualTo(1);
        assertThat(column("sold", "W1", "A")).isEqualTo(3);
    }

    @Test
    void lastUnitRaceAcrossTwoAppInstances() throws Exception {
        stock("W1", "B", 1, 0);
        try (ConfigurableApplicationContext second = startSecondInstance()) {
            TestRestTemplate otherHttp = clientFor(second);
            String body = cart(LAT, LON, "B:1");
            CountDownLatch startGate = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            Future<Reply> one = pool.submit(() -> {
                startGate.await();
                return post(http, "/checkout", "race-1", body);
            });
            Future<Reply> two = pool.submit(() -> {
                startGate.await();
                return post(otherHttp, "/checkout", "race-2", body);
            });
            startGate.countDown();
            List<Integer> statuses = List.of(one.get().status(), two.get().status());
            pool.shutdown();

            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
            assertThat(column("sold", "W1", "B")).isEqualTo(1);
            assertThat(column("reserved", "W1", "B")).isZero();
        }
    }

    @Test
    void timeoutReturns202AndRecoveryFinishesTheOrder() {
        String reservationId = holdThree();
        MockPayment.alwaysOutcome("TIMEOUT");

        Reply first = checkout("k-timeout", reservationId);

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.json().get("state").asText()).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(column("reserved", "W1", "A")).isEqualTo(3);

        // Whether the provider took the money or not, recovery must end with exactly one charge.
        MockPayment.alwaysOutcome("CHARGED");
        expireLeases();
        recovery.recoverOnce();

        assertThat(orderState()).isEqualTo("CONFIRMED");
        assertThat(MockPayment.timesCharged(orderId())).isEqualTo(1);
        assertThat(column("sold", "W1", "A")).isEqualTo(3);
        // The stored result is still the original 202.
        assertThat(checkout("k-timeout", reservationId).body()).isEqualTo(first.body());
    }

    @Test
    void unresolvedPaymentPastDeadlineIsRefundedAndReleased() {
        String reservationId = holdThree();
        MockPayment.alwaysOutcome("TIMEOUT");
        checkout("k-deadline", reservationId);

        jdbc.update("UPDATE orders SET deadline_at = now() - interval '1 second'");
        expireLeases();
        recovery.recoverOnce();

        assertThat(orderState()).isEqualTo("FAILED");
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(column("available", "W1", "A")).isEqualTo(10);
        // Charged or not, the refund leaves REFUNDED (a tombstone if nothing was taken).
        assertThat(paymentStatus(orderId())).isEqualTo("REFUNDED");
    }

    @Test
    void notFoundIsNotNotChargedAndALateOriginalChargeTakesNoSecondPayment() {
        String reservationId = holdThree();
        MockPayment.alwaysOutcome("IN_FLIGHT");

        Reply first = checkout("k-inflight", reservationId);

        assertThat(first.status()).isEqualTo(202);
        assertThat(paymentStatus(orderId())).isEqualTo("NOT_FOUND");
        assertThat(column("reserved", "W1", "A")).isEqualTo(3);

        // Recovery: the provider says NOT_FOUND, so the saga re-sends with the same charge id.
        MockPayment.alwaysOutcome("CHARGED");
        expireLeases();
        recovery.recoverOnce();
        // Then the original request finally reaches the provider.
        assertThat(MockPayment.land(orderId())).isEqualTo("CHARGED");

        assertThat(eventDetails()).anyMatch(d -> d.contains("re-sending with the same charge id"));
        assertThat(orderState()).isEqualTo("CONFIRMED");
        assertThat(MockPayment.timesCharged(orderId())).isEqualTo(1);
        assertThat(column("sold", "W1", "A")).isEqualTo(3);
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(count("shipments")).isEqualTo(1);
        assertUnitsConserved();
    }

    @Test
    void notFoundPastTheDeadlineIsRefundedReleasedAndALateChargeIsRefused() {
        String reservationId = holdThree();
        MockPayment.alwaysOutcome("IN_FLIGHT");
        checkout("k-inflight-deadline", reservationId);

        // Before the deadline NOT_FOUND only leads to a re-send; the stock stays held.
        expireLeases();
        recovery.recoverOnce();
        assertThat(paymentStatus(orderId())).isEqualTo("NOT_FOUND");
        assertThat(orderState()).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(column("reserved", "W1", "A")).isEqualTo(3);

        jdbc.update("UPDATE orders SET deadline_at = now() - interval '1 second'");
        expireLeases();
        recovery.recoverOnce();

        assertThat(paymentStatus(orderId())).isEqualTo("REFUNDED");     // tombstone
        assertThat(MockPayment.land(orderId())).isEqualTo("REFUNDED");  // the late charge is refused
        assertThat(MockPayment.timesCharged(orderId())).isZero();
        assertThat(orderState()).isEqualTo("FAILED");
        assertThat(reservationStatus(reservationId)).isEqualTo("RELEASED");
        assertThat(column("available", "W1", "A")).isEqualTo(10);
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(column("sold", "W1", "A")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"AFTER_ORDER_CREATED", "AFTER_RESERVATION_CONFIRMED", "AFTER_PAYMENT_PENDING",
            "AFTER_CHARGE_CALL", "AFTER_PAID", "AFTER_ALLOCATED"})
    void killedMidCheckoutIsFinishedByRecoveryExactlyOnce(String crashPoint) {
        String reservationId = holdThree();
        TestCrashSwitch.crashAt = crashPoint;

        Reply crashed = checkout("k-crash", reservationId);
        TestCrashSwitch.crashAt = null;

        assertThat(crashed.status()).isEqualTo(500);
        expireLeases();
        assertThat(recovery.recoverOnce()).isEqualTo(1);

        assertThat(orderState()).isEqualTo("CONFIRMED");
        assertThat(MockPayment.timesCharged(orderId())).isEqualTo(1);
        assertThat(column("sold", "W1", "A")).isEqualTo(3);
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(count("shipments")).isEqualTo(1);
        Reply replay = checkout("k-crash", reservationId);
        assertThat(replay.status()).isEqualTo(201);
        assertThat(checkout("k-crash", reservationId).body()).isEqualTo(replay.body());
    }

    @Test
    void allocationFailureAfterPaymentRefundsAndNeverSells() {
        String reservationId = holdThree();
        TestCrashSwitch.crashAt = "AFTER_PAID";
        checkout("k-alloc", reservationId);
        TestCrashSwitch.crashAt = null;
        // Corrupt the books: the hold now claims more units than are reserved.
        jdbc.update("UPDATE reservation_lines SET qty = qty + 1");

        expireLeases();
        recovery.recoverOnce();

        assertThat(orderState()).isEqualTo("FAILED");
        assertThat(column("sold", "W1", "A")).isZero();
        assertThat(paymentStatus(orderId())).isEqualTo("REFUNDED");
        assertThat(jdbc.queryForObject("SELECT last_error FROM orders", String.class)).contains("ALLOCATION_FAILED");
    }

    @Test
    void replayLandingOnTheOtherReplicaIsByteIdentical() throws Exception {
        String reservationId = holdThree();
        try (ConfigurableApplicationContext second = startSecondInstance()) {
            Reply first = checkout("k-cross", reservationId);
            Reply onOtherReplica = post(clientFor(second), "/checkout", "k-cross", "{\"reservationId\":\"" + reservationId + "\"}");

            assertThat(onOtherReplica.status()).isEqualTo(first.status()).isEqualTo(201);
            assertThat(onOtherReplica.body()).isEqualTo(first.body());
            assertThat(count("orders")).isEqualTo(1);
        }
    }

    @Test
    void sameKeyOnBothReplicasAtOnceMakesOneOrderAndOneCharge() throws Exception {
        String reservationId = holdThree();
        String body = "{\"reservationId\":\"" + reservationId + "\"}";
        try (ConfigurableApplicationContext second = startSecondInstance()) {
            TestRestTemplate other = clientFor(second);
            CountDownLatch startGate = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            Future<Reply> a = pool.submit(() -> {
                startGate.await();
                return post(http, "/checkout", "k-both", body);
            });
            Future<Reply> b = pool.submit(() -> {
                startGate.await();
                return post(other, "/checkout", "k-both", body);
            });
            startGate.countDown();
            Reply fromThisReplica = a.get();
            Reply fromOtherReplica = b.get();
            pool.shutdown();

            assertThat(fromOtherReplica.status()).isEqualTo(fromThisReplica.status()).isEqualTo(201);
            assertThat(fromOtherReplica.body()).isEqualTo(fromThisReplica.body());
            assertThat(count("orders")).isEqualTo(1);
            assertThat(MockPayment.timesCharged(orderId())).isEqualTo(1);
        }
    }

    @Test
    void sweeperAndRecoveryRacingForOneReservationReleaseItExactlyOnce() throws Exception {
        String reservationId = holdThree();
        // The replica dies right after creating the order: order PENDING, hold still HELD.
        TestCrashSwitch.crashAt = "AFTER_ORDER_CREATED";
        checkout("k-sweep-race", reservationId);
        TestCrashSwitch.crashAt = null;
        // By the time anyone looks, the hold has expired and the lease has run out.
        jdbc.update("UPDATE reservations SET expires_at = now() - interval '1 second'");
        expireLeases();

        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<Integer> swept = pool.submit(() -> {
            startGate.await();
            return sweeper.sweepOnce();
        });
        Future<Integer> recovered = pool.submit(() -> {
            startGate.await();
            return recovery.recoverOnce();
        });
        startGate.countDown();
        // The sweeper must win the hold on its first pass, whichever runs first: recovery
        // never locks an expired reservation (see CheckoutSaga.step).
        assertThat(swept.get()).isEqualTo(1);
        assertThat(recovered.get()).isEqualTo(1);
        pool.shutdown();

        assertThat(column("available", "W1", "A")).isEqualTo(10);
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(reservationStatus(reservationId)).isEqualTo("EXPIRED");
        assertThat(orderState()).isEqualTo("FAILED");
        assertThat(MockPayment.timesCharged(orderId())).isZero();
        Reply replay = checkout("k-sweep-race", reservationId);
        assertThat(replay.status()).isEqualTo(409);
        assertThat(replay.json().get("error").asText()).isEqualTo("RESERVATION_EXPIRED");
    }

    @Test
    void inlineCheckoutOutOfStockIsA409AndCreatesNoOrder() {
        Reply reply = post(http, "/checkout", "k-inline", cart(LAT, LON, "A:11"));

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.json().get("error").asText()).isEqualTo("OUT_OF_STOCK");
        assertThat(count("orders")).isZero();
    }

    // ---- helpers ----

    private String holdThree() {
        Reply reply = reserve(http, LAT, LON, "A:3");
        assertThat(reply.status()).isEqualTo(201);
        return reply.json().get("reservationId").asText();
    }

    private Reply checkout(String key, String reservationId) {
        return post(http, "/checkout", key, "{\"reservationId\":\"" + reservationId + "\"}");
    }

    private void expireLeases() {
        jdbc.update("UPDATE orders SET lease_until = now() - interval '1 second'");
    }

    private String orderId() {
        return jdbc.queryForObject("SELECT id FROM orders", UUID.class).toString();
    }

    private String orderState() {
        return jdbc.queryForObject("SELECT state FROM orders", String.class);
    }

    private String reservationStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?::uuid", String.class, id);
    }

    private List<String> eventDetails() {
        return jdbc.queryForList("SELECT detail FROM order_events ORDER BY id", String.class);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private static String paymentStatus(String chargeId) {
        return new TestRestTemplate().getForObject(MockPayment.url() + "/charges/" + chargeId, String.class)
                .replaceAll(".*\"status\":\"([A-Z_]+)\".*", "$1");
    }

    private static TestRestTemplate clientFor(ConfigurableApplicationContext instance) {
        return new TestRestTemplate(new RestTemplateBuilder()
                .rootUri("http://localhost:" + instance.getEnvironment().getProperty("local.server.port")));
    }

    private static ConfigurableApplicationContext startSecondInstance() {
        return new SpringApplicationBuilder(InventoryApplication.class).run(
                "--server.port=0",
                "--replica-id=test-second",
                "--workers.enabled=false",
                "--spring.datasource.url=" + DB_URL,
                "--spring.datasource.username=" + DB_USER,
                "--spring.datasource.password=" + DB_PASSWORD,
                "--payment.url=" + MockPayment.url());
    }
}
