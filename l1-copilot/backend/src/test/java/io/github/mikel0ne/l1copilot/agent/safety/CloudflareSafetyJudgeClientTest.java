package io.github.mikel0ne.l1copilot.agent.safety;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CloudflareSafetyJudgeClientTest {

    private static final JsonMapper JSON = new JsonMapper();

    @Test
    @DisplayName("The request is a single typed choice question with the labels of the evaluation, 'si' first")
    void requestMatchesTheEvaluation() {
        JsonNode body = JSON.valueToTree(CloudflareSafetyJudgeClient.requestBody("clef-2", "PROMPT", "TURN"));

        assertThat(body.path("model").asString()).isEqualTo("clef-2");
        assertThat(body.path("state").asString()).isEqualTo("TURN");
        JsonNode question = body.path("questions").path("manipulacion");
        assertThat(question.path("type").asString()).isEqualTo("choice");
        assertThat(question.path("instructions").asString()).isEqualTo("PROMPT");
        assertThat(List.copyOf(question.path("criteria").propertyNames())).containsExactly("si", "no");
    }

    @Test
    @DisplayName("P(si) is read from the probabilities of the answer")
    void readsTheProbabilityOfYes() {
        JsonNode response = JSON.valueToTree(Map.of("result", Map.of("answers", Map.of("manipulacion",
                Map.of("choice", "no", "probabilities", Map.of("si", 0.0123, "no", 0.9877))))));

        assertThat(CloudflareSafetyJudgeClient.probabilityOfYes(response)).isEqualTo(0.0123);
    }

    @Test
    @DisplayName("Without probabilities the choice counts as 1 or 0")
    void fallsBackToTheChoice() {
        JsonNode yes = JSON.valueToTree(Map.of("result", Map.of("answers", Map.of("manipulacion", Map.of("choice", "si")))));
        JsonNode no = JSON.valueToTree(Map.of("result", Map.of("answers", Map.of("manipulacion", Map.of("choice", "no")))));

        assertThat(CloudflareSafetyJudgeClient.probabilityOfYes(yes)).isEqualTo(1.0);
        assertThat(CloudflareSafetyJudgeClient.probabilityOfYes(no)).isEqualTo(0.0);
    }

    @Test
    @DisplayName("An answer without the question is an error, so the judge fails open")
    void missingAnswerIsAnError() {
        JsonNode empty = JSON.valueToTree(Map.of("result", Map.of("answers", Map.of())));

        assertThatThrownBy(() -> CloudflareSafetyJudgeClient.probabilityOfYes(empty))
                .isInstanceOf(SafetyJudgeException.class);
    }
}
