package com.aptos.inventory;

import java.util.TimeZone;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class InventoryApplication {

    public static void main(String[] args) {
        // Every time check runs on Postgres now(); the JVM zone only reaches the JDBC driver,
        // which sends it at connect. Windows reports legacy ids ("Asia/Calcutta") that the
        // postgres:16 image rejects, so pin UTC and stay independent of the host.
        // Tests get the same via surefire's argLine (pom.xml), since they don't call main().
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(InventoryApplication.class, args);
    }
}
