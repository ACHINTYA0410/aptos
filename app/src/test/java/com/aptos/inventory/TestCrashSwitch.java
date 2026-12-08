package com.aptos.inventory;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import com.aptos.inventory.checkout.CrashSwitch;

/**
 * In tests a "crash" must not halt the test JVM. Instead the request thread throws an Error
 * at the chosen point: nothing after that point runs, the lease stays held by the "dead"
 * driver, and the database is left exactly as a kill -9 there would leave it.
 */
public class TestCrashSwitch extends CrashSwitch {

    public static volatile String crashAt;

    public TestCrashSwitch() {
        super("");
    }

    @Override
    public void reached(String point) {
        if (point.equals(crashAt)) {
            throw new SimulatedCrash(point);
        }
    }

    public static class SimulatedCrash extends Error {
        SimulatedCrash(String point) {
            super("simulated kill -9 at " + point);
        }
    }

    @TestConfiguration
    public static class Config {
        @Bean
        @Primary
        CrashSwitch testCrashSwitch() {
            return new TestCrashSwitch();
        }
    }
}
