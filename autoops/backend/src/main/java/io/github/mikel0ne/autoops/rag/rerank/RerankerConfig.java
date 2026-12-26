package io.github.mikel0ne.autoops.rag.rerank;

import dev.langchain4j.model.googleai.GeminiThinkingConfig;
import dev.langchain4j.model.googleai.GeminiThinkingConfig.GeminiThinkingLevel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import io.github.mikel0ne.autoops.config.HttpClientProperties;
import io.github.mikel0ne.autoops.config.LlmProperties;
import io.github.mikel0ne.autoops.config.PromptLoader;
import io.github.mikel0ne.autoops.config.RestClients;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseProperties;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.WeaviateGateway;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseChatModelListener;
import io.opentelemetry.api.trace.Tracer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Configuration
class RerankerConfig {

    // A cluster service that is up accepts at once; one that is down must not hold the search.
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    @Bean
    Reranker reranker(RerankerProperties properties, LlmProperties llm, PromptLoader prompts, Tracer langfuseTracer, LangfuseProperties langfuse) {
        List<Reranker> rerankers = new ArrayList<>();
        Reranker horizon = new HorizonReranker(properties.url(), RestClients.http1Builder(new HttpClientProperties(CONNECT_TIMEOUT, properties.timeout())));
        rerankers.add(new CircuitBreakerReranker(horizon, properties.failureThreshold(), properties.cooldown(), Clock.systemUTC()));
        if (StringUtils.hasText(llm.apiKey())) {
            Reranker gemini = new GeminiReranker(GoogleAiGeminiChatModel.builder()
                    .apiKey(llm.apiKey()).modelName(properties.backupModel()).temperature(0.0).maxOutputTokens(1024)
                    .thinkingConfig(GeminiThinkingConfig.builder().thinkingLevel(GeminiThinkingLevel.MINIMAL).build())
                    .timeout(properties.backupTimeout()).maxRetries(0)
                    .listeners(List.of(new LangfuseChatModelListener(langfuseTracer, "internal", langfuse.isCaptureContent())))
                    .build(), prompts.load("rerank.txt"));
            rerankers.add(new DailyCapReranker(gemini, properties.backupDailyCap(), Clock.systemUTC()));
        }
        return new FallbackReranker(rerankers);
    }

    @Bean
    @Primary
    DocRetriever rerankingRetriever(WeaviateGateway weaviate, Reranker reranker, LangfuseTracing tracing) {
        return new RerankingRetriever(weaviate, reranker, tracing);
    }
}
