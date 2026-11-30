package io.github.mikel0ne.l1copilot.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserRateLimiterTest {

    private MutableClock clock;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T10:00:00Z"));
    }

    @Test
    @DisplayName("Turns over the per-minute cap are rejected with the time until one frees up")
    void rejectsOverMinuteCap() {
        UserRateLimiter limiter = limiter(true, 3, 100);
        for (int i = 0; i < 3; i++) {
            limiter.acquire("u-001");
            clock.advance(Duration.ofSeconds(10));
        }

        assertThatThrownBy(() -> limiter.acquire("u-001"))
                .isInstanceOfSatisfying(RateLimitExceededException.class,
                        e -> assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(30)));
    }

    @Test
    @DisplayName("The window slides: once the oldest turn leaves the minute, a new one is accepted")
    void windowSlides() {
        UserRateLimiter limiter = limiter(true, 2, 100);
        limiter.acquire("u-001");
        clock.advance(Duration.ofSeconds(20));
        limiter.acquire("u-001");

        clock.advance(Duration.ofSeconds(41));

        assertThatCode(() -> limiter.acquire("u-001")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("The daily cap holds even when the per-minute cap is never reached")
    void rejectsOverDailyCap() {
        UserRateLimiter limiter = limiter(true, 10, 3);
        for (int i = 0; i < 3; i++) {
            limiter.acquire("u-001");
            clock.advance(Duration.ofMinutes(5));
        }

        assertThatThrownBy(() -> limiter.acquire("u-001"))
                .isInstanceOfSatisfying(RateLimitExceededException.class,
                        e -> assertThat(e.retryAfter()).isEqualTo(Duration.ofDays(1).minusMinutes(15)));

        clock.advance(Duration.ofDays(1));
        assertThatCode(() -> limiter.acquire("u-001")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Each user has their own budget")
    void usersAreIndependent() {
        UserRateLimiter limiter = limiter(true, 1, 100);
        limiter.acquire("u-001");

        assertThatCode(() -> limiter.acquire("u-002")).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.acquire("u-001")).isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    @DisplayName("Rejected turns do not consume budget")
    void rejectedTurnsAreNotCounted() {
        UserRateLimiter limiter = limiter(true, 1, 100);
        limiter.acquire("u-001");
        clock.advance(Duration.ofSeconds(30));
        assertThatThrownBy(() -> limiter.acquire("u-001")).isInstanceOf(RateLimitExceededException.class);

        clock.advance(Duration.ofSeconds(31));

        assertThatCode(() -> limiter.acquire("u-001")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Disabled, it never rejects")
    void disabledNeverRejects() {
        UserRateLimiter limiter = limiter(false, 1, 1);

        assertThatCode(() -> {
            for (int i = 0; i < 20; i++) {
                limiter.acquire("u-001");
            }
        }).doesNotThrowAnyException();
    }

    private UserRateLimiter limiter(boolean enabled, int perMinute, int perDay) {
        return new UserRateLimiter(new RateLimitProperties(enabled, perMinute, perDay), clock);
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
