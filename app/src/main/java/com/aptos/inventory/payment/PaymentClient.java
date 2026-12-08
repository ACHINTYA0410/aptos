package com.aptos.inventory.payment;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Client for the payment provider. The charge id is our order id, and the provider dedupes
 * on it, so sending the same charge again can never take money twice. Any timeout, network
 * error or non-2xx reply means "we don't know", never "it failed".
 */
@Component
public class PaymentClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentClient.class);
    static final Duration TIMEOUT = Duration.ofSeconds(2);

    public enum ChargeResult { CHARGED, DECLINED, UNKNOWN }

    public enum QueryResult { CHARGED, NOT_CHARGED, NOT_FOUND, UNKNOWN }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ProviderReply(String status) {}

    private final RestClient http;

    public PaymentClient(@Value("${payment.url}") String baseUrl) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
        factory.setReadTimeout(TIMEOUT);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    public ChargeResult charge(String chargeId, long amount) {
        String status = call(() -> http.post().uri("/charges")
                .body(Map.of("charge_id", chargeId, "amount", amount))
                .retrieve().body(ProviderReply.class));
        return switch (status) {
            case "CHARGED" -> ChargeResult.CHARGED;
            // REFUNDED: we already refunded this id, so this charge took no money.
            case "DECLINED", "REFUNDED" -> ChargeResult.DECLINED;
            default -> ChargeResult.UNKNOWN;
        };
    }

    public QueryResult query(String chargeId) {
        String status = call(() -> http.get().uri("/charges/{id}", chargeId).retrieve().body(ProviderReply.class));
        return switch (status) {
            case "CHARGED" -> QueryResult.CHARGED;
            case "DECLINED", "REFUNDED" -> QueryResult.NOT_CHARGED;
            case "NOT_FOUND" -> QueryResult.NOT_FOUND;
            default -> QueryResult.UNKNOWN;
        };
    }

    /** True once the provider confirms no money is held for this id (refunded, or never charged). */
    public boolean refund(String chargeId) {
        String status = call(() -> http.post().uri("/refunds")
                .body(Map.of("charge_id", chargeId))
                .retrieve().body(ProviderReply.class));
        return status.equals("REFUNDED") || status.equals("DECLINED");
    }

    private interface ProviderCall {
        ProviderReply run();
    }

    private static String call(ProviderCall call) {
        try {
            ProviderReply reply = call.run();
            return reply == null || reply.status() == null ? "UNKNOWN" : reply.status();
        } catch (RestClientException e) {
            log.warn("payment provider call failed: {}", e.getMessage());
            return "UNKNOWN";
        }
    }
}
