package io.github.mikel0ne.autoops.rag.rerank;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("autoops.reranker")
public record RerankerProperties(@DefaultValue("cloudflare") Provider provider, String accountId, String apiToken,
                                 @DefaultValue("@cf/baai/bge-reranker-base") String model,
                                 @DefaultValue("3s") Duration timeout) {

    public enum Provider { CLOUDFLARE, WEAVIATE }

    boolean hasCredentials() {
        return accountId != null && !accountId.isBlank() && apiToken != null && !apiToken.isBlank();
    }
}
