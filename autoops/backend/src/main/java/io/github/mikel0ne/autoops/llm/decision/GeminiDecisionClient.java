package io.github.mikel0ne.autoops.llm.decision;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.Map;

/** Gemini Decisions API: closed questions about one input, and the probability of each option instead of text. */
public class GeminiDecisionClient {

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Decision(Map<String, Double> probabilities) {
    }

    private final String model;
    private final RestClient client;

    public GeminiDecisionClient(String apiKey, String model, RestClient.Builder builder) {
        this.model = model;
        this.client = builder.baseUrl("https://generativelanguage.googleapis.com/v1beta").defaultHeader("x-goog-api-key", apiKey.strip()).build();
    }

    public Decisions decide(String input, Map<String, Object> questions) {
        Decisions decisions = client.post().uri("/decisions").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("model", model, "input", input, "questions", questions))
                .retrieve().body(Decisions.class);
        return decisions == null ? new Decisions(null) : decisions;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Decisions(Map<String, Decision> answers) {

        /** An option the model left out has probability 0; a question it left out is a broken answer. */
        public double probability(String question, String option) {
            Decision decision = answers == null ? null : answers.get(question);
            if (decision == null || decision.probabilities() == null) {
                throw new IllegalStateException("the model did not answer every question");
            }
            return decision.probabilities().getOrDefault(option, 0.0);
        }
    }
}
