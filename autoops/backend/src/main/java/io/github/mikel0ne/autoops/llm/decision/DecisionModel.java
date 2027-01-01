package io.github.mikel0ne.autoops.llm.decision;

import java.util.LinkedHashMap;
import java.util.Map;

/** A model that answers closed questions about one input. A failed call throws: each caller has its own way to go on without it. */
public interface DecisionModel {

    /** What a caller gets when no model is configured, so that it takes its other path without a failed call. */
    DecisionModel NONE = new DecisionModel() {
        @Override
        public boolean available() {
            return false;
        }

        @Override
        public GeminiDecisionClient.Decisions decide(String step, String input, Map<String, Object> questions) {
            throw new IllegalStateException("no decision model");
        }
    };

    default boolean available() {
        return true;
    }

    GeminiDecisionClient.Decisions decide(String step, String input, Map<String, Object> questions);

    static Map<String, Object> choice(String instructions, String... optionsAndMeanings) {
        Map<String, String> criteria = new LinkedHashMap<>();
        for (int i = 0; i < optionsAndMeanings.length; i += 2) {
            criteria.put(optionsAndMeanings[i], optionsAndMeanings[i + 1]);
        }
        return Map.of("type", "choice", "instructions", instructions, "criteria", criteria);
    }
}
