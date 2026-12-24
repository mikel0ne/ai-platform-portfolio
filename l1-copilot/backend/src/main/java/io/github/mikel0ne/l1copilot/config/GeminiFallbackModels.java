package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.googleai.GeminiThinkingConfig;
import dev.langchain4j.model.googleai.GeminiThinkingConfig.GeminiThinkingLevel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import io.github.mikel0ne.l1copilot.observability.LangfuseModelTracing;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Gemini models that back the Clef components up, one client per model and role so each call is traced under its own
 * role; neither role uses the router/Responder model, so the quota is split.
 */
public class GeminiFallbackModels {

    private final String apiKey;
    private final LangfuseModelTracing tracing;
    private final Map<List<String>, ChatModel> clients = new ConcurrentHashMap<>();

    public GeminiFallbackModels(String apiKey, LangfuseModelTracing tracing) {
        this.apiKey = apiKey;
        this.tracing = tracing;
    }

    public ChatModel get(String modelName, String role) {
        return clients.computeIfAbsent(List.of(modelName, role), key -> build(modelName, role));
    }

    // No retries of its own: the breaker already decides when to stop trusting a backend.
    private ChatModel build(String modelName, String role) {
        return GoogleAiGeminiChatModel.builder()
                .apiKey(apiKey)
                .modelName(modelName)
                .temperature(0.0)
                .timeout(Duration.ofSeconds(10))
                .maxRetries(0)
                .listeners(List.of(tracing.listener(role)))
                .thinkingConfig(GeminiThinkingConfig.builder().thinkingLevel(GeminiThinkingLevel.MINIMAL).build())
                .build();
    }
}
