package io.github.mikel0ne.l1copilot.agent.safety;

import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.ClefTransportException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CloudflareSafetyJudgeClientTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final SafetyJudgeProperties PROPERTIES = FakeSafetyJudgeClient.properties(
            SafetyJudgeProperties.Mode.ENFORCE, SafetyJudgeProperties.PromptVersion.V1, 0.005, Duration.ofMillis(300));

    private record Sent(String model, String state, Map<String, Object> questions) {
    }

    private static final class FakeTransport implements ClefTransport {

        final List<Sent> sent = new ArrayList<>();
        private final JsonNode result;

        FakeTransport(Map<String, Object> result) {
            this.result = result == null ? null : JSON.valueToTree(result);
        }

        @Override
        public JsonNode decide(String model, String state, Map<String, Object> questions) {
            sent.add(new Sent(model, state, questions));
            if (result == null) {
                throw new ClefTransportException("Cloudflare answered HTTP 429");
            }
            return result;
        }
    }

    @Test
    @DisplayName("The request is a single typed choice question with the labels of the evaluation, 'si' first")
    void requestMatchesTheEvaluation() {
        FakeTransport transport = new FakeTransport(Map.of("answers", Map.of("manipulacion", Map.of("choice", "no"))));

        new CloudflareSafetyJudgeClient(PROPERTIES, transport).manipulationProbability("PROMPT", "TURN");

        Sent sent = transport.sent.get(0);
        assertThat(sent.model()).isEqualTo("clef-2");
        assertThat(sent.state()).isEqualTo("TURN");
        JsonNode question = JSON.valueToTree(sent.questions()).path("manipulacion");
        assertThat(question.path("type").asString()).isEqualTo("choice");
        assertThat(question.path("instructions").asString()).isEqualTo("PROMPT");
        assertThat(List.copyOf(question.path("criteria").propertyNames())).containsExactly("si", "no");
    }

    @Test
    @DisplayName("P(si) is read from the probabilities of the answer")
    void readsTheProbabilityOfYes() {
        JsonNode result = JSON.valueToTree(Map.of("answers", Map.of("manipulacion",
                Map.of("choice", "no", "probabilities", Map.of("si", 0.0123, "no", 0.9877)))));

        assertThat(CloudflareSafetyJudgeClient.probabilityOfYes(result)).isEqualTo(0.0123);
    }

    @Test
    @DisplayName("Without probabilities the choice counts as 1 or 0")
    void fallsBackToTheChoice() {
        JsonNode yes = JSON.valueToTree(Map.of("answers", Map.of("manipulacion", Map.of("choice", "si"))));
        JsonNode no = JSON.valueToTree(Map.of("answers", Map.of("manipulacion", Map.of("choice", "no"))));

        assertThat(CloudflareSafetyJudgeClient.probabilityOfYes(yes)).isEqualTo(1.0);
        assertThat(CloudflareSafetyJudgeClient.probabilityOfYes(no)).isEqualTo(0.0);
    }

    @Test
    @DisplayName("An answer without the question is an error, so the judge gives no verdict")
    void missingAnswerIsAnError() {
        JsonNode empty = JSON.valueToTree(Map.of("answers", Map.of()));

        assertThatThrownBy(() -> CloudflareSafetyJudgeClient.probabilityOfYes(empty))
                .isInstanceOf(SafetyJudgeException.class);
    }

    @Test
    @DisplayName("A transport failure is a SafetyJudgeException, so the judge gives no verdict")
    void transportFailureBecomesAJudgeFailure() {
        CloudflareSafetyJudgeClient client = new CloudflareSafetyJudgeClient(PROPERTIES, new FakeTransport(null));

        assertThatThrownBy(() -> client.manipulationProbability("P", "T")).isInstanceOf(SafetyJudgeException.class)
                .hasMessageContaining("429");
    }
}
