package io.github.mikel0ne.l1copilot.resilience;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Which components of one turn were answered by their fallback; it travels with the OpenTelemetry context of the turn. */
public final class FallbackUsage {

    public static final String JUDGE = "judgeBackend";
    public static final String VERIFIER = "verifierBackend";
    public static final String ROUTER = "routerBackend";
    public static final String RESPONDER = "responderBackend";
    public static final String TICKET = "ticketBackend";
    public static final String GEMINI_FALLBACK = "gemini-fallback";
    public static final String CLEF_FALLBACK = "clef-fallback";

    private static final ContextKey<FallbackUsage> KEY = ContextKey.named("fallback-usage");

    private final Map<String, String> backends = new ConcurrentHashMap<>();

    public static FallbackUsage newTurn() {
        return new FallbackUsage();
    }

    public Context attachTo(Context context) {
        return context.with(KEY, this);
    }

    /** Does nothing outside a turn. */
    public static void record(String component, String backend) {
        FallbackUsage usage = Context.current().get(KEY);
        if (usage != null) {
            usage.backends.put(component, backend);
        }
    }

    public Map<String, String> backends() {
        return Map.copyOf(backends);
    }
}
