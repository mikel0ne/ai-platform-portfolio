package io.github.mikel0ne.l1copilot.agent.router;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.l1copilot.agent.Confirmation;
import io.github.mikel0ne.l1copilot.agent.Intent;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    private static RouterDecision classify(String output) {
        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.from(output)).build();
            }
        };
        return new GeminiIntentClassifier(model, new IntentPromptAssembler())
                .classify("hola", "NONE", "NOTHING", "(ninguno)", "(ninguno)", "");
    }
}
