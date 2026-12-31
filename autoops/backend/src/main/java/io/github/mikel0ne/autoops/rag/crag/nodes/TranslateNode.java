package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import io.github.mikel0ne.autoops.config.PromptTemplates;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.List;
import java.util.Map;

// The documentation mixes Spanish and English, and a question in one seldom finds what is written in the other.
@Slf4j
@RequiredArgsConstructor
public class TranslateNode implements NodeAction<CragState> {

    private final ChatModel chatModel;
    private final String promptTemplate;

    @Override
    public Map<String, Object> apply(CragState state) {
        String query = state.query();
        String translation = translate(PromptTemplates.render(promptTemplate, Map.of("query", query)));
        return translation.isEmpty() || translation.equalsIgnoreCase(query.strip())
                ? Map.of()
                : Map.of(CragState.SEARCHES, List.of(query, translation));
    }

    private String translate(String prompt) {
        try {
            String answer = chatModel.chat(prompt);
            return answer == null ? "" : answer.lines().map(String::strip).filter(line -> !line.isEmpty()).findFirst().orElse("");
        } catch (LangChain4jException e) {
            log.warn("Translating model unavailable, searching the question as asked: {}", e.getClass().getSimpleName());
            return "";
        }
    }
}
