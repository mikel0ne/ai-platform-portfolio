package io.github.mikel0ne.platform.commons.resilience;

import java.time.Duration;

// maxAttempts counts the first call. Rate-limit waits only happen for per-minute quotas, never for daily ones.
public record RetryPolicy(int maxAttempts, Duration transientDelay, Duration maxTransientDelay,
                          Duration rateLimitMaxWait) {
}
