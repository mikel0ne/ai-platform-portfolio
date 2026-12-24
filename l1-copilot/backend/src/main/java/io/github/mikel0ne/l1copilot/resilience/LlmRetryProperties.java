package io.github.mikel0ne.l1copilot.resilience;

import io.github.mikel0ne.platform.commons.resilience.RetryPolicy;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties(prefix = "copilot.llm-retry")
public record LlmRetryProperties(@DefaultValue("true") boolean enabled,
                                 @DefaultValue("4") int maxAttempts,
                                 @DefaultValue("2s") Duration transientDelay,
                                 @DefaultValue("20s") Duration maxTransientDelay,
                                 @DefaultValue("70s") Duration rateLimitMaxWait) {

    public RetryPolicy policy() {
        return new RetryPolicy(maxAttempts, transientDelay, maxTransientDelay, rateLimitMaxWait);
    }
}
