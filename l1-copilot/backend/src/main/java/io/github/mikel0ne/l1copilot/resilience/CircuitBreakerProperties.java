package io.github.mikel0ne.l1copilot.resilience;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties(prefix = "copilot.resilience.circuit-breaker")
public record CircuitBreakerProperties(@DefaultValue("3") int failureThreshold,
                                       @DefaultValue("5m") Duration openDuration) {

    public CircuitBreakerProperties {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("copilot.resilience.circuit-breaker.failure-threshold must be at least 1");
        }
        if (openDuration.isNegative() || openDuration.isZero()) {
            throw new IllegalArgumentException("copilot.resilience.circuit-breaker.open-duration must be positive");
        }
    }
}
