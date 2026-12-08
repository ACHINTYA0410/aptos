package com.aptos.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;

/** The database itself must refuse writes that break the stock or idempotency invariants. */
class SchemaConstraintsTest extends PostgresTestBase {

    @Autowired
    TestRestTemplate http;

    @BeforeEach
    void seed() {
        resetDatabase();
        node("W1", "WAREHOUSE", 12.97, 77.59);
        stock("W1", "A", 10, 2);
    }

    @Test
    void sellingMoreThanInitialIsRejected() {
        assertThatThrownBy(() -> jdbc.update("UPDATE stock SET sold = 11 WHERE node_id = 'W1' AND sku = 'A'"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("stock_units_conserved");
    }

    @Test
    void sellingIntoSafetyStockIsRejected() {
        // Units are conserved (1 + 9 = 10), but available would drop below safety stock 2.
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE stock SET available = available - 9, sold = sold + 9 WHERE node_id = 'W1' AND sku = 'A'"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("stock_safety_kept");
    }

    @Test
    void negativeReservedIsRejected() {
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE stock SET available = available + 1, reserved = reserved - 1 WHERE node_id = 'W1' AND sku = 'A'"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("stock_non_negative");
    }

    @Test
    void sellingWithinSellableStockIsAllowed() {
        jdbc.update("UPDATE stock SET available = available - 8, sold = sold + 8 WHERE node_id = 'W1' AND sku = 'A'");

        assertThat(column("available", "W1", "A")).isEqualTo(2);
        assertThat(column("sold", "W1", "A")).isEqualTo(8);
    }

    @Test
    void completedIdempotencyResponseCannotBeOverwritten() {
        jdbc.update("""
                INSERT INTO idempotency_keys (key, endpoint, request_hash, status, response_code, response_body)
                VALUES ('k1', '/reservations', 'h', 'COMPLETED', 201, '{"a":1}'::bytea)
                """);

        assertThatThrownBy(() -> jdbc.update("UPDATE idempotency_keys SET response_code = 500 WHERE key = 'k1'"))
                .isInstanceOf(UncategorizedSQLException.class)
                .hasMessageContaining("is COMPLETED and cannot be changed");
    }

    @Test
    void completedIdempotencyRowMustCarryAResponse() {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO idempotency_keys (key, endpoint, request_hash, status)
                VALUES ('k2', '/reservations', 'h', 'COMPLETED')
                """))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("idempotency_response_iff_completed");
    }

    @Test
    void databaseSessionsUseUtcWhateverTheHostZone() {
        // The JDBC driver sends the JVM zone at connect. A Windows host reports legacy ids
        // such as "Asia/Calcutta" that the postgres:16 image rejects, so the JVM is pinned to UTC.
        assertThat(jdbc.queryForObject("SHOW TimeZone", String.class)).isEqualTo("UTC");
    }

    @Test
    void healthReportsReplicaId() {
        assertThat(http.getForObject("/health", String.class)).isEqualTo("{\"status\":\"UP\",\"replica\":\"test-replica\"}");
    }

    @Test
    void allocationCompareRunsBothAllocatorsOnTheBriefExample() {
        String body = """
                {"lines":[{"sku":"A","qty":1},{"sku":"B","qty":1},{"sku":"C","qty":1}],
                 "candidates":[{"nodeId":"W1","distanceKm":10,"available":{"A":5,"B":5}},
                               {"nodeId":"S7","distanceKm":5,"available":{"C":5}},
                               {"nodeId":"W2","distanceKm":40,"available":{"A":5,"B":5,"C":5}}]}""";

        HttpTestSupport.Reply reply = HttpTestSupport.post(http, "/admin/allocation/compare", null, body);

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.json().get("optimal").get("shipments").size()).isEqualTo(1);
        assertThat(reply.json().get("greedy").get("shipments").size()).isEqualTo(2);
    }

    @Test
    void adminStockListsRows() {
        assertThat(http.getForObject("/admin/stock", String.class)).isEqualTo(
                "[{\"nodeId\":\"W1\",\"sku\":\"A\",\"initial\":10,\"available\":10,\"reserved\":0,\"sold\":0,\"safetyStock\":2}]");
    }
}
