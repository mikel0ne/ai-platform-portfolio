package io.github.mikel0ne.autoops.rag.rerank;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("autoops.reranker")
public record RerankerProperties(@DefaultValue("http://localhost:8091") String url,
                                 @DefaultValue("15s") Duration timeout,
                                 @DefaultValue("gemini-3.1-flash-lite") String backupModel,
                                 @DefaultValue("10s") Duration backupTimeout,
                                 @DefaultValue("5") int failureThreshold,
                                 @DefaultValue("30s") Duration cooldown,
                                 @DefaultValue("100") int backupDailyCap) {
}
