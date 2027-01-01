package io.github.mikel0ne.autoops.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** The first model judges every answer; the second one settles what the first doubts, or judges alone when the first fails. */
@ConfigurationProperties("autoops.answer-judge")
public record AnswerJudgeProperties(@DefaultValue("3s") Duration timeout, @DefaultValue Model first, @DefaultValue Model second,
                                    @DefaultValue Band supportDoubt, @DefaultValue Band answersDoubt) {

    /** The cuts for when this model decides alone. */
    public record Model(String name, double minSupport, double minAnswers) {
    }

    /** Probabilities of the first model: below {@code from} the check fails, from {@code to} on it passes, in between the second model decides. */
    public record Band(double from, double to) {
    }
}
