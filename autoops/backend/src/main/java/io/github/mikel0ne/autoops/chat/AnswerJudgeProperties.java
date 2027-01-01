package io.github.mikel0ne.autoops.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/** The models are asked in order: each one only if the previous one fails. */
@ConfigurationProperties("autoops.answer-judge")
public record AnswerJudgeProperties(@DefaultValue("3s") Duration timeout, @DefaultValue List<Model> models) {

    public record Model(String name, double minSupport, double minAnswers) {
    }
}
