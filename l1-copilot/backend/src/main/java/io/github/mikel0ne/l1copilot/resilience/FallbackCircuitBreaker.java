package io.github.mikel0ne.l1copilot.resilience;

import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Runs a call on a primary backend and answers from a fallback when the primary fails. After {@code failureThreshold}
 * consecutive failures the circuit opens and every call goes straight to the fallback until {@code openDuration} has passed;
 * then a single probe call tries the primary again: success closes the circuit, failure reopens it.
 */
@Slf4j
public class FallbackCircuitBreaker {

    public enum State {
        CLOSED, OPEN, HALF_OPEN
    }

    private enum Route {
        PRIMARY, PROBE, FALLBACK
    }

    private final String name;
    private final int failureThreshold;
    private final Duration openDuration;
    private final Clock clock;

    private State state = State.CLOSED;
    private int consecutiveFailures;
    private Instant openedAt;

    public FallbackCircuitBreaker(String name, CircuitBreakerProperties properties) {
        this(name, properties.failureThreshold(), properties.openDuration(), Clock.systemUTC());
    }

    public FallbackCircuitBreaker(String name, int failureThreshold, Duration openDuration, Clock clock) {
        this.name = name;
        this.failureThreshold = failureThreshold;
        this.openDuration = openDuration;
        this.clock = clock;
    }

    /** Any exception of the primary counts as a failure and is answered by the fallback in the same call. */
    public <T> T call(Supplier<T> primary, Supplier<T> fallback) {
        return call(primary, fallback, failure -> true);
    }

    /** A failure that does not count is rethrown as is: the primary is reachable, so the fallback would not help. */
    public <T> T call(Supplier<T> primary, Supplier<T> fallback, Predicate<RuntimeException> counts) {
        Route route = route();
        if (route == Route.FALLBACK) {
            return fallback.get();
        }
        try {
            T result = primary.get();
            succeeded();
            return result;
        } catch (RuntimeException failure) {
            if (!counts.test(failure)) {
                succeeded();
                throw failure;
            }
            failed(route == Route.PROBE, failure);
            if (Thread.currentThread().isInterrupted()) {
                throw failure;
            }
            try {
                return fallback.get();
            } catch (RuntimeException fallbackFailure) {
                fallbackFailure.addSuppressed(failure);
                throw fallbackFailure;
            }
        }
    }

    public synchronized State state() {
        return state;
    }

    private synchronized Route route() {
        if (state == State.CLOSED) {
            return Route.PRIMARY;
        }
        if (state == State.OPEN && !clock.instant().isBefore(openedAt.plus(openDuration))) {
            state = State.HALF_OPEN;
            log.info("Circuit {} half-open: probing the primary", name);
            return Route.PROBE;
        }
        return Route.FALLBACK;
    }

    private synchronized void succeeded() {
        consecutiveFailures = 0;
        if (state != State.CLOSED) {
            state = State.CLOSED;
            log.warn("Circuit {} closed: the primary answers again", name);
        }
    }

    private synchronized void failed(boolean probe, RuntimeException failure) {
        if (probe) {
            open("the probe failed", failure);
            return;
        }
        if (state != State.CLOSED) {
            return;
        }
        consecutiveFailures++;
        if (consecutiveFailures >= failureThreshold) {
            open(consecutiveFailures + " consecutive failures", failure);
        } else {
            log.warn("Circuit {} closed, primary failed ({} of {}): {}", name, consecutiveFailures, failureThreshold,
                    describe(failure));
        }
    }

    private void open(String why, RuntimeException failure) {
        state = State.OPEN;
        openedAt = clock.instant();
        log.warn("Circuit {} OPEN for {} s ({}): {}", name, openDuration.toSeconds(), why, describe(failure));
    }

    private static String describe(RuntimeException failure) {
        return failure.getClass().getSimpleName() + ": " + failure.getMessage();
    }
}
