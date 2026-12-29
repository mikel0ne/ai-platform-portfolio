package io.github.mikel0ne.l1copilot.resilience;

import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker.State;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FallbackCircuitBreakerTest {

    private static final class MutableClock extends Clock {

        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final MutableClock clock = new MutableClock();
    private final FallbackCircuitBreaker breaker = new FallbackCircuitBreaker("test", 3, Duration.ofMinutes(5), clock);
    private final AtomicInteger primaryCalls = new AtomicInteger();
    private final AtomicInteger fallbackCalls = new AtomicInteger();

    private Supplier<String> primary(boolean works) {
        return () -> {
            primaryCalls.incrementAndGet();
            if (!works) {
                throw new IllegalStateException("HTTP 429");
            }
            return "primary";
        };
    }

    private Supplier<String> fallback() {
        return () -> {
            fallbackCalls.incrementAndGet();
            return "fallback";
        };
    }

    private void failTimes(int times) {
        for (int i = 0; i < times; i++) {
            breaker.call(primary(false), fallback());
        }
    }

    @Test
    @DisplayName("A healthy primary answers and the circuit stays closed")
    void closedUsesThePrimary() {
        assertThat(breaker.call(primary(true), fallback())).isEqualTo("primary");
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(fallbackCalls).hasValue(0);
    }

    @Test
    @DisplayName("A failing primary is answered by the fallback in the same call, and the circuit opens at the threshold")
    void failuresFallBackAndOpen() {
        assertThat(breaker.call(primary(false), fallback())).isEqualTo("fallback");
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        failTimes(2);

        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(primaryCalls).hasValue(3);
        assertThat(fallbackCalls).hasValue(3);
    }

    @Test
    @DisplayName("A success in between resets the count of consecutive failures")
    void successResetsTheCount() {
        failTimes(2);
        breaker.call(primary(true), fallback());
        failTimes(2);

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    @Test
    @DisplayName("An open circuit sends every call to the fallback without touching the primary")
    void openSkipsThePrimary() {
        failTimes(3);
        primaryCalls.set(0);

        clock.advance(Duration.ofMinutes(4));
        assertThat(breaker.call(primary(true), fallback())).isEqualTo("fallback");
        assertThat(primaryCalls).hasValue(0);
    }

    @Test
    @DisplayName("After the open duration one probe goes to the primary; a success closes the circuit")
    void probeSuccessCloses() {
        failTimes(3);
        clock.advance(Duration.ofMinutes(5));

        assertThat(breaker.call(primary(true), fallback())).isEqualTo("primary");
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.call(primary(true), fallback())).isEqualTo("primary");
    }

    @Test
    @DisplayName("A failed probe reopens the circuit for another full open duration, still answering from the fallback")
    void probeFailureReopens() {
        failTimes(3);
        clock.advance(Duration.ofMinutes(5));

        assertThat(breaker.call(primary(false), fallback())).isEqualTo("fallback");
        assertThat(breaker.state()).isEqualTo(State.OPEN);

        primaryCalls.set(0);
        clock.advance(Duration.ofMinutes(4));
        breaker.call(primary(true), fallback());
        assertThat(primaryCalls).hasValue(0);

        clock.advance(Duration.ofMinutes(1));
        assertThat(breaker.call(primary(true), fallback())).isEqualTo("primary");
    }

    @Test
    @DisplayName("While a probe is in flight the other calls go to the fallback")
    void onlyOneProbe() throws Exception {
        failTimes(3);
        clock.advance(Duration.ofMinutes(5));
        CountDownLatch probing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> probe = executor.submit(() -> breaker.call(() -> {
                probing.countDown();
                await(release);
                return "primary";
            }, fallback()));
            assertThat(probing.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
            assertThat(breaker.call(primary(true), fallback())).isEqualTo("fallback");
            release.countDown();
            assertThat(probe.get(5, TimeUnit.SECONDS)).isEqualTo("primary");
            assertThat(breaker.state()).isEqualTo(State.CLOSED);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("When the fallback fails too the exception reaches the caller, with the primary failure attached")
    void bothFail() {
        assertThatThrownBy(() -> breaker.call(primary(false), () -> {
            throw new IllegalArgumentException("gemini down");
        })).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("gemini down")
                .satisfies(e -> assertThat(e.getSuppressed()).singleElement()
                        .satisfies(s -> assertThat(s).hasMessage("HTTP 429")));
    }

    @Test
    @DisplayName("Concurrent failures open the circuit and every call still gets an answer")
    void concurrentCalls() throws Exception {
        int calls = 200;
        ExecutorService executor = Executors.newFixedThreadPool(16);
        try {
            ArrayList<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < calls; i++) {
                futures.add(executor.submit(() -> breaker.call(primary(false), fallback())));
            }
            for (Future<String> future : futures) {
                assertThat(future.get(10, TimeUnit.SECONDS)).isEqualTo("fallback");
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(fallbackCalls).hasValue(calls);
        assertThat(primaryCalls.get()).isBetween(3, 16);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
