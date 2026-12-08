package com.aptos.inventory.checkout;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Resumes sagas nobody is driving: their driver died (kill -9) or handed the lease back to
 * wait for the payment provider. Runs on every replica every second; FOR UPDATE SKIP LOCKED
 * plus the lease make sure each order has one driver at a time.
 */
@Component
public class RecoveryWorker {

    private static final Logger log = LoggerFactory.getLogger(RecoveryWorker.class);
    static final int BATCH = 5;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final TransactionTemplate tx;
    private final CheckoutSaga saga;
    private final String replicaId;

    public RecoveryWorker(JdbcTemplate jdbc, NamedParameterJdbcTemplate named, TransactionTemplate tx,
                          CheckoutSaga saga, @Value("${replica-id}") String replicaId) {
        this.jdbc = jdbc;
        this.named = named;
        this.tx = tx;
        this.saga = saga;
        this.replicaId = replicaId;
    }

    @Scheduled(fixedDelay = 1000)
    public void scheduledRecovery() {
        recoverOnce();
    }

    /** Takes over up to {@value #BATCH} orders whose lease has expired and drives each. Returns how many. */
    public int recoverOnce() {
        String owner = replicaId + ":recovery:" + UUID.randomUUID();
        List<UUID> claimed = tx.execute(status -> {
            List<UUID> ids = jdbc.queryForList("""
                    SELECT id FROM orders
                    WHERE state NOT IN ('CONFIRMED', 'PAYMENT_DECLINED', 'FAILED') AND lease_until < now()
                    ORDER BY lease_until
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                    """, UUID.class, BATCH);
            if (!ids.isEmpty()) {
                named.update("""
                        UPDATE orders SET lease_owner = :owner, lease_until = now() + interval '30 seconds',
                                          attempts = attempts + 1
                        WHERE id IN (:ids)
                        """, Map.of("owner", owner, "ids", ids));
            }
            return ids;
        });
        for (UUID orderId : claimed) {
            try {
                saga.drive(orderId, owner);
            } catch (RuntimeException e) {
                log.error("recovery of order {} stopped: {}", orderId, e.toString());
            }
        }
        return claimed.size();
    }
}
