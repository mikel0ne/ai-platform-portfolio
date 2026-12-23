package io.github.mikel0ne.l1copilot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties(prefix = "copilot.order-cache")
public record OrderCacheProperties(@DefaultValue("5m") Duration ttl) {
}
