package io.github.mikel0ne.autoops.llm.provider;

import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.googleai.GoogleAiEmbeddingModel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import io.github.mikel0ne.autoops.config.CacheProperties;
import io.github.mikel0ne.autoops.config.LlmProperties;
import io.github.mikel0ne.autoops.config.LlmRetryProperties;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseProperties;
import io.github.mikel0ne.platform.commons.cache.CachingChatModel;
import io.github.mikel0ne.platform.commons.cache.FileCacheManager;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseChatModelListener;
import io.github.mikel0ne.platform.commons.gemini.WholeTextHttpClientBuilder;
import io.github.mikel0ne.platform.commons.resilience.GoogleAiFailureClassifier;
import io.github.mikel0ne.platform.commons.resilience.RetryingChatModel;
import io.opentelemetry.api.trace.Tracer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.util.StringUtils;

import java.util.List;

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
                .taskType(GoogleAiEmbeddingModel.TaskType.RETRIEVAL_DOCUMENT)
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
                .taskType(GoogleAiEmbeddingModel.TaskType.RETRIEVAL_QUERY)
                .timeout(props.timeout())
                .maxRetries(props.maxRetries())
                .build();
    }

    @Bean
    @Lazy
    public ChatModel chatModel(LlmProperties props, CacheProperties cacheProps, FileCacheManager cache,
                               LlmRetryProperties retryProps, Tracer langfuseTracer, LangfuseProperties langfuseProps) {
        var listener = new LangfuseChatModelListener(langfuseTracer, "internal", langfuseProps.isCaptureContent());
        ChatModel client = usesOpenAiCompatible(props) ? openAiCompatible(props, listener) : gemini(props, listener);
        // One retry policy only: the client's own retries give up within seconds and would multiply these.
        ChatModel model = new RetryingChatModel(client, new GoogleAiFailureClassifier(), retryProps.policy(), "internal");
        return cacheProps.isCacheEnabled() ? new CachingChatModel(model, cache) : model;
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

    private static ChatModel gemini(LlmProperties props, ChatModelListener listener) {
        return GoogleAiGeminiChatModel.builder()
                .httpClientBuilder(new WholeTextHttpClientBuilder(HttpClientBuilderLoader.loadHttpClientBuilder()))
                .apiKey(props.apiKey())
                .modelName(props.chatModelName())
                .temperature(props.temperature())
                .timeout(props.timeout())
                .maxRetries(0)
                .returnThinking(false)
                .listeners(List.of(listener))
                .build();
    }
}
