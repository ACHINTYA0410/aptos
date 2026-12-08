package com.aptos.inventory;

import java.nio.file.Path;

import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * The real mock payment provider (harness/mock_payment), built and started once per test run.
 * If TEST_PAYMENT_URL is set (machines without Docker), that running instance is used instead.
 */
public final class MockPayment {

    private static String url;

    private MockPayment() {}

    public static synchronized String url() {
        if (url == null) {
            String external = System.getenv("TEST_PAYMENT_URL");
            if (external != null) {
                url = external;
            } else {
                GenericContainer<?> container = new GenericContainer<>(
                        new ImageFromDockerfile().withFileFromPath(".", Path.of("..", "harness", "mock_payment")))
                        .withExposedPorts(8000)
                        .waitingFor(Wait.forHttp("/health"));
                container.start();
                url = "http://" + container.getHost() + ":" + container.getMappedPort(8000);
            }
        }
        return url;
    }

    /** Force every charge to one outcome (CHARGED, DECLINED, TIMEOUT), or null for random outcomes. */
    public static void alwaysOutcome(String outcome) {
        String body = outcome == null ? "{\"always\":null}" : "{\"always\":\"" + outcome + "\"}";
        RestClient.create(url()).post().uri("/admin/mode")
                .header("Content-Type", "application/json").body(body).retrieve().toBodilessEntity();
    }

    /** An IN_FLIGHT charge reaches the provider now. Returns the provider's status for the id. */
    public static String land(String chargeId) {
        return RestClient.create(url()).post().uri("/admin/land/{id}", chargeId)
                .retrieve().body(ChargeStatus.class).status();
    }

    /** How many times money was actually taken for this charge id. */
    public static int timesCharged(String chargeId) {
        return RestClient.create(url()).get().uri("/admin/charges/{id}/count", chargeId)
                .retrieve().body(ChargeCount.class).count();
    }

    record ChargeCount(int count) {}

    record ChargeStatus(String status) {}
}
