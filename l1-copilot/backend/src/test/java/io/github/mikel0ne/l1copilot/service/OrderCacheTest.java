package io.github.mikel0ne.l1copilot.service;

import com.github.benmanes.caffeine.cache.Ticker;
import io.github.mikel0ne.l1copilot.config.OrderCacheConfig;
import io.github.mikel0ne.l1copilot.config.OrderCacheProperties;
import io.github.mikel0ne.l1copilot.domain.OrderStatus;
import io.github.mikel0ne.l1copilot.domain.repository.OrderRepository;
import io.github.mikel0ne.l1copilot.dto.result.OrderSummary;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Not transactional: evictions happen on commit. Changing an order through the repository bypasses the cache.
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@Import({OrderService.class, OrderCacheConfig.class, OrderCacheTest.FakeClock.class})
@EnableConfigurationProperties(OrderCacheProperties.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderCacheTest {

    private static final AtomicLong NANOS = new AtomicLong();

    @TestConfiguration
    static class FakeClock {
        @Bean
        Ticker ticker() {
            return NANOS::get;
        }
    }

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @AfterEach
    void restore() {
        setStatus(123L, OrderStatus.IN_DELIVERY);
        setStatus(200L, OrderStatus.CREATED);
        setStatus(789L, OrderStatus.DELIVERED);
        cacheManager.getCacheNames().forEach(name -> cache(name).clear());
    }

    @Test
    @DisplayName("Reads are served from the cache until the TTL passes")
    void hitWithinTtlAndExpiry() {
        assertStatusEverywhere("IN_DELIVERY");
        setStatus(123L, OrderStatus.DELIVERED);

        advance(Duration.ofMinutes(4));
        assertStatusEverywhere("IN_DELIVERY");

        advance(Duration.ofMinutes(2));
        assertStatusEverywhere("DELIVERED");
    }

    @Test
    @DisplayName("Cancelling evicts every cached read of the order")
    void cancelEvicts() {
        orderService.trackShipment(200L, "u-002");
        orderService.findOrder(200L, "u-002");
        orderService.getRecentOrders("u-002");

        orderService.cancelOrder(200L, "u-002");

        assertThat(orderService.trackShipment(200L, "u-002").status()).isEqualTo("CANCELLED");
        assertThat(orderService.findOrder(200L, "u-002")).map(OrderSummary::status).contains("CANCELLED");
        assertThat(recentStatus("u-002", 200L)).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("Requesting a return evicts every cached read of the order, the missing label included")
    void returnEvicts() {
        assertThat(orderService.findReturnLabel(789L, "u-001")).isEmpty();
        orderService.findOrder(789L, "u-001");

        orderService.requestReturn(789L, "u-001");

        assertThat(orderService.findOrder(789L, "u-001")).map(OrderSummary::status).contains("RETURN_REQUESTED");
        assertThat(orderService.findReturnLabel(789L, "u-001")).isPresent();
    }

    @Test
    @DisplayName("The eviction waits for the commit of the writing transaction")
    void evictionAfterCommit() {
        orderService.getRecentOrders("u-002");

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            orderService.cancelOrder(200L, "u-002");
            assertThat(cache(OrderCaches.RECENT).get("u-002")).isNotNull();
        });

        assertThat(cache(OrderCaches.RECENT).get("u-002")).isNull();
    }

    @Test
    @DisplayName("SECURITY: a cached order is never served to another user")
    void isolatedPerUser() {
        orderService.getRecentOrders("u-002");
        orderService.findOrder(201L, "u-002");
        orderService.trackShipment(201L, "u-002");

        assertThat(orderService.getRecentOrders("u-001")).extracting(OrderSummary::id)
                .containsExactly(456L, 123L, 789L);
        assertThat(orderService.findOrder(201L, "u-001")).isEmpty();
        assertThatThrownBy(() -> orderService.trackShipment(201L, "u-001"))
                .isInstanceOf(OrderNotFoundException.class);
    }

    @Test
    @DisplayName("SECURITY: what authorizes a cancellation or a return reads the database, not the cache")
    void writeChecksSkipTheCache() {
        orderService.findOrder(200L, "u-002");
        orderService.findOrder(789L, "u-001");
        orderService.checkCancellable(200L, "u-002");
        orderService.checkReturnable(789L, "u-001");
        setStatus(200L, OrderStatus.SHIPPED);
        setStatus(789L, OrderStatus.CANCELLED);

        assertThat(orderService.checkCancellable(200L, "u-002").cancellable()).isFalse();
        assertThat(orderService.cancelOrder(200L, "u-002").cancelled()).isFalse();
        assertThat(orderService.checkReturnable(789L, "u-001").returnable()).isFalse();
        assertThat(orderService.requestReturn(789L, "u-001").returned()).isFalse();
    }

    private void assertStatusEverywhere(String status) {
        assertThat(orderService.trackShipment(123L, "u-001").status()).isEqualTo(status);
        assertThat(orderService.findOrder(123L, "u-001")).map(OrderSummary::status).contains(status);
        assertThat(recentStatus("u-001", 123L)).isEqualTo(status);
    }

    private String recentStatus(String userId, Long orderId) {
        List<OrderSummary> orders = orderService.getRecentOrders(userId);
        return orders.stream().filter(o -> o.id().equals(orderId)).findFirst().orElseThrow().status();
    }

    private void setStatus(Long orderId, OrderStatus status) {
        var order = orderRepository.findById(orderId).orElseThrow();
        order.setStatus(status);
        orderRepository.save(order);
    }

    private Cache cache(String name) {
        return cacheManager.getCache(name);
    }

    private static void advance(Duration duration) {
        NANOS.addAndGet(duration.toNanos());
    }
}
