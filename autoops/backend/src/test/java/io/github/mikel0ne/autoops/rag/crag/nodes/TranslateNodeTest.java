package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.data.message.AiMessage;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TranslateNodeTest {

    private final CragState state = new CragState(Map.of(CragState.QUERY, "¿qué puerto usa?"));

    private static ChatModel answering(String answer) {
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.from(answer)).build();
            }
        };
    }

    @Test
    void searches_the_question_and_the_first_line_of_its_translation() {
        var node = new TranslateNode(answering("\nwhich port does it use?\nnotes"), "Translate {{query}}");

        assertThat(node.apply(state)).containsExactly(Map.entry(CragState.SEARCHES, List.of("¿qué puerto usa?", "which port does it use?")));
    }

    @Test
    void searches_only_the_question_without_a_translation() {
        ChatModel down = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                throw new RateLimitException("quota exceeded");
            }
        };

        assertThat(new TranslateNode(down, "Translate {{query}}").apply(state)).isEmpty();
        assertThat(new TranslateNode(answering("  "), "Translate {{query}}").apply(state)).isEmpty();
    }
}
