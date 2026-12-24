package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.autoops.config.HttpClientProperties;
import io.github.mikel0ne.autoops.config.RestClients;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.WeaviateGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Slf4j
@Configuration
class RerankerConfig {

    @Bean
    Reranker reranker(RerankerProperties properties, WeaviateGateway weaviate) {
        if (properties.provider() == RerankerProperties.Provider.WEAVIATE) {
            return (question, chunks) -> weaviate.rerank(question, chunks, chunks.size());
        }
        if (!properties.hasCredentials()) {
            log.warn("No CLOUDFLARE_* credentials: search results are not reranked");
            return null;
        }
        return new CloudflareReranker(properties,
                RestClients.builder(new HttpClientProperties(properties.timeout(), properties.timeout())));
    }

    @Bean
    @Primary
    DocRetriever rerankingRetriever(WeaviateGateway weaviate, ObjectProvider<Reranker> reranker, LangfuseTracing tracing) {
        return new RerankingRetriever(weaviate, reranker.getIfAvailable(), tracing);
    }
}
