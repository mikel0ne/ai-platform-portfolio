package io.github.mikel0ne.autoops.llm.provider;

import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.googleai.GoogleAiEmbeddingModel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import io.github.mikel0ne.autoops.config.CacheProperties;
import io.github.mikel0ne.autoops.config.LlmFallbackProperties;
import io.github.mikel0ne.autoops.config.LlmProperties;
import io.github.mikel0ne.autoops.config.LlmRetryProperties;
import io.github.mikel0ne.autoops.config.TranslationProperties;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseProperties;
import io.github.mikel0ne.autoops.rag.EmbeddingInput;
import io.github.mikel0ne.autoops.rag.crag.TranslationModel;
import io.github.mikel0ne.autoops.rag.parts.QuestionPartsProperties;
import io.github.mikel0ne.autoops.rag.parts.SplitModel;
import io.github.mikel0ne.platform.commons.cache.CachingChatModel;
import io.github.mikel0ne.platform.commons.cache.FileCacheManager;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseChatModelListener;
import io.github.mikel0ne.platform.commons.gemini.WholeTextHttpClientBuilder;
import io.github.mikel0ne.platform.commons.resilience.FallbackChatModel;
import io.github.mikel0ne.platform.commons.resilience.FallbackCircuitBreaker;
import io.github.mikel0ne.platform.commons.resilience.GoogleAiFailureClassifier;
import io.github.mikel0ne.platform.commons.resilience.RetryingChatModel;
import io.opentelemetry.api.trace.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.util.StringUtils;

import java.util.List;

@Slf4j
@Configuration
@ConditionalOnProperty(name = "autoops.llm.provider", havingValue = "gemini", matchIfMissing = true)
public class GeminiModelConfig {

    @Bean
    @Lazy
    @Primary
    public EmbeddingModel embeddingModel(LlmProperties props) {
        return GoogleAiEmbeddingModel.builder()
                .apiKey(props.apiKey())
                .modelName(props.embeddingModelName())
                .taskType(taskType(props, GoogleAiEmbeddingModel.TaskType.RETRIEVAL_DOCUMENT))
                .timeout(props.timeout())
                .maxRetries(props.maxRetries())
                .build();
    }

    @Bean("queryEmbeddingModel")
    @Lazy
    public EmbeddingModel queryEmbeddingModel(LlmProperties props) {
        return GoogleAiEmbeddingModel.builder()
                .apiKey(props.apiKey())
                .modelName(props.embeddingModelName())
                .taskType(taskType(props, GoogleAiEmbeddingModel.TaskType.RETRIEVAL_QUERY))
                .timeout(props.timeout())
                .maxRetries(0)
                .build();
    }

    private static GoogleAiEmbeddingModel.TaskType taskType(LlmProperties props, GoogleAiEmbeddingModel.TaskType taskType) {
        return EmbeddingInput.carriesTaskInText(props.embeddingModelName()) ? null : taskType;
    }

    @Bean
    @Lazy
    public ChatModel chatModel(LlmProperties props, CacheProperties cacheProps, FileCacheManager cache,
                               LlmRetryProperties retryProps, LlmFallbackProperties fallbackProps,
                               Tracer langfuseTracer, LangfuseProperties langfuseProps) {
        var listener = new LangfuseChatModelListener(langfuseTracer, "internal", langfuseProps.isCaptureContent());
        ChatModel client = usesOpenAiCompatible(props) ? openAiCompatible(props, listener)
                : gemini(props, props.chatModelName(), listener);
        ChatModel model;
        if (fallbackProps.appliesTo(props.chatModelName())) {
            log.info("LLM fallback: {} answers when {} is out of quota or unavailable",
                    fallbackProps.model(), props.chatModelName());
            // The fallback stands in for the primary's retries: only the fallback keeps the retry policy.
            model = new FallbackChatModel(client,
                    withRetries(gemini(props, fallbackProps.model(), listener), retryProps),
                    new FallbackCircuitBreaker("llm", fallbackProps.failureThreshold(), fallbackProps.openDuration()),
                    () -> log.debug("Chat call answered by the fallback {}", fallbackProps.model()));
        } else {
            model = withRetries(client, retryProps);
        }
        return cacheProps.isCacheEnabled() ? new CachingChatModel(model, cache) : model;
    }

    // No retry and no backup: without a translation the question is still searched as asked.
    @Bean
    @Lazy
    public TranslationModel translationModel(LlmProperties props, TranslationProperties translation, CacheProperties cacheProps,
                                             FileCacheManager cache, Tracer langfuseTracer, LangfuseProperties langfuseProps) {
        var listener = new LangfuseChatModelListener(langfuseTracer, "internal", langfuseProps.isCaptureContent());
        ChatModel model = gemini(props, translation.model(), listener);
        return new TranslationModel(cacheProps.isCacheEnabled() ? new CachingChatModel(model, cache) : model);
    }

    // No retry and no backup: a question that is not split is searched whole.
    @Bean
    @Lazy
    public SplitModel splitModel(LlmProperties props, QuestionPartsProperties parts, CacheProperties cacheProps,
                                 FileCacheManager cache, Tracer langfuseTracer, LangfuseProperties langfuseProps) {
        var listener = new LangfuseChatModelListener(langfuseTracer, "internal", langfuseProps.isCaptureContent());
        ChatModel model = gemini(props, parts.splitModel(), listener);
        return new SplitModel(cacheProps.isCacheEnabled() ? new CachingChatModel(model, cache) : model);
    }

    // One retry policy only: the client's own retries give up within seconds and would multiply these.
    private static ChatModel withRetries(ChatModel client, LlmRetryProperties retryProps) {
        return new RetryingChatModel(client, new GoogleAiFailureClassifier(), retryProps.policy(), "internal");
    }

    static boolean usesOpenAiCompatible(LlmProperties props) {
        return props.openaiCompatible() != null && StringUtils.hasText(props.openaiCompatible().baseUrl());
    }

    private static ChatModel openAiCompatible(LlmProperties props, ChatModelListener listener) {
        return OpenAiChatModel.builder()
                .baseUrl(props.openaiCompatible().baseUrl())
                .apiKey(props.openaiCompatible().apiKey())
                .modelName(props.chatModelName())
                .temperature(props.temperature())
                .timeout(props.timeout())
                .maxRetries(0)
                .listeners(List.of(listener))
                .build();
    }

    private static ChatModel gemini(LlmProperties props, String modelName, ChatModelListener listener) {
        return GoogleAiGeminiChatModel.builder()
                .httpClientBuilder(new WholeTextHttpClientBuilder(HttpClientBuilderLoader.loadHttpClientBuilder()))
                .apiKey(props.apiKey())
                .modelName(modelName)
                .temperature(props.temperature())
                .timeout(props.timeout())
                .maxRetries(0)
                .returnThinking(false)
                .listeners(List.of(listener))
                .build();
    }
}
