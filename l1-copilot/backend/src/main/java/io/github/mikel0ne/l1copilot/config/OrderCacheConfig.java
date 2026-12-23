package io.github.mikel0ne.l1copilot.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheManagerProxy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableCaching
public class OrderCacheConfig {

    private static final int MAX_ENTRIES_PER_CACHE = 1_000;

    @Bean
    public CacheManager orderCacheManager(OrderCacheProperties properties, ObjectProvider<Ticker> ticker) {
        CaffeineCacheManager caffeine = new CaffeineCacheManager();
        caffeine.setCaffeine(Caffeine.newBuilder()
                .expireAfterWrite(properties.ttl())
                .maximumSize(MAX_ENTRIES_PER_CACHE)
                .ticker(ticker.getIfAvailable(Ticker::systemTicker)));
        // Evictions wait for the commit: before it, a reader would cache the old state again
        return new TransactionAwareCacheManagerProxy(caffeine);
    }
}
