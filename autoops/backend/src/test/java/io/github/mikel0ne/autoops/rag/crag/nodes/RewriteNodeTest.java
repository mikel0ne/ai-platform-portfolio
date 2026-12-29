package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RewriteNodeTest {

    @Test
    void a_model_that_answers_without_text_keeps_the_same_search() {
        ChatModel silent = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.builder().build()).build();
            }
        };
        var node = new RewriteNode(silent, "{{current_query}}", 3, 20);

        Map<String, Object> out = node.apply(new CragState(Map.of("query", "q", "currentQuery", "q", "k", 5)));

        assertThat(out).containsEntry("currentQuery", "q").containsEntry("iterations", 1);
    }
}
