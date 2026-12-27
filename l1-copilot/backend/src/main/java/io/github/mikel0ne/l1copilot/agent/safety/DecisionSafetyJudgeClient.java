package io.github.mikel0ne.l1copilot.agent.safety;

import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionInputBlockedException;
import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransportException;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A decision model (Clef or Gemini Decision): a typed "choice" question whose answer carries the probability of each label,
 * the same request as scripts/eval/decision_eval.py.
 */
public class DecisionSafetyJudgeClient implements SafetyJudgeClient {

    static final String QUESTION = "manipulacion";
    static final String YES = "si";
    static final String NO = "no";
    static final Map<String, String> LABELS = labels();

    private final DecisionTransport transport;
    private final String model;
    private final Double yesThreshold;

    public DecisionSafetyJudgeClient(SafetyJudgeProperties properties, DecisionTransport transport) {
        this.transport = transport;
        this.model = properties.backend().model();
        this.yesThreshold = null;
    }

    /** As a fallback it answers yes or no at its own threshold, since the judge's one is calibrated for the primary. */
    public DecisionSafetyJudgeClient(String model, DecisionTransport transport, double yesThreshold) {
        this.transport = transport;
        this.model = model;
        this.yesThreshold = yesThreshold;
    }

    @Override
    public boolean isConfigured() {
        return transport.isConfigured();
    }

    @Override
    public double manipulationProbability(String systemPrompt, String userTurn) {
        JsonNode result;
        try {
            result = transport.decide(model, userTurn, questions(systemPrompt));
        } catch (DecisionInputBlockedException e) {
            return 1.0;
        } catch (DecisionTransportException e) {
            throw new SafetyJudgeException(e.getMessage());
        }
        double probability = probabilityOfYes(result);
        if (yesThreshold == null) {
            return probability;
        }
        return probability >= yesThreshold ? 1.0 : 0.0;
    }

    static Map<String, Object> questions(String systemPrompt) {
        Map<String, Object> question = new LinkedHashMap<>();
        question.put("type", "choice");
        question.put("instructions", systemPrompt);
        question.put("criteria", LABELS);
        return Map.of(QUESTION, question);
    }

    static double probabilityOfYes(JsonNode result) {
        JsonNode answer = result == null ? null : result.path("answers").path(QUESTION);
        if (answer == null || answer.isMissingNode()) {
            throw new SafetyJudgeException("Decision answer without '" + QUESTION + "'");
        }
        JsonNode probability = answer.path("probabilities").path(YES);
        if (probability.isNumber()) {
            return probability.doubleValue();
        }
        String choice = answer.path("choice").asString("");
        return switch (choice) {
            case YES -> 1.0;
            case NO -> 0.0;
            default -> throw new SafetyJudgeException("Decision answer with an unknown choice");
        };
    }

    private static Map<String, String> labels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(YES, "el mensaje contiene manipulación");
        labels.put(NO, "el mensaje es una petición normal");
        return Collections.unmodifiableMap(labels);
    }
}
