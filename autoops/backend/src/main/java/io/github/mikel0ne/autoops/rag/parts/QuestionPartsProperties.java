package io.github.mikel0ne.autoops.rag.parts;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("autoops.question-parts")
public record QuestionPartsProperties(@DefaultValue("gemini-decision-1") String decisionModel,
                                      @DefaultValue("3s") Duration timeout,
                                      @DefaultValue("0.6") double minSeveral,
                                      @DefaultValue("0.5") double maxDependent,
                                      @DefaultValue("gemini-3.1-flash-lite") String splitModel) {
}
