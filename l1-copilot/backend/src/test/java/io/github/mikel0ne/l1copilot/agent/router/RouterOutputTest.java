package io.github.mikel0ne.l1copilot.agent.router;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.l1copilot.agent.Awaiting;
import io.github.mikel0ne.l1copilot.agent.Confirmation;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RouterOutputTest {

    @Test
    @DisplayName("Raw line breaks inside a value (seen in the cluster on 2026-12-24) do not lose the decision")
    void rawLineBreaksInsideAValue() {
        RouterDecision decision = classify("""
                ```json
                {
                "intent": "SUPPORT

                ",
                "orderId": 123,
                "confirmation": "

                NONE",
                "navigation": "NONE",
                "orderRelated": true
                }
                ```""");

        assertThat(Intent.fromLlm(decision.intent())).isEqualTo(Intent.SUPPORT);
        assertThat(Confirmation.fromState(decision.confirmation())).isEqualTo(Confirmation.NONE);
        assertThat(decision.orderId()).isEqualTo(123L);
        assertThat(decision.orderRelated()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"lo siento, no puedo ayudar", "{ esto no es json"})
    @DisplayName("What is not JSON is still a parsing failure, which the router degrades to OTHER")
    void notJson(String output) {
        assertThatThrownBy(() -> classify(output)).isInstanceOf(OutputParsingException.class);
    }

    @Test
    @DisplayName("An answer without text is a parsing failure too")
    void noText() {
        ChatModel silent = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.builder().build()).build();
            }
        };

        assertThatThrownBy(() -> classify(silent)).isInstanceOf(OutputParsingException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"intent\": null}", "{\"intent\": \" \"}"})
    @DisplayName("A decision without an intent is no decision: it must not leave the previous intent standing")
    void noIntent(String output) {
        assertThatThrownBy(() -> classify(output)).isInstanceOf(OutputParsingException.class);
    }

    @Test
    @DisplayName("Order 0 means no order")
    void orderZeroIsNoOrder() {
        assertThat(classify("{\"intent\": \"OTHER\", \"orderId\": 0}").orderId()).isNull();
        assertThat(classify("{\"intent\": \"CANCEL\", \"orderId\": 7}").orderId()).isEqualTo(7L);
    }

    @ParameterizedTest
    @CsvSource({"CANCEL_CONFIRM,YES|NO|NONE", "RETURN_CONFIRM,YES|NO|NONE", "TICKET_INFO,NO|NONE", "ORDER_CHOICE,NONE", "NOTHING,NONE"})
    @DisplayName("Only a state that asked for a confirmation lets the model answer YES")
    void confirmationsByState(Awaiting awaiting, String allowed) {
        RouterOutputContract contract = RouterOutputContract.of(new IntentPromptAssembler.Shape(awaiting, false, true));

        assertThat(contract.confirmations()).containsExactly(allowed.split("\\|"));
        assertThat(contract.inWords()).contains("\"confirmation\": (type: enum, must be one of " + contract.confirmations());
    }

    @Test
    @DisplayName("Gemini receives the allowed values as a response schema, not only in words")
    void theSchemaReachesGemini() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer gemini = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gemini.createContext("/", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] answer = """
                    {"candidates": [{"content": {"parts": [{"text": "{\\"intent\\": \\"OTHER\\"}"}]}, "finishReason": "STOP"}],
                     "usageMetadata": {"promptTokenCount": 1, "candidatesTokenCount": 1, "totalTokenCount": 2}}"""
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        gemini.start();
        try {
            RouterDecision decision = classify(GoogleAiGeminiChatModel.builder().apiKey("test").modelName("gemini-test")
                    .baseUrl("http://127.0.0.1:" + gemini.getAddress().getPort()).build());

            assertThat(decision.intent()).isEqualTo("OTHER");
            JsonNode config = new JsonMapper().readTree(bodies.get(0)).get("generationConfig");
            assertThat(config.get("responseMimeType").asString()).isEqualTo("application/json");
            assertThat(config.toString()).contains("\"enum\":[\"TRACKING\",\"CANCEL\",\"RETURN\",\"SUPPORT\",\"TICKETS\",\"FAQ\",\"CHATTY\",\"OTHER\"]",
                    "\"enum\":[\"NONE\"]");
        } finally {
            gemini.stop(0);
        }
    }

    private static RouterDecision classify(String output) {
        return classify(new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.from(output)).build();
            }
        });
    }

    private static RouterDecision classify(ChatModel model) {
        return new GeminiIntentClassifier(model, new IntentPromptAssembler())
                .classify("hola", "NONE", "NOTHING", "(ninguno)", "(ninguno)", "");
    }
}
