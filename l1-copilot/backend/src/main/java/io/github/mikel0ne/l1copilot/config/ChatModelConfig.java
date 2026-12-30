package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.googleai.GeminiThinkingConfig;
import dev.langchain4j.model.googleai.GeminiThinkingConfig.GeminiThinkingLevel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import io.github.mikel0ne.l1copilot.config.qualifier.ChattyModel;
import io.github.mikel0ne.l1copilot.config.qualifier.Deterministic;
import io.github.mikel0ne.l1copilot.config.qualifier.ResponseModel;
import io.github.mikel0ne.l1copilot.config.qualifier.TicketModel;
import io.github.mikel0ne.l1copilot.observability.LangfuseProperties;
import io.github.mikel0ne.l1copilot.resilience.CircuitBreakerProperties;
import io.github.mikel0ne.platform.commons.resilience.FallbackChatModel;
import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.l1copilot.resilience.FallbackUsage;
import io.github.mikel0ne.l1copilot.resilience.LlmFallbackProperties;
import io.github.mikel0ne.l1copilot.resilience.LlmRetryProperties;
import io.github.mikel0ne.platform.commons.resilience.LlmFailureClassifier;
import io.github.mikel0ne.platform.commons.resilience.RetryingChatModel;
import io.github.mikel0ne.platform.commons.cache.CachingChatModel;
import io.github.mikel0ne.platform.commons.cache.FileCacheManager;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseCacheHitTracer;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseChatModelListener;
import io.opentelemetry.api.trace.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Locale;

@Configuration
@Slf4j
public class ChatModelConfig {

    private static final String GOOGLE_OPENAI_BASE_URL =
            "https://generativelanguage.googleapis.com/v1beta/openai/";

    private final Tracer langfuseTracer;
    private final LangfuseProperties langfuseProperties;
    private final LlmRetryProperties retryProperties;
    private final LlmFailureClassifier failureClassifier;
    private final LlmFallbackProperties fallbackProperties;
    private final CircuitBreakerProperties breakerProperties;
    // One circuit for every role: the quota it protects is per model, not per role.
    private final FallbackCircuitBreaker breaker;

    public ChatModelConfig(Tracer langfuseTracer, LangfuseProperties langfuseProperties,
                           LlmRetryProperties retryProperties, LlmFailureClassifier failureClassifier,
                           LlmFallbackProperties fallbackProperties, CircuitBreakerProperties breakerProperties) {
        this.langfuseTracer = langfuseTracer;
        this.langfuseProperties = langfuseProperties;
        this.retryProperties = retryProperties;
        this.failureClassifier = failureClassifier;
        this.fallbackProperties = fallbackProperties;
        this.breakerProperties = breakerProperties;
        this.breaker = new FallbackCircuitBreaker("llm", breakerProperties.failureThreshold(), breakerProperties.openDuration());
    }

    @Bean
    @Primary
    @Deterministic
    public ChatModel chatModel(LangChain4jProperties properties, CacheProperties cacheProperties, FileCacheManager cache) {
        return buildModel("deterministic", FallbackUsage.ROUTER, properties.temperatures().deterministic(),
                properties.thinkingLevels().deterministic(), properties, cacheProperties, cache);
    }

    @Bean
    @TicketModel
    public ChatModel ticketChatModel(LangChain4jProperties properties, CacheProperties cacheProperties, FileCacheManager cache) {
        return buildModel("ticket", FallbackUsage.TICKET, properties.temperatures().ticket(),
                properties.thinkingLevels().ticket(), properties, cacheProperties, cache);
    }

    @Bean
    @ResponseModel
    public ChatModel responseChatModel(LangChain4jProperties properties, CacheProperties cacheProperties, FileCacheManager cache) {
        return buildModel("response", FallbackUsage.RESPONDER, properties.temperatures().response(),
                properties.thinkingLevels().response(), properties, cacheProperties, cache);
    }

    @Bean
    @ChattyModel
    public ChatModel chatChatModel(LangChain4jProperties properties, CacheProperties cacheProperties, FileCacheManager cache) {
        return buildModel("chat", FallbackUsage.RESPONDER, properties.temperatures().chat(),
                properties.thinkingLevels().chat(), properties, cacheProperties, cache);
    }

    private ChatModel buildModel(String role, String usageKey, double temperature, String thinkingLevel,
                                 LangChain4jProperties properties,
                                 CacheProperties cacheProperties, FileCacheManager cache) {
        if (!StringUtils.hasText(properties.apiKey())) {
            log.warn("GEMINI_API_KEY is not set: model calls will fail. "
                    + "Get one at https://aistudio.google.com/app/apikey");
        }

        String modelName = properties.modelName();
        ChatModel delegate;
        if (fallbackProperties.appliesTo(modelName)) {
            log.info("LLM fallback [{}]: {} answers when {} is out of quota or unavailable "
                    + "(circuit opens after {} failures for {} s)", role, fallbackProperties.model(), modelName,
                    breakerProperties.failureThreshold(), breakerProperties.openDuration().toSeconds());
            // The fallback stands in for the primary's retries: only the fallback keeps the retry policy.
            delegate = new FallbackChatModel(
                    providerModel(role, modelName, temperature, thinkingLevel, properties, 0),
                    withRetries(role, providerModel(role, fallbackProperties.model(), temperature, thinkingLevel,
                            properties, clientRetries(properties))),
                    breaker,
                    () -> FallbackUsage.record(usageKey, FallbackUsage.GEMINI_FALLBACK));
        } else {
            delegate = withRetries(role,
                    providerModel(role, modelName, temperature, thinkingLevel, properties, clientRetries(properties)));
        }

        if (cacheProperties.isCacheEnabled()) {
            log.info("LLM cache ENABLED for [{}] (ttl={}s, file={})",
                    role, cacheProperties.ttlSeconds(), cacheProperties.file().enabled());
            return new CachingChatModel(delegate, cache,
                    new LangfuseCacheHitTracer(langfuseTracer, role, langfuseProperties.isCaptureContent()));
        } else {
            log.info("LLM cache DISABLED for [{}] (cache.enabled=false): every request goes to the model", role);
            return delegate;
        }
    }

    // The client's own retries would multiply those of RetryingChatModel and burn the free-tier quota.
    int clientRetries(LangChain4jProperties properties) {
        return retryProperties.enabled() ? 0 : properties.maxRetries();
    }

    private ChatModel withRetries(String role, ChatModel model) {
        return retryProperties.enabled()
                ? new RetryingChatModel(model, failureClassifier, retryProperties.policy(), role)
                : model;
    }

    private ChatModel providerModel(String role, String modelName, double temperature, String thinkingLevel,
                                    LangChain4jProperties properties, int maxRetries) {
        if (modelName.startsWith("gemma")) {
            return openAiModel(role, modelName, temperature, properties, maxRetries,
                    GOOGLE_OPENAI_BASE_URL, properties.apiKey());
        }
        if (!properties.servedByGoogle(modelName)) {
            LangChain4jProperties.OpenAiCompatible endpoint = properties.openaiCompatible();
            Assert.hasText(endpoint.baseUrl(), () -> "Model " + modelName
                    + " is not served by Google: set langchain4j.gemini.openai-compatible.base-url and api-key");
            return openAiModel(role, modelName, temperature, properties, maxRetries,
                    endpoint.baseUrl(), endpoint.apiKey());
        }

        GeminiThinkingLevel level = parseThinkingLevel(thinkingLevel);
        log.info("Initialising Google AI Studio Gemini [{}] "
                + "(model: {}, temperature: {}, thinking: {}, timeout: {}s, retries: {})",
                role, modelName, temperature,
                level != null ? level : "NONE",
                properties.timeout().toSeconds(), maxRetries);
        var builder = GeminiClient.builder(properties.apiKey(), modelName)
                .temperature(temperature)
                .timeout(properties.timeout())
                .maxRetries(maxRetries)
                .listeners(List.of(langfuseListener(role)));
        if (level != null) {
            builder.thinkingConfig(GeminiThinkingConfig.builder().thinkingLevel(level).build());
        }
        return builder.build();
    }

    private ChatModel openAiModel(String role, String modelName, double temperature, LangChain4jProperties properties,
                                  int maxRetries, String baseUrl, String apiKey) {
        log.info("Initialising [{}] via the OpenAI-compatible endpoint {} (model: {}, temperature: {}, timeout: {}s, "
                + "retries: {})", role, baseUrl, modelName, temperature, properties.timeout().toSeconds(), maxRetries);
        return OpenAiChatModel.builder()
                .apiKey(apiKey)
                .baseUrl(baseUrl)
                .modelName(modelName)
                .temperature(temperature)
                .timeout(properties.timeout())
                .maxRetries(maxRetries)
                .listeners(List.of(langfuseListener(role)))
                .build();
    }

    // One listener per role tells the four temperatures apart in Langfuse; with Langfuse off the tracer is a no-op.
    private LangfuseChatModelListener langfuseListener(String role) {
        return new LangfuseChatModelListener(langfuseTracer, role, langfuseProperties.isCaptureContent());
    }

    private GeminiThinkingLevel parseThinkingLevel(String level) {
        if (!StringUtils.hasText(level) || "NONE".equalsIgnoreCase(level)) return null;
        try {
            return GeminiThinkingLevel.valueOf(level.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            log.warn("Unknown thinking level '{}'; thinking disabled for this role", level);
            return null;
        }
    }
}
