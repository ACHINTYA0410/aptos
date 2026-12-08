package com.aptos.inventory.reservation;

import static com.aptos.inventory.HttpTestSupport.reserve;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;

import com.aptos.inventory.HttpTestSupport.Reply;
import com.aptos.inventory.PostgresTestBase;

class ReservationTest extends PostgresTestBase {

    // Customer in central Bengaluru; W1 ~2 km away, S7 ~1 km away, W2 ~40 km away.
    static final double LAT = 12.97;
    static final double LON = 77.59;

    @Autowired
    TestRestTemplate http;

    @Autowired
    ExpirySweeper sweeper;

    @Autowired
    DataSource dataSource;

    @BeforeEach
    void seed() {
        resetDatabase();
        node("W1", "WAREHOUSE", 12.99, 77.59);
        node("S7", "STORE", 12.98, 77.59);
        node("W2", "WAREHOUSE", 13.33, 77.59);
    }

    @Test
    void holdTakesStockAndExpiryReturnsIt() {
        stock("W1", "A", 10, 0);

        Reply reply = reserve(http, LAT, LON, "A:3");

        assertThat(reply.status()).isEqualTo(201);
        assertThat(reply.json().get("status").asText()).isEqualTo("HELD");
        assertThat(column("available", "W1", "A")).isEqualTo(7);
        assertThat(column("reserved", "W1", "A")).isEqualTo(3);

        // Move time by editing the row, never by sleeping.
        jdbc.update("UPDATE reservations SET expires_at = now() - interval '1 second'");
        sweeper.sweepOnce();

        assertThat(column("available", "W1", "A")).isEqualTo(10);
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM reservations", String.class)).isEqualTo("EXPIRED");
    }

    @Test
    void holdExpiresAboutFiveMinutesFromDatabaseNow() {
        stock("W1", "A", 10, 0);

        reserve(http, LAT, LON, "A:1");

        Double seconds = jdbc.queryForObject(
                "SELECT extract(epoch FROM expires_at - now()) FROM reservations", Double.class);
        assertThat(seconds).isBetween(290.0, 300.0);
    }

    @Test
    void sweeperLeavesUnexpiredHoldsAlone() {
        stock("W1", "A", 10, 0);
        reserve(http, LAT, LON, "A:3");

        assertThat(sweeper.sweepOnce()).isZero();

        assertThat(column("reserved", "W1", "A")).isEqualTo(3);
    }

    @Test
    void lastUnitRaceHasExactlyOneWinner() throws Exception {
        stock("W1", "B", 1, 0);
        int threads = 50;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Reply>> replies = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            replies.add(pool.submit(() -> {
                startGate.await();
                return reserve(http, LAT, LON, "B:1");
            }));
        }
        startGate.countDown();

        int won = 0;
        int outOfStock = 0;
        for (Future<Reply> f : replies) {
            Reply r = f.get();
            if (r.status() == 201) {
                won++;
            } else if (r.status() == 409 && r.json().get("error").asText().equals("OUT_OF_STOCK")) {
                outOfStock++;
            }
        }
        pool.shutdown();

        assertThat(won).isEqualTo(1);
        assertThat(outOfStock).isEqualTo(49);
        assertThat(column("sold", "W1", "B") + column("reserved", "W1", "B")).isLessThanOrEqualTo(1);
        assertUnitsConserved();
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 200})
    void aHundredUnitsOnFiveNodesGoToExactlyAHundredBuyers(int buyers) throws Exception {
        // Every buyer's first plan picks the nearest node, so most first attempts lose a race.
        // A 409 is only correct once the stock is really gone: exactly 100 must win. With 200
        // buyers a falsely rejected buyer's unit just goes to someone else; with 100, every
        // buyer must win, so a single false OUT_OF_STOCK fails the test.
        for (int n = 1; n <= 5; n++) {
            node("H" + n, "WAREHOUSE", 12.97 + n * 0.01, 77.59);
            stock("H" + n, "HOT", 20, 0);
        }
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(buyers);
        List<Future<Reply>> replies = new ArrayList<>();
        for (int i = 0; i < buyers; i++) {
            replies.add(pool.submit(() -> {
                startGate.await();
                return reserve(http, LAT, LON, "HOT:1");
            }));
        }
        startGate.countDown();

        int won = 0;
        int outOfStock = 0;
        for (Future<Reply> f : replies) {
            Reply r = f.get();
            if (r.status() == 201) {
                won++;
            } else if (r.status() == 409 && r.json().get("error").asText().equals("OUT_OF_STOCK")) {
                outOfStock++;
            }
        }
        pool.shutdown();

        assertThat(won).isEqualTo(100);
        assertThat(outOfStock).isEqualTo(buyers - 100);
        assertThat(jdbc.queryForObject("SELECT sum(reserved) FROM stock WHERE sku = 'HOT'", Integer.class)).isEqualTo(100);
        assertThat(jdbc.queryForObject("SELECT sum(available) FROM stock WHERE sku = 'HOT'", Integer.class)).isZero();
        assertUnitsConserved();
    }

    @Test
    void safetyStockIsNeverReserved() {
        // S7 is nearest but only 1 unit above safety stock; W2 is far but can serve.
        stock("S7", "A", 3, 2);
        stock("W2", "A", 5, 0);

        Reply reply = reserve(http, LAT, LON, "A:2");

        assertThat(reply.status()).isEqualTo(201);
        assertThat(column("available", "S7", "A")).isEqualTo(3);
        assertThat(column("reserved", "S7", "A")).isZero();
        assertThat(column("reserved", "W2", "A")).isEqualTo(2);
    }

    @Test
    void safetyStockAloneCannotServeAnOrder() {
        stock("S7", "A", 3, 2);

        Reply reply = reserve(http, LAT, LON, "A:2");

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.json().get("error").asText()).isEqualTo("OUT_OF_STOCK");
        assertThat(column("available", "S7", "A")).isEqualTo(3);
    }

    @Test
    void cartIsAllOrNothing() {
        stock("W1", "A", 10, 0);
        stock("W1", "B", 0, 0);

        Reply reply = reserve(http, LAT, LON, "A:2", "B:1");

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.json().get("error").asText()).isEqualTo("OUT_OF_STOCK");
        assertThat(reply.json().get("sku").asText()).isEqualTo("B");
        assertThat(column("available", "W1", "A")).isEqualTo(10);
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isZero();
    }

    @Test
    void oppositeLineOrderDoesNotDeadlock() throws Exception {
        int pairs = 200;
        // X only at W1 and Y only at S7: every cart locks one row on each node. Taken in cart
        // order, "X then Y" and "Y then X" would lock the two rows in opposite orders.
        stock("W1", "X", 2 * pairs, 0);
        stock("S7", "Y", 2 * pairs, 0);
        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<Reply>> replies = new ArrayList<>();
        for (int i = 0; i < pairs; i++) {
            replies.add(pool.submit(() -> {
                startGate.await();
                return reserve(http, LAT, LON, "X:1", "Y:1");
            }));
            replies.add(pool.submit(() -> {
                startGate.await();
                return reserve(http, LAT, LON, "Y:1", "X:1");
            }));
        }
        startGate.countDown();

        List<String> failures = new ArrayList<>();
        for (Future<Reply> f : replies) {
            Reply r = f.get();
            if (r.status() != 201) {
                failures.add(r.status() + " " + r.body());
            }
        }
        pool.shutdown();

        assertThat(failures).isEmpty();
        assertThat(column("reserved", "W1", "X")).isEqualTo(pairs * 2);
        assertThat(column("reserved", "S7", "Y")).isEqualTo(pairs * 2);
        assertUnitsConserved();
    }

    @Test
    void sweeperNeverExpiresAReservationThatIsCheckingOut() {
        stock("W1", "A", 10, 0);
        reserve(http, LAT, LON, "A:3");
        jdbc.update("UPDATE reservations SET status = 'CHECKING_OUT', expires_at = now() - interval '1 hour'");

        assertThat(sweeper.sweepOnce()).isZero();

        assertThat(jdbc.queryForObject("SELECT status FROM reservations", String.class)).isEqualTo("CHECKING_OUT");
        assertThat(column("reserved", "W1", "A")).isEqualTo(3);
        assertThat(column("available", "W1", "A")).isEqualTo(7);
    }

    @Test
    void twoSweepersReleaseEachExpiredHoldExactlyOnce() throws Exception {
        int holds = 60;
        stock("W1", "A", holds, 0);
        for (int i = 0; i < holds; i++) {
            assertThat(reserve(http, LAT, LON, "A:1").status()).isEqualTo(201);
        }
        jdbc.update("UPDATE reservations SET expires_at = now() - interval '1 second'");

        // Two "replicas" sweep at the same moment, repeatedly, until nothing is left.
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<Integer> first = pool.submit(() -> sweepUntilEmpty(startGate));
        Future<Integer> second = pool.submit(() -> sweepUntilEmpty(startGate));
        startGate.countDown();
        int released = first.get() + second.get();
        pool.shutdown();

        assertThat(released).isEqualTo(holds);
        assertThat(column("available", "W1", "A")).isEqualTo(holds);
        assertThat(column("reserved", "W1", "A")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE status = 'EXPIRED'", Integer.class))
                .isEqualTo(holds);
    }

    @Test
    void loserOfARaceForTheOneShipmentNodeIsReplannedNotRejected() throws Exception {
        stock("W2", "A", 1, 0);   // far, but ships the whole cart in one shipment
        stock("W2", "B", 1, 0);
        stock("W1", "A", 1, 0);   // near, one SKU each: a two-shipment plan
        stock("S7", "B", 1, 0);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection otherCart = dataSource.getConnection(); Statement sql = otherCart.createStatement()) {
            // Another cart takes W2's units but has not committed: our snapshot still sees them.
            otherCart.setAutoCommit(false);
            sql.executeUpdate("UPDATE stock SET available = available - 1, reserved = reserved + 1 WHERE node_id = 'W2'");

            Future<Reply> ours = pool.submit(() -> reserve(http, LAT, LON, "A:1", "B:1"));
            waitUntilASessionIsBlockedOnARowLock();
            otherCart.commit();

            Reply reply = ours.get();
            assertThat(reply.status()).isEqualTo(201);
            List<String> nodes = new ArrayList<>();
            reply.json().get("lines").forEach(l -> nodes.add(l.get("nodeId").asText()));
            assertThat(nodes).containsExactlyInAnyOrder("W1", "S7");
        } finally {
            pool.shutdown();
        }
        assertUnitsConserved();
    }

    private void waitUntilASessionIsBlockedOnARowLock() throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Integer waiting = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock'
                    """, Integer.class);
            if (waiting > 0) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the reservation never blocked on the other cart's row lock");
    }

    private int sweepUntilEmpty(CountDownLatch startGate) throws InterruptedException {
        startGate.await();
        int total = 0;
        int n;
        do {
            n = sweeper.sweepOnce(25);
            total += n;
        } while (n > 0);
        return total;
    }
}
