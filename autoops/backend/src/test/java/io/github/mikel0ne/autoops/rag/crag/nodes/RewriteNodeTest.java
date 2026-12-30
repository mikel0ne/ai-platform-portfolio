package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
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

        assertThat(out).containsEntry("currentQuery", "q").containsEntry("searches", List.of("q")).containsEntry("iterations", 1);
    }

    @Test
    void reads_the_two_lines_of_the_rewrite_after_showing_the_model_the_sections_already_read() {
        List<String> prompts = new ArrayList<>();
        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                prompts.add(((UserMessage) request.messages().get(0)).singleText());
                return ChatResponse.builder().aiMessage(AiMessage.from("en español\r\n\r\n in English \n")).build();
            }
        };
        var node = new RewriteNode(model, "{{found}}", 3, 20);
        List<DocChunk> read = List.of(chunk("Uno"), chunk("Dos"));

        Map<String, Object> out = node.apply(new CragState(Map.of("query", "q", "candidates", read)));

        assertThat(prompts).containsExactly("- Uno\n- Dos");
        assertThat(out).containsEntry("currentQuery", "en español").containsEntry("searches", List.of("en español", "in English"));
    }

    private static DocChunk chunk(String section) {
        return new DocChunk("text", "Title", "doc.md", section, "", "test", 0.5, "", 0, 0);
    }
}
