package com.aptos.inventory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Turns on the background workers (expiry sweeper, saga recovery). Tests set
 * workers.enabled=false and call the workers' run-once methods themselves.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "workers.enabled", havingValue = "true", matchIfMissing = true)
public class WorkersConfig {}
