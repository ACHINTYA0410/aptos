package com.aptos.inventory.api;

import com.fasterxml.jackson.annotation.JsonInclude;

/** The one error shape every endpoint returns. Fields that don't apply are omitted. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiError(String error, String sku, String orderId, String message) {

    public static ApiError of(String error) {
        return new ApiError(error, null, null, null);
    }

    public static ApiError outOfStock(String sku) {
        return new ApiError("OUT_OF_STOCK", sku, null, null);
    }

    public static ApiError forOrder(String error, String orderId) {
        return new ApiError(error, null, orderId, null);
    }

    public static ApiError withMessage(String error, String message) {
        return new ApiError(error, null, null, message);
    }
}
