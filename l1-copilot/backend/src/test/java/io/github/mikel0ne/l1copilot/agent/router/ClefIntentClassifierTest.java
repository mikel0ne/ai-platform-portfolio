package io.github.mikel0ne.l1copilot.agent.router;

import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.l1copilot.agent.SupportState;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import io.github.mikel0ne.l1copilot.agent.node.RouterNode;
import io.github.mikel0ne.l1copilot.agent.safety.FakeSafetyJudgeClient;
import io.github.mikel0ne.l1copilot.config.ConversationHistoryProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClefIntentClassifierTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String NO_CANDIDATES = "(ninguno)";
    private static final String NO_HISTORY = "(sin historial previo)";

    private static final class FakeTransport implements ClefTransport {

        record Call(String model, String state, Map<String, Object> questions) {
        }

        private final Map<String, String> choices;
        private final List<Call> calls = new ArrayList<>();

        FakeTransport(Map<String, String> choices) {
            this.choices = choices;
        }

        @Override
        public JsonNode decide(String model, String state, Map<String, Object> questions) {
            calls.add(new Call(model, state, questions));
            Map<String, Object> answers = new LinkedHashMap<>();
            choices.forEach((question, choice) -> {
                if (questions.containsKey(question)) {
                    answers.put(question, Map.of("type", "choice", "choice", choice));
                }
            });
            return JSON.valueToTree(Map.of("answers", answers, "usage", Map.of("input_tokens", 4000)));
        }

        Call last() {
            return calls.get(calls.size() - 1);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> question(String id) {
            return (Map<String, Object>) last().questions().get(id);
        }
    }

    @Test
    @DisplayName("Same prompt with the system context and same fenced user turn as the Gemini router, in one request")
    void requestCarriesThePromptAndTheFencedTurn() {
        FakeTransport transport = new FakeTransport(Map.of("intent", "TRACKING"));
        ClefIntentClassifier router = new ClefIntentClassifier(transport, "clef-2");

        router.classify("¿dónde está?", "TRACKING", "NOTHING", NO_CANDIDATES, "#7", "{\"role\":\"USER\",\"text\":\"hola\"}");

        FakeTransport.Call call = transport.last();
        assertThat(transport.calls).hasSize(1);
        assertThat(call.model()).isEqualTo("clef-2");
        assertThat(call.state()).isEqualTo("<historial_no_fiable>\n{\"role\":\"USER\",\"text\":\"hola\"}\n"
                + "</historial_no_fiable>\n\nMENSAJE ACTUAL DEL USUARIO:\n¿dónde está?\n");
        Map<String, Object> intent = transport.question("intent");
        assertThat(intent).containsEntry("type", "choice");
        assertThat((String) intent.get("instructions"))
                .contains("Intención vigente del turno anterior: TRACKING", "El agente dejó pendiente: NOTHING",
                        "(foco actual): #7")
                .doesNotContain("{{", "¿dónde está?");
        assertThat(intent.get("criteria")).isEqualTo(ClefIntentClassifier.INTENTS);
    }

    @Test
    @DisplayName("Confirmation is only asked while a confirmation is awaited, as in the evaluation")
    void confirmationOnlyWhileAwaited() {
        FakeTransport transport = new FakeTransport(Map.of("intent", "CANCEL", "confirmation", "YES"));
        ClefIntentClassifier router = new ClefIntentClassifier(transport, "clef-2");

        RouterDecision idle = router.classify("sí", "CANCEL", "NOTHING", NO_CANDIDATES, "#200", NO_HISTORY);
        assertThat(transport.last().questions()).doesNotContainKey("confirmation");
        assertThat(idle.confirmation()).isEqualTo("NONE");

        RouterDecision awaiting = router.classify("sí", "CANCEL", "CANCEL_CONFIRM", NO_CANDIDATES, "#200", NO_HISTORY);
        assertThat(transport.last().questions()).containsKey("confirmation");
        assertThat(awaiting.confirmation()).isEqualTo("YES");
    }

    @Test
    @DisplayName("orderId options are NONE plus the offered candidates, the focus and the numbers in the message")
    void orderOptionsComeFromTheTurn() {
        Map<String, String> options = ClefIntentClassifier.orderOptions("el 0456 o el 999, no el 123",
                "[\"#123 Portátil (IN_DELIVERY)\",\"#456 Ratón (PAID)\"]", "#789");

        assertThat(options.keySet()).containsExactly("NONE", "123", "456", "789", "999");
        assertThat(options.get("123")).contains("Portátil");
    }

    @Test
    @DisplayName("Without any id in the turn there is no orderId question and orderId is null")
    void noIdsNoOrderQuestion() {
        FakeTransport transport = new FakeTransport(Map.of("intent", "TRACKING", "orderId", "123"));
        ClefIntentClassifier router = new ClefIntentClassifier(transport, "clef-2");

        RouterDecision decision = router.classify("¿dónde está mi pedido?", "NONE", "NOTHING", NO_CANDIDATES,
                "(ninguno)", NO_HISTORY);

        assertThat(transport.last().questions()).doesNotContainKey("orderId");
        assertThat(decision.orderId()).isNull();
    }

    @Test
    @DisplayName("Every field of the decision is mapped from its own answer")
    void mapsEveryField() {
        FakeTransport transport = new FakeTransport(Map.of("intent", "SUPPORT", "orderId", "456",
                "navigation", "BACK_TO_LIST", "orderRelated", "true"));
        ClefIntentClassifier router = new ClefIntentClassifier(transport, "clef-2");

        RouterDecision decision = router.classify("el 456 llegó roto", "NONE", "NOTHING", NO_CANDIDATES,
                "(ninguno)", NO_HISTORY);

        assertThat(decision).isEqualTo(new RouterDecision("SUPPORT", 456L, "NONE", "BACK_TO_LIST", true));
        assertThat(transport.question("orderId").get("criteria")).isEqualTo(Map.of(
                "NONE", "no hay un pedido claramente identificado", "456", "número escrito en el mensaje actual"));
    }

    @Test
    @DisplayName("NONE or an id that was not offered gives no orderId; missing slots fall back to their neutral value")
    void neutralDefaults() {
        FakeTransport none = new FakeTransport(Map.of("intent", "TRACKING", "orderId", "NONE"));
        FakeTransport forged = new FakeTransport(Map.of("intent", "TRACKING", "orderId", "31337"));

        RouterDecision a = new ClefIntentClassifier(none, "clef-2")
                .classify("el 456", "NONE", "NOTHING", NO_CANDIDATES, "(ninguno)", NO_HISTORY);
        RouterDecision b = new ClefIntentClassifier(forged, "clef-2")
                .classify("el 456", "NONE", "NOTHING", NO_CANDIDATES, "(ninguno)", NO_HISTORY);

        assertThat(a).isEqualTo(new RouterDecision("TRACKING", null, "NONE", "NONE", false));
        assertThat(b.orderId()).isNull();
    }

    @Test
    @DisplayName("Behind the router node the usual policies apply: a typed yes confirms only the pending order")
    void routerPoliciesStillApply() {
        FakeTransport transport = new FakeTransport(Map.of("intent", "CANCEL", "confirmation", "YES",
                "orderId", "201"));
        RouterNode node = new RouterNode(new ClefIntentClassifier(transport, "clef-2"),
                new ConversationHistoryProperties(null, null), FakeSafetyJudgeClient.disabledJudge());
        Map<String, Object> pending = Map.of(SupportState.USER_MESSAGE, "sí, cancela el 201",
                SupportState.INTENT, "CANCEL", SupportState.ORDER_ID, 200L, SupportState.AWAITING, "CANCEL_CONFIRM");

        Map<String, Object> updates = node.apply(new SupportState(new HashMap<>(pending)));

        assertThat(updates).containsEntry(SupportState.CONFIRMATION, "NONE");
    }

    @Test
    @DisplayName("An answer without intent is unparseable, so the router degrades to OTHER as with Gemini")
    void missingIntentIsAParsingError() {
        ClefIntentClassifier router = new ClefIntentClassifier(new FakeTransport(Map.of()), "clef-2");

        assertThatThrownBy(() -> router.classify("hola", "NONE", "NOTHING", NO_CANDIDATES, "(ninguno)", NO_HISTORY))
                .isInstanceOf(OutputParsingException.class);
    }

    @Test
    @DisplayName("A failed Cloudflare call is a model failure, the same path as a failed Gemini router")
    void transportFailureIsAModelFailure() {
        ClefTransport failing = (model, state, questions) -> {
            throw new ClefRouterException("Cloudflare answered HTTP 429");
        };
        ClefIntentClassifier router = new ClefIntentClassifier(failing, "clef-2");

        assertThatThrownBy(() -> router.classify("hola", "NONE", "NOTHING", NO_CANDIDATES, "(ninguno)", NO_HISTORY))
                .isInstanceOf(LangChain4jException.class);
    }
}
