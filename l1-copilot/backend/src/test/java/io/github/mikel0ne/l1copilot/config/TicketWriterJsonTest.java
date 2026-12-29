package io.github.mikel0ne.l1copilot.config;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.l1copilot.agent.llm.TicketWriter.TicketDraft;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TicketWriterJsonTest {

    // Raw answer of a real turn: the line breaks inside "subject" are not escaped.
    private static final String ANSWER = "{\n\"subject\": \"Teclado recibido\n\n con teclas rotas\",\n"
            + "\"description\": \"El cliente indica que las teclas E y R llegaron arrancadas.\"\n}";

    @Test
    void draftsFromJsonWithUnescapedLineBreaks() {
        TicketDraft draft = draftAnswering(ANSWER);

        assertThat(draft.subject()).startsWith("Teclado recibido").endsWith("con teclas rotas");
        assertThat(draft.description()).contains("teclas E y R");
        assertThat(draft.problemDescribed()).isNull();
    }

    @Test
    void readsWhetherTheProblemIsDescribed() {
        TicketDraft draft = draftAnswering("{\"subject\": \"a\", \"description\": \"b\", \"problemDescribed\": false}");

        assertThat(draft.problemDescribed()).isFalse();
    }

    private static TicketDraft draftAnswering(String answer) {
        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.from(answer)).build();
            }
        };
        return new AgentConfig().ticketWriter(model).draft("las teclas vienen arrancadas");
    }
}
