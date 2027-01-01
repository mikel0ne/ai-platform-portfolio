package io.github.mikel0ne.autoops.rag.crag;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("autoops.grader")
public record GraderProperties(@DefaultValue("gemini-decision-1") String decisionModel,
                               @DefaultValue("3s") Duration timeout,
                               @DefaultValue("0.5") double minAnswer,
                               @DefaultValue("0.3") double scoreWeight,
                               @DefaultValue("0.7") double minConfidence,
                               @DefaultValue("0.02") double minChunkScore) {
}
