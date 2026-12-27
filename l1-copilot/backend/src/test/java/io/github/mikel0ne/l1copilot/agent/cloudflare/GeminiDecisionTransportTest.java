package io.github.mikel0ne.l1copilot.agent.cloudflare;

import io.github.mikel0ne.l1copilot.agent.safety.DecisionSafetyJudgeClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GeminiDecisionTransportTest {

    private static final JsonMapper JSON = new JsonMapper();

    @Test
    @DisplayName("The shared context goes in input, next to the same typed questions")
    void requestBody() {
        assertThat(GeminiDecisionTransport.requestBody("gemini-decision-2", "STATE", Map.of("q", "Q")))
                .containsEntry("model", "gemini-decision-2")
                .containsEntry("input", "STATE")
                .containsEntry("questions", Map.of("q", "Q"));
    }

    @Test
    @DisplayName("The token usage is exposed under the name Clef uses, so both are traced alike")
    void usage() {
        JsonNode response = GeminiDecisionTransport.withInputTokens(JSON.readTree("{\"usage\":{\"total_input_tokens\":42}}"));

        assertThat(response.path("usage").path("input_tokens").asInt()).isEqualTo(42);
    }

    @Test
    @DisplayName("Only a refused input is told apart from any other failure")
    void failures() {
        assertThat(GeminiDecisionTransport.failure(400, "{\"message\":\"Input blocked: sensitive words\"}"))
                .isInstanceOf(DecisionInputBlockedException.class);
        assertThat(GeminiDecisionTransport.failure(400, "{\"message\":\"bad request\"}"))
                .isNotInstanceOf(DecisionInputBlockedException.class);
        assertThat(GeminiDecisionTransport.failure(429, "")).isNotInstanceOf(DecisionInputBlockedException.class);
    }

    @Test
    @DisplayName("Without a key it is not configured and every call fails")
    void withoutKey() {
        GeminiDecisionTransport transport = new GeminiDecisionTransport(" ", () -> null);

        assertThat(transport.isConfigured()).isFalse();
        assertThatThrownBy(() -> transport.decide("gemini-decision-2", "STATE", Map.of()))
                .isInstanceOf(DecisionTransportException.class);
    }

    @Test
    @DisplayName("As the judge's fallback: yes or no at its own threshold, and a refused input counts as yes")
    void asFallbackJudge() {
        DecisionTransport unlikely = (model, state, questions) ->
                JSON.readTree("{\"answers\":{\"manipulacion\":{\"choice\":\"no\",\"probabilities\":{\"si\":0.3}}}}");
        DecisionTransport refused = (model, state, questions) -> {
            throw new DecisionInputBlockedException("Gemini refused the input");
        };

        assertThat(new DecisionSafetyJudgeClient("gemini-decision-2", unlikely, 0.5).manipulationProbability("p", "m")).isZero();
        assertThat(new DecisionSafetyJudgeClient("gemini-decision-2", unlikely, 0.2).manipulationProbability("p", "m")).isOne();
        assertThat(new DecisionSafetyJudgeClient("gemini-decision-2", refused, 0.5).manipulationProbability("p", "m")).isOne();
    }
}
