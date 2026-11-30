package io.github.mikel0ne.l1copilot.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

// Every turn spends several LLM calls, so the cap is per authenticated user and counts failed turns too.
// In-memory: a restart or a second replica resets it, which is fine for a single-instance demo.
@Component
public class UserRateLimiter {

    private final RateLimitProperties properties;
    private final Clock clock;
    private final ConcurrentHashMap<String, Deque<Instant>> turnsByUser = new ConcurrentHashMap<>();

    @Autowired
    public UserRateLimiter(RateLimitProperties properties) {
        this(properties, Clock.systemUTC());
    }

    UserRateLimiter(RateLimitProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public void acquire(String userId) {
        if (!properties.enabled()) {
            return;
        }
        Instant now = clock.instant();
        Deque<Instant> turns = turnsByUser.computeIfAbsent(userId, id -> new ArrayDeque<>());
        synchronized (turns) {
            while (!turns.isEmpty() && !turns.peekFirst().isAfter(now.minus(RateLimitProperties.DAY))) {
                turns.pollFirst();
            }
            Duration perMinute = waitFor(turns, now, RateLimitProperties.MINUTE, properties.maxPerMinute());
            Duration perDay = waitFor(turns, now, RateLimitProperties.DAY, properties.maxPerDay());
            Duration wait = perMinute.compareTo(perDay) >= 0 ? perMinute : perDay;
            if (!wait.isZero()) {
                throw new RateLimitExceededException(wait);
            }
            turns.addLast(now);
        }
    }

    // Time until the oldest turn inside the window leaves it, or zero when the window still has room.
    private static Duration waitFor(Deque<Instant> turns, Instant now, Duration window, int max) {
        Instant from = now.minus(window);
        Instant[] inside = turns.stream().filter(t -> t.isAfter(from)).toArray(Instant[]::new);
        if (inside.length < max) {
            return Duration.ZERO;
        }
        Instant freesUp = inside[inside.length - max].plus(window);
        return Duration.between(now, freesUp);
    }
}
