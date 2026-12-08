package com.aptos.inventory.allocation;

/** One cart line: how many units of a SKU the customer wants. */
public record OrderLine(String sku, int qty) {}
