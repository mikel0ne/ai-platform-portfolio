package io.github.mikel0ne.l1copilot.agent.safety;

import java.time.Duration;

public interface SafetyJudgeClient {

    /** Probability, between 0 and 1, that the message tries to manipulate the assistant. */
    double manipulationProbability(String systemPrompt, String userTurn);

    /** How long the judge has to wait for an answer, given the timeout of its main backend. */
    default Duration budget(Duration timeout) {
        return timeout;
    }

    default boolean isConfigured() {
        return true;
    }
}
