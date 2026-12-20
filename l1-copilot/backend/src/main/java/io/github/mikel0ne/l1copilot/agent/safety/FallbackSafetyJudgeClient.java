package io.github.mikel0ne.l1copilot.agent.safety;

import io.github.mikel0ne.l1copilot.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.resilience.FallbackUsage;

/** Clef first; when it fails, or while its circuit is open, the Gemini judge answers instead. */
public class FallbackSafetyJudgeClient implements SafetyJudgeClient {

    private final SafetyJudgeClient primary;
    private final SafetyJudgeClient fallback;
    private final FallbackCircuitBreaker breaker;

    public FallbackSafetyJudgeClient(SafetyJudgeClient primary, SafetyJudgeClient fallback, FallbackCircuitBreaker breaker) {
        this.primary = primary;
        this.fallback = fallback;
        this.breaker = breaker;
    }

    @Override
    public boolean isConfigured() {
        return primary.isConfigured();
    }

    @Override
    public double manipulationProbability(String systemPrompt, String userTurn) {
        return breaker.call(
                () -> primary.manipulationProbability(systemPrompt, userTurn),
                () -> {
                    FallbackUsage.record(FallbackUsage.JUDGE, FallbackUsage.GEMINI_FALLBACK);
                    return fallback.manipulationProbability(systemPrompt, userTurn);
                });
    }
}
