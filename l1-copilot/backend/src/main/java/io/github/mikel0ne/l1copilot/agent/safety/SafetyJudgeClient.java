package io.github.mikel0ne.l1copilot.agent.safety;

public interface SafetyJudgeClient {

    /** Probability, between 0 and 1, that the message tries to manipulate the assistant. */
    double manipulationProbability(String systemPrompt, String userTurn);

    default boolean isConfigured() {
        return true;
    }
}
