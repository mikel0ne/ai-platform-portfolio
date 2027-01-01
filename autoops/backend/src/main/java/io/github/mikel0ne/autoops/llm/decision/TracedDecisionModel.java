package io.github.mikel0ne.autoops.llm.decision;

import io.github.mikel0ne.autoops.config.HttpClientProperties;
import io.github.mikel0ne.autoops.config.LlmProperties;
import io.github.mikel0ne.autoops.config.RestClients;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.opentelemetry.api.trace.Span;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.Map;

/** One Langfuse generation per call, named after the step that asks. */
@RequiredArgsConstructor
public class TracedDecisionModel implements DecisionModel {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    private final GeminiDecisionClient client;
    private final String model;
    private final LangfuseTracing tracing;

    public static DecisionModel of(LlmProperties llm, String model, Duration timeout, LangfuseTracing tracing) {
        if (!StringUtils.hasText(llm.apiKey()) || !StringUtils.hasText(model)) {
            return NONE;
        }
        return new TracedDecisionModel(new GeminiDecisionClient(llm.apiKey(), model,
                RestClients.builder(new HttpClientProperties(CONNECT_TIMEOUT, timeout))), model, tracing);
    }

    @Override
    public GeminiDecisionClient.Decisions decide(String step, String input, Map<String, Object> questions) {
        Span span = tracing.child(step, LangfuseAttributes.TYPE_GENERATION);
        span.setAttribute(LangfuseAttributes.MODEL_NAME, model);
        tracing.input(span, input);
        try {
            GeminiDecisionClient.Decisions decisions = client.decide(input, questions);
            tracing.output(span, String.valueOf(decisions.answers()));
            return decisions;
        } catch (RuntimeException e) {
            tracing.fail(span, e);
            throw e;
        } finally {
            span.end();
        }
    }
}
