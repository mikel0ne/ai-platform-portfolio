package io.github.mikel0ne.l1copilot.observability;

import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransport;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/** One Langfuse generation per real decision model call: retries and calls whose answer is discarded later show up too. */
@RequiredArgsConstructor
public class LangfuseDecisionTransport implements DecisionTransport {

    static final String CLEF_SPAN_NAME = "clef.decide";
    static final String GEMINI_SPAN_NAME = "gemini.decide";

    private static final JsonMapper JSON = new JsonMapper();

    private final DecisionTransport delegate;
    private final Tracer tracer;
    private final String role;
    private final boolean captureContent;

    @Override
    public boolean isConfigured() {
        return delegate.isConfigured();
    }

    @Override
    public JsonNode decide(String model, String state, Map<String, Object> questions) {
        Span span = tracer.spanBuilder(model.startsWith("gemini-") ? GEMINI_SPAN_NAME : CLEF_SPAN_NAME)
                .setAttribute(LangfuseAttributes.OBSERVATION_TYPE, LangfuseAttributes.TYPE_GENERATION)
                .setAttribute(LangfuseAttributes.MODEL_NAME, model)
                .setAttribute(LangfuseAttributes.OBSERVATION_METADATA_PREFIX + "role", role)
                .startSpan();
        try {
            if (captureContent) {
                span.setAttribute(LangfuseAttributes.OBSERVATION_INPUT, input(state, questions));
            }
            JsonNode result = delegate.decide(model, state, questions);
            // Labels and probabilities only, nothing the customer wrote: kept even when content is not captured.
            span.setAttribute(LangfuseAttributes.OBSERVATION_OUTPUT, result.path("answers").toString());
            usage(span, result.path("usage"));
            return result;
        } catch (RuntimeException e) {
            span.setAttribute(LangfuseAttributes.OBSERVATION_LEVEL, LangfuseAttributes.LEVEL_ERROR);
            span.setAttribute(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE, String.valueOf(e.getMessage()));
            span.setStatus(StatusCode.ERROR, String.valueOf(e.getMessage()));
            span.recordException(e);
            throw e;
        } finally {
            span.end();
        }
    }

    private static String input(String state, Map<String, Object> questions) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("questions", questions);
        input.put("state", state);
        return JSON.writeValueAsString(input);
    }

    private static void usage(Span span, JsonNode usage) {
        if (!usage.path("input_tokens").isNumber()) {
            return;
        }
        long input = usage.path("input_tokens").asLong();
        long output = usage.path("output_tokens").asLong(0);
        span.setAttribute(LangfuseAttributes.USAGE_DETAILS,
                "{\"input\":%d,\"output\":%d,\"total\":%d}".formatted(input, output, input + output));
    }
}
