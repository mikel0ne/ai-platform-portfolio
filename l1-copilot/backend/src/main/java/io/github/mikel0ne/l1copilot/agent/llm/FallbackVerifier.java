package io.github.mikel0ne.l1copilot.agent.llm;

import io.github.mikel0ne.l1copilot.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.resilience.FallbackUsage;
import lombok.RequiredArgsConstructor;

/** Clef first; when it fails, or while its circuit is open, the Gemini verifier answers instead. */
@RequiredArgsConstructor
public class FallbackVerifier implements Verifier {

    private final Verifier primary;
    private final Verifier fallback;
    private final FallbackCircuitBreaker breaker;

    @Override
    public Decision verify(String message, String intent, String focus, Stage stage) {
        return breaker.call(
                () -> primary.verify(message, intent, focus, stage),
                () -> {
                    FallbackUsage.record(FallbackUsage.VERIFIER, FallbackUsage.GEMINI_FALLBACK);
                    return fallback.verify(message, intent, focus, stage);
                });
    }
}
