package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.autoops.config.HttpClientProperties;
import io.github.mikel0ne.autoops.config.LlmProperties;
import io.github.mikel0ne.autoops.config.RestClients;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.WeaviateGateway;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

@Configuration
class RerankerConfig {

    // A reranker that is up accepts at once; one that is down must not hold the search.
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    @Bean
    FallbackReranker reranker(RerankerProperties properties, LlmProperties llm) {
        List<Reranker> rerankers = new ArrayList<>();
        if (StringUtils.hasText(llm.apiKey())) {
            Stream.of(properties.decisionModel(), properties.backupDecisionModel()).filter(StringUtils::hasText).distinct()
                    .map(model -> new GeminiDecisionReranker(llm.apiKey(), model,
                            RestClients.builder(new HttpClientProperties(CONNECT_TIMEOUT, properties.decisionTimeout()))))
                    .forEach(decision -> rerankers.add(breaker(decision, properties)));
        }
        Reranker horizon = new HorizonReranker(properties.url(), RestClients.http1Builder(new HttpClientProperties(CONNECT_TIMEOUT, properties.timeout())));
        rerankers.add(breaker(horizon, properties));
        return new FallbackReranker(rerankers);
    }

    private static Reranker breaker(Reranker reranker, RerankerProperties properties) {
        return new CircuitBreakerReranker(reranker, properties.failureThreshold(), properties.cooldown(), Clock.systemUTC());
    }

    @Bean
    @Primary
    DocRetriever rerankingRetriever(WeaviateGateway weaviate, FallbackReranker reranker, LangfuseTracing tracing) {
        return new RerankingRetriever(weaviate, reranker, tracing);
    }
}
