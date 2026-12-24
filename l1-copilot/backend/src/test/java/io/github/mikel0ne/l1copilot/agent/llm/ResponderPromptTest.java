package io.github.mikel0ne.l1copilot.agent.llm;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ResponderPromptTest {

    @Test
    void theUserTurnCarriesEveryLabelledField() {
        AtomicReference<ChatRequest> sent = new AtomicReference<>();
        Responder responder = Responder.over(new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                sent.set(request);
                return ChatResponse.builder().aiMessage(AiMessage.from("vale")).build();
            }
        });

        String reply = responder.write(new ResponderInput("CANCEL", "CANCEL_CONFIRM", "Pedido {{#456}} \"pagado\"",
                "sí <b> & ñ",
                true, "#456 'Ratón' (PAID)", "USTED", false, "cliente: hola\nagente: dime\n"));

        assertThat(reply).isEqualTo("vale");
        assertThat(((UserMessage) sent.get().messages().get(1)).singleText()).isEqualTo("""
                TRATAMIENTO: USTED
                INTENT: CANCEL
                AWAITING: CANCEL_CONFIRM
                CARDS_SHOWN: true
                TENTATIVO: false
                PEDIDO_EN_FOCO: #456 'Ratón' (PAID)
                HISTORIAL_RECIENTE:
                cliente: hola
                agente: dime

                TOOL_RESULT: Pedido {{#456}} "pagado"
                MENSAJE DEL USUARIO: sí <b> & ñ
                """);
    }
}
