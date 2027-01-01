package io.github.mikel0ne.autoops.rag.rerank;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("autoops.reranker")
public record RerankerProperties(@DefaultValue("http://localhost:8091") String url,
                                 @DefaultValue("15s") Duration timeout,
                                 @DefaultValue("gemini-decision-2") String decisionModel,
                                 @DefaultValue("gemini-decision-1") String backupDecisionModel,
                                 @DefaultValue("3s") Duration decisionTimeout,
                                 @DefaultValue("5") int failureThreshold,
                                 @DefaultValue("30s") Duration cooldown) {
}
