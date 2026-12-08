package com.aptos.inventory.checkout;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Chaos hook for the crash matrix. With CRASH_AT=AFTER_PAYMENT_PENDING (for example) the
 * replica halts the JVM at that point, like kill -9: no shutdown hooks, no cleanup, open
 * transactions are rolled back by Postgres when the connection drops. Unset: does nothing.
 */
@Component
public class CrashSwitch {

    private static final Logger log = LoggerFactory.getLogger(CrashSwitch.class);

    private final String crashAt;

    public CrashSwitch(@Value("${CRASH_AT:}") String crashAt) {
        this.crashAt = crashAt;
    }

    /** Points: AFTER_ORDER_CREATED, AFTER_CHARGE_CALL, and AFTER_&lt;state&gt; for every saga state. */
    public void reached(String point) {
        if (point.equals(crashAt)) {
            log.error("CRASH_AT={} reached: halting the JVM", point);
            Runtime.getRuntime().halt(137);
        }
    }
}
