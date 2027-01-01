package io.github.mikel0ne.autoops.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("autoops.answer-judge")
public record AnswerJudgeProperties(@DefaultValue("gemini-decision-1") String model,
                                     @DefaultValue("3s") Duration timeout,
                                     @DefaultValue("0.7") double minSupport,
                                    @DefaultValue("0.4") double minAnswers) {
}
