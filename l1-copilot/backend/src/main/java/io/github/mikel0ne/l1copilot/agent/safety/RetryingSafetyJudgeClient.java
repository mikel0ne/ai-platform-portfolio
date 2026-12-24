package io.github.mikel0ne.l1copilot.agent.safety;

import lombok.extern.slf4j.Slf4j;

import java.time.Duration;

/** Asks the whole judge chain again, with exponential waits, before giving the message up as unjudged. */
@Slf4j
public class RetryingSafetyJudgeClient implements SafetyJudgeClient {

    private final SafetyJudgeClient delegate;
    private final int maxAttempts;
    private final Duration delay;
    private final Duration maxDelay;

    public RetryingSafetyJudgeClient(SafetyJudgeClient delegate, int maxAttempts, Duration delay, Duration maxDelay) {
        this.delegate = delegate;
        this.maxAttempts = maxAttempts;
        this.delay = delay;
        this.maxDelay = maxDelay;
    }

    @Override
    public double manipulationProbability(String systemPrompt, String userTurn) {
        int attempt = 1;
        while (true) {
            try {
                return delegate.manipulationProbability(systemPrompt, userTurn);
            } catch (RuntimeException failure) {
                if (attempt >= maxAttempts || Thread.currentThread().isInterrupted()) {
                    throw failure;
                }
                log.warn("Safety judge failed ({}); retry {} of {}", failure.getMessage(), attempt, maxAttempts - 1);
                pause(waitAfter(attempt));
                attempt++;
            }
        }
    }

    @Override
    public Duration budget(Duration timeout) {
        Duration total = delegate.budget(timeout).multipliedBy(maxAttempts);
        for (int attempt = 1; attempt < maxAttempts; attempt++) {
            total = total.plus(waitAfter(attempt));
        }
        return total;
    }

    @Override
    public boolean isConfigured() {
        return delegate.isConfigured();
    }

    private Duration waitAfter(int attempt) {
        Duration exponential = delay.multipliedBy(1L << Math.min(attempt - 1, 10));
        return exponential.compareTo(maxDelay) <= 0 ? exponential : maxDelay;
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SafetyJudgeException("Interrupted while waiting to retry the judge");
        }
    }
}
