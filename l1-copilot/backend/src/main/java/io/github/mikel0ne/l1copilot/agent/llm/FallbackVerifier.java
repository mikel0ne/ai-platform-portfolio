package io.github.mikel0ne.l1copilot.agent.llm;

import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.resilience.FallbackUsage;
import lombok.RequiredArgsConstructor;

/** The primary first; when it fails, or while its circuit is open, the other verifier answers instead. */
@RequiredArgsConstructor
public class FallbackVerifier implements Verifier {

    private final Verifier primary;
    private final Verifier fallback;
    private final FallbackCircuitBreaker breaker;
    private final String usage;

    public FallbackVerifier(Verifier primary, Verifier fallback, FallbackCircuitBreaker breaker) {
        this(primary, fallback, breaker, FallbackUsage.GEMINI_FALLBACK);
    }

    @Override
    public Decision verify(String message, String intent, String focus, Stage stage) {
        return breaker.call(
                () -> primary.verify(message, intent, focus, stage),
                () -> {
                    FallbackUsage.record(FallbackUsage.VERIFIER, usage);
                    return fallback.verify(message, intent, focus, stage);
                });
    }
}
