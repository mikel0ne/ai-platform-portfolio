package io.github.mikel0ne.l1copilot.service;

import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

public final class OrderCaches {

    public static final String RECENT = "orders.recent";
    public static final String SUMMARY = "orders.summary";
    public static final String SHIPMENT = "orders.shipment";
    public static final String RETURN_LABEL = "orders.return-label";

    // Every key carries the user, so one customer can never be served another's orders
    static final String ORDER_KEY = "{#userId, #orderId}";

    private OrderCaches() {
    }

    // For every method that writes an order; it must take orderId and userId
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @Caching(evict = {
            @CacheEvict(cacheNames = RECENT, key = "#userId"),
            @CacheEvict(cacheNames = SUMMARY, key = ORDER_KEY),
            @CacheEvict(cacheNames = SHIPMENT, key = ORDER_KEY),
            @CacheEvict(cacheNames = RETURN_LABEL, key = ORDER_KEY)
    })
    @interface Evict {
    }
}
