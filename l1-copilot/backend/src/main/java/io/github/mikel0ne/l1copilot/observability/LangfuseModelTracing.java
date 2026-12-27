package io.github.mikel0ne.l1copilot.observability;

import dev.langchain4j.model.chat.listener.ChatModelListener;
import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransport;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseChatModelListener;
import io.opentelemetry.api.trace.Tracer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** The model calls of the judge and the verifier, one role each; with Langfuse off the tracer is a no-op. */
@Component
@RequiredArgsConstructor
public class LangfuseModelTracing {

    public static final String JUDGE = "safety-judge";
    public static final String VERIFIER = "verifier";

    private final Tracer tracer;
    private final LangfuseProperties properties;

    public DecisionTransport traced(DecisionTransport transport, String role) {
        return new LangfuseDecisionTransport(transport, tracer, role, properties.isCaptureContent());
    }

    public ChatModelListener listener(String role) {
        return new LangfuseChatModelListener(tracer, role, properties.isCaptureContent());
    }
}
