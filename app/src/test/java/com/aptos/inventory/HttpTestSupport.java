package com.aptos.inventory;

import java.util.UUID;

import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Small helpers for calling the API the way a client would. */
public final class HttpTestSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpTestSupport() {}

    public record Reply(int status, String body) {
        public JsonNode json() {
            try {
                return JSON.readTree(body);
            } catch (Exception e) {
                throw new IllegalStateException("not JSON: " + body, e);
            }
        }
    }

    public static Reply post(TestRestTemplate http, String path, String key, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        ResponseEntity<String> response = http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        return new Reply(response.getStatusCode().value(), response.getBody());
    }

    public static Reply get(TestRestTemplate http, String path) {
        ResponseEntity<String> response = http.getForEntity(path, String.class);
        return new Reply(response.getStatusCode().value(), response.getBody());
    }

    /** POST /reservations with a fresh key. Lines are "SKU:qty" pairs. Customer at (lat, lon). */
    public static Reply reserve(TestRestTemplate http, double lat, double lon, String... lines) {
        return post(http, "/reservations", UUID.randomUUID().toString(), cart(lat, lon, lines));
    }

    public static String cart(double lat, double lon, String... lines) {
        StringBuilder json = new StringBuilder("{\"customer\":{\"lat\":" + lat + ",\"lon\":" + lon + "},\"lines\":[");
        for (int i = 0; i < lines.length; i++) {
            String[] parts = lines[i].split(":");
            json.append(i == 0 ? "" : ",").append("{\"sku\":\"").append(parts[0]).append("\",\"qty\":").append(parts[1]).append("}");
        }
        return json.append("]}").toString();
    }
}
