package com.aptos.inventory;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * A real Postgres 16 shared by every test class, with the Flyway migrations applied by the
 * Spring context. Normally a Testcontainers container; if TEST_DB_URL is set (for machines
 * without Docker) that database is used instead. Background workers are switched off so a
 * test decides exactly when a sweep or recovery pass runs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // accept-count: 200-thread race tests open 200 connections at once; Windows refuses
        // connections past Tomcat's default backlog of 100 instead of queueing them.
        properties = {"replica-id=test-replica", "workers.enabled=false", "server.tomcat.accept-count=500"})
@Import(TestCrashSwitch.Config.class)
public abstract class PostgresTestBase {

    protected static final String DB_URL;
    protected static final String DB_USER;
    protected static final String DB_PASSWORD;

    static {
        String external = System.getenv("TEST_DB_URL");
        if (external != null) {
            DB_URL = external;
            DB_USER = System.getenv().getOrDefault("TEST_DB_USER", "inventory");
            DB_PASSWORD = System.getenv().getOrDefault("TEST_DB_PASSWORD", "inventory");
        } else {
            PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");
            postgres.start();
            DB_URL = postgres.getJdbcUrl();
            DB_USER = postgres.getUsername();
            DB_PASSWORD = postgres.getPassword();
        }
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DB_URL);
        registry.add("spring.datasource.username", () -> DB_USER);
        registry.add("spring.datasource.password", () -> DB_PASSWORD);
        registry.add("payment.url", MockPayment::url);
    }

    @Autowired
    protected JdbcTemplate jdbc;

    protected void resetDatabase() {
        jdbc.update("""
                TRUNCATE nodes, stock, reservations, reservation_lines, orders, order_events,
                         shipments, shipment_lines, idempotency_keys CASCADE
                """);
    }

    protected void node(String id, String type, double lat, double lon) {
        jdbc.update("INSERT INTO nodes (id, type, name, lat, lon) VALUES (?, ?, ?, ?, ?)", id, type, id, lat, lon);
    }

    /** A stock row with nothing reserved or sold yet. */
    protected void stock(String nodeId, String sku, int units, int safetyStock) {
        jdbc.update("INSERT INTO stock (node_id, sku, initial, available, reserved, sold, safety_stock) VALUES (?, ?, ?, ?, 0, 0, ?)",
                nodeId, sku, units, units, safetyStock);
    }

    protected int column(String column, String nodeId, String sku) {
        return jdbc.queryForObject("SELECT " + column + " FROM stock WHERE node_id = ? AND sku = ?",
                Integer.class, nodeId, sku);
    }

    /** sold + reserved + available = initial for every row (the CHECK makes a violation impossible; this proves it). */
    protected void assertUnitsConserved() {
        Integer broken = jdbc.queryForObject(
                "SELECT count(*) FROM stock WHERE available + reserved + sold <> initial OR available < safety_stock",
                Integer.class);
        org.assertj.core.api.Assertions.assertThat(broken).isZero();
    }
}
