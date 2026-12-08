package com.aptos.inventory.admin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Lets the harness see which replica nginx routed a request to. */
@RestController
public class HealthController {

    private final String replicaId;

    public HealthController(@Value("${replica-id}") String replicaId) {
        this.replicaId = replicaId;
    }

    public record Health(String status, String replica) {}

    @GetMapping("/health")
    public Health health() {
        return new Health("UP", replicaId);
    }
}
