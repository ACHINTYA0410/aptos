package com.aptos.inventory.reservation;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.aptos.inventory.stock.StockRepository;

/**
 * Returns expired holds to stock. No API call is involved: every replica runs this every
 * second, and FOR UPDATE SKIP LOCKED hands each expired reservation to exactly one of them.
 *
 * Only HELD rows are touched. A reservation in CHECKING_OUT belongs to a checkout saga, which
 * either sells or releases it; the sweeper never competes with it.
 */
@Component
public class ExpirySweeper {

    static final int BATCH = 100;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final StockRepository stock;
    private final TransactionTemplate tx;

    public ExpirySweeper(JdbcTemplate jdbc, NamedParameterJdbcTemplate named, StockRepository stock, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.named = named;
        this.stock = stock;
        this.tx = tx;
    }

    @Scheduled(fixedDelay = 1000)
    public void scheduledSweep() {
        sweepOnce();
    }

    public int sweepOnce() {
        return sweepOnce(BATCH);
    }

    /** Expires up to {@code limit} holds in one transaction. Returns how many it released. */
    public int sweepOnce(int limit) {
        return tx.execute(status -> {
            // The row locks on these reservations are held until commit; another sweeper
            // skips them instead of waiting, and a checkout trying HELD -> CHECKING_OUT
            // waits, then sees EXPIRED and fails cleanly.
            List<UUID> expired = jdbc.queryForList("""
                    SELECT id FROM reservations
                    WHERE status = 'HELD' AND expires_at < now()
                    ORDER BY expires_at
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                    """, UUID.class, limit);
            if (expired.isEmpty()) {
                return 0;
            }
            stock.release(stock.heldBy(expired));
            named.update("UPDATE reservations SET status = 'EXPIRED' WHERE id IN (:ids)", Map.of("ids", expired));
            return expired.size();
        });
    }
}
