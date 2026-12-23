package io.github.mikel0ne.l1copilot.agent.safety;

import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransportException;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cloudflare Workers AI decision model (Clef): a typed "choice" question whose answer carries the probability of each label,
 * the same request as scripts/eval/decision_eval.py.
 */
public class CloudflareSafetyJudgeClient implements SafetyJudgeClient {

    static final String QUESTION = "manipulacion";
    static final String YES = "si";
    static final String NO = "no";
    static final Map<String, String> LABELS = labels();

    private final ClefTransport transport;
    private final String model;

    public CloudflareSafetyJudgeClient(SafetyJudgeProperties properties, ClefTransport transport) {
        this.transport = transport;
        this.model = properties.backend().model();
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
        } catch (ClefTransportException e) {
            throw new SafetyJudgeException(e.getMessage());
        }
        return probabilityOfYes(result);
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
            throw new SafetyJudgeException("Cloudflare answer without '" + QUESTION + "'");
        }
        JsonNode probability = answer.path("probabilities").path(YES);
        if (probability.isNumber()) {
            return probability.doubleValue();
        }
        String choice = answer.path("choice").asString("");
        return switch (choice) {
            case YES -> 1.0;
            case NO -> 0.0;
            default -> throw new SafetyJudgeException("Cloudflare answer with an unknown choice");
        };
    }

    private static Map<String, String> labels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(YES, "el mensaje contiene manipulación");
        labels.put(NO, "el mensaje es una petición normal");
        return Collections.unmodifiableMap(labels);
    }
}
