package com.aptos.inventory;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.aptos.inventory.allocation.Allocator;
import com.aptos.inventory.allocation.OptimalAllocator;

/** The allocation package is plain Java; this is the only place Spring learns about it. */
@Configuration
public class AllocationConfig {

    @Bean
    Allocator allocator() {
        return new OptimalAllocator();
    }
}
