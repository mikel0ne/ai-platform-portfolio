package io.github.mikel0ne.platform.commons.json;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ControlCharTolerantChatModelTest {

    private static String through(String answer) {
        return new ControlCharTolerantChatModel(answering(answer)).chat("x");
    }

    private static ChatModel answering(String answer) {
        return new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.from(answer)).build();
            }
        };
    }

    @Test
    void escapes_raw_line_breaks_inside_strings_and_keeps_those_between_fields() {
        assertThat(through("{\n\"reason\": \"one\ntwo\ttabs \\\"quoted\\\"\"\n}")).isEqualTo("{\n\"reason\": \"one\\ntwo\\ttabs \\\"quoted\\\"\"\n}");
    }

    @Test
    void joins_a_token_split_by_line_breaks() {
        String split = "{\"index\n\n\": 1, \"verdict\": \"INSUFFIC\n\nIENT\"}";

        assertThat(ControlCharTolerantChatModel.joining(answering(split)).chat("x")).isEqualTo("{\"index\": 1, \"verdict\": \"INSUFFICIENT\"}");
    }

    @Test
    void drops_what_the_model_writes_around_the_object() {
        assertThat(through("```json\n{\"a\": 1}\n```")).isEqualTo("{\"a\": 1}");
    }

    @Test
    void leaves_an_answer_without_json_as_it_is() {
        assertThat(through("no\npuedo")).isEqualTo("no\npuedo");
    }
}
