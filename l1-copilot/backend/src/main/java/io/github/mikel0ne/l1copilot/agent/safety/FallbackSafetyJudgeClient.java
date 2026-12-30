package io.github.mikel0ne.l1copilot.agent.safety;

import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.resilience.FallbackUsage;
import io.opentelemetry.context.Context;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Clef first; when it has no credentials, fails or takes too long, or while its circuit is open, the Gemini judge answers.
 * Each backend has its own timeout, so a slow Clef still leaves the fallback time to answer the same turn.
 */
public class FallbackSafetyJudgeClient implements SafetyJudgeClient {

    private final SafetyJudgeClient primary;
    private final SafetyJudgeClient fallback;
    private final FallbackCircuitBreaker breaker;
    private final Duration primaryTimeout;
    private final Duration fallbackTimeout;
    private final ExecutorService calls = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "safety-judge-call");
        thread.setDaemon(true);
        return thread;
    });

    public FallbackSafetyJudgeClient(SafetyJudgeClient primary, SafetyJudgeClient fallback, FallbackCircuitBreaker breaker,
                                     Duration primaryTimeout, Duration fallbackTimeout) {
        this.primary = primary;
        this.fallback = fallback;
        this.breaker = breaker;
        this.primaryTimeout = primaryTimeout;
        this.fallbackTimeout = fallbackTimeout;
    }

    @Override
    public boolean isConfigured() {
        return primary.isConfigured() || fallback.isConfigured();
    }

    @Override
    public Duration budget(Duration timeout) {
        return primary.isConfigured() ? primaryTimeout.plus(fallbackTimeout) : fallbackTimeout;
    }

    @Override
    public double manipulationProbability(String systemPrompt, String userTurn) {
        if (!primary.isConfigured()) {
            return askFallback(systemPrompt, userTurn);
        }
        return breaker.call(
                () -> within(primaryTimeout, () -> primary.manipulationProbability(systemPrompt, userTurn)),
                () -> askFallback(systemPrompt, userTurn));
    }

    private double askFallback(String systemPrompt, String userTurn) {
        FallbackUsage.record(FallbackUsage.JUDGE, FallbackUsage.GEMINI_FALLBACK);
        return within(fallbackTimeout, () -> fallback.manipulationProbability(systemPrompt, userTurn));
    }

    private double within(Duration timeout, Callable<Double> call) {
        Future<Double> pending = calls.submit(Context.current().wrap(call));
        try {
            return pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new SafetyJudgeException("No answer within " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new SafetyJudgeException("Interrupted while waiting for the judge");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new SafetyJudgeException(String.valueOf(e.getCause()));
        }
    }
}
