package io.github.mikel0ne.l1copilot.resilience;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * Answers from a second model when the first one is out of quota or unreachable. Each model keeps its own listeners and
 * default parameters, so a trace shows the model that really answered.
 */
@RequiredArgsConstructor
public class FallbackChatModel implements ChatModel {

    private final ChatModel primary;
    private final ChatModel fallback;
    private final FallbackCircuitBreaker breaker;
    private final String usageKey;

    @Override
    public ChatResponse chat(ChatRequest request) {
        return breaker.call(
                () -> primary.chat(request),
                () -> {
                    FallbackUsage.record(usageKey, FallbackUsage.GEMINI_FALLBACK);
                    return fallback.chat(request);
                },
                FallbackChatModel::unavailable);
    }

    // Quota (daily too), server errors, timeouts and I/O. A rejected request or a wrong key or model name is not.
    static boolean unavailable(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof RateLimitException || t instanceof InternalServerException
                    || t instanceof TimeoutException || t instanceof IOException) {
                return true;
            }
            if (t instanceof HttpException http && (http.statusCode() == 429 || http.statusCode() >= 500)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return primary.defaultRequestParameters();
    }

    @Override
    public List<ChatModelListener> listeners() {
        return primary.listeners();
    }

    @Override
    public ModelProvider provider() {
        return primary.provider();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return primary.supportedCapabilities();
    }
}
