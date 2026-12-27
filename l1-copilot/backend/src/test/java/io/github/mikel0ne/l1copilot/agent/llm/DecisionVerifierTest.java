package io.github.mikel0ne.l1copilot.agent.llm;

import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransport;
import io.github.mikel0ne.l1copilot.agent.cloudflare.DecisionTransportException;
import io.github.mikel0ne.l1copilot.agent.llm.DecisionVerifier.DecisionVerifierException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DecisionVerifierTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String READ = "/prompts/read_verifier.txt";
    private static final String ACTION = "/prompts/action_verifier.txt";

    private record Sent(String model, String state, Map<String, Object> questions) {
    }

    private static final class FakeTransport implements DecisionTransport {

        final List<Sent> sent = new ArrayList<>();
        private final JsonNode result;

        FakeTransport(String choice, double sure, double doubt, double reject) {
            Map<String, Object> probabilities = new LinkedHashMap<>();
            probabilities.put("SURE", sure);
            probabilities.put("DOUBT", doubt);
            probabilities.put("REJECT", reject);
            this.result = JSON.valueToTree(Map.of("answers",
                    Map.of("verdict", Map.of("choice", choice, "probabilities", probabilities))));
        }

        FakeTransport(Map<String, Object> result) {
            this.result = result == null ? null : JSON.valueToTree(result);
        }

        @Override
        public JsonNode decide(String model, String state, Map<String, Object> questions) {
            sent.add(new Sent(model, state, questions));
            if (result == null) {
                throw new DecisionTransportException("Cloudflare answered HTTP 429");
            }
            return result;
        }
    }

    private static Verifier.Decision verify(FakeTransport transport, double threshold) {
        return new DecisionVerifier(transport, "clef-2", ACTION, threshold).verify("cancela el #200", "CANCEL", "#200 'monitor'");
    }

    @Test
    @DisplayName("The request is the evaluation's one: the real prompt, the three verdicts and the same user turn as Gemini")
    void requestMatchesTheEvaluation() {
        FakeTransport transport = new FakeTransport("SURE", 0.97, 0.02, 0.01);

        new DecisionVerifier(transport, "clef-2", READ, 0.9).verify("¿dónde está mi pedido?", "TRACKING", "(ninguno)");

        Sent sent = transport.sent.get(0);
        assertThat(sent.model()).isEqualTo("clef-2");
        assertThat(sent.state()).isEqualTo("GESTIÓN QUE SE VA A REALIZAR: TRACKING\nPEDIDO EN FOCO: (ninguno)\n"
                + "ETAPA ANTERIOR: ninguna elección de pedido en curso\n"
                + "MENSAJE DEL USUARIO: \"¿dónde está mi pedido?\"\n");
        JsonNode question = JSON.valueToTree(sent.questions()).path("verdict");
        assertThat(question.path("type").asString()).isEqualTo("choice");
        assertThat(question.path("instructions").asString()).contains("GESTIONES DE LECTURA");
        assertThat(List.copyOf(question.path("criteria").propertyNames())).containsExactly("SURE", "DOUBT", "REJECT");
    }

    @Test
    @DisplayName("A confident SURE stays SURE and the three probabilities are kept in the reason")
    void confidentSureStaysSure() {
        Verifier.Decision decision = verify(new FakeTransport("SURE", 0.947, 0.04, 0.013), 0.9);

        assertThat(decision.verdict()).isEqualTo("SURE");
        assertThat(decision.reason()).isEqualTo("p(SURE)=0.947 p(DOUBT)=0.040 p(REJECT)=0.013");
    }

    @Test
    @DisplayName("A SURE under the threshold counts as DOUBT")
    void unsureSureBecomesDoubt() {
        Verifier.Decision decision = verify(new FakeTransport("SURE", 0.687, 0.3, 0.013), 0.9);

        assertThat(decision.verdict()).isEqualTo("DOUBT");
        assertThat(decision.reason()).contains("0.9").contains("p(SURE)=0.687");
    }

    @Test
    @DisplayName("The threshold is inclusive and never touches DOUBT or REJECT")
    void thresholdOnlyAppliesToSure() {
        assertThat(verify(new FakeTransport("SURE", 0.9, 0.05, 0.05), 0.9).verdict()).isEqualTo("SURE");
        assertThat(verify(new FakeTransport("DOUBT", 0.1, 0.8, 0.1), 0.9).verdict()).isEqualTo("DOUBT");
        assertThat(verify(new FakeTransport("REJECT", 0.01, 0.1, 0.89), 0.9).verdict()).isEqualTo("REJECT");
    }

    @Test
    @DisplayName("A SURE without probabilities cannot be trusted, so it counts as DOUBT")
    void sureWithoutProbabilitiesIsDoubt() {
        FakeTransport transport = new FakeTransport(Map.of("answers", Map.of("verdict", Map.of("choice", "SURE"))));

        assertThat(verify(transport, 0.9).verdict()).isEqualTo("DOUBT");
    }

    @Test
    @DisplayName("An unknown verdict is an error, the same path as a failed Gemini verifier")
    void unknownVerdictFails() {
        FakeTransport transport = new FakeTransport(Map.of("answers", Map.of("verdict", Map.of("choice", "MAYBE"))));

        assertThatThrownBy(() -> verify(transport, 0.9)).isInstanceOf(DecisionVerifierException.class);
    }

    @Test
    @DisplayName("A Cloudflare failure (429) is a LangChain4jException with no retry")
    void transportFailureIsAModelFailure() {
        FakeTransport transport = new FakeTransport((Map<String, Object>) null);

        assertThatThrownBy(() -> verify(transport, 0.9)).isInstanceOf(DecisionVerifierException.class)
                .isInstanceOf(dev.langchain4j.exception.LangChain4jException.class).hasMessageContaining("429");
        assertThat(transport.sent).hasSize(1);
    }
}
