package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.googleai.GeminiThinkingConfig;
import dev.langchain4j.model.googleai.GeminiThinkingConfig.GeminiThinkingLevel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Gemini models that back the Clef components up, one client per model name: the safety judge and the verifier share
 * it when they are configured with the same model, and neither uses the router/Responder model so the quota is split.
 */
public class GeminiFallbackModels {

    private final String apiKey;
    private final Map<String, ChatModel> byModel = new ConcurrentHashMap<>();

    public GeminiFallbackModels(String apiKey) {
        this.apiKey = apiKey;
    }

    public ChatModel get(String modelName) {
        return byModel.computeIfAbsent(modelName, this::build);
    }

    // No retries of its own: the breaker already decides when to stop trusting a backend.
    private ChatModel build(String modelName) {
        return GoogleAiGeminiChatModel.builder()
                .apiKey(apiKey)
                .modelName(modelName)
                .temperature(0.0)
                .timeout(Duration.ofSeconds(10))
                .maxRetries(0)
                .thinkingConfig(GeminiThinkingConfig.builder().thinkingLevel(GeminiThinkingLevel.MINIMAL).build())
                .build();
    }
}
