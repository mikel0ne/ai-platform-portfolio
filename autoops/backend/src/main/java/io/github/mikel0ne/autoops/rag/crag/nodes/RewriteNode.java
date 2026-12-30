package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.autoops.config.PromptTemplates;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@RequiredArgsConstructor
public class RewriteNode implements NodeAction<CragState> {

    private static final int LINES = 2;

    private final ChatModel chatModel;
    private final String promptTemplate;
    private final int kStep;
    private final int kMax;

    @Override
    public Map<String, Object> apply(CragState state) {
        String prompt = PromptTemplates.render(promptTemplate, Map.of(
                "original_query", state.query(),
                "current_query", state.currentQuery(),
                "missing", state.missingParts().isEmpty() ? state.query() : String.join("; ", state.missingParts()),
                "found", state.candidates().stream().map(chunk -> "- " + chunk.section()).collect(Collectors.joining("\n"))));
        List<String> searches = rewrite(prompt, state.searches());
        int widenedK = Math.min(state.k() + kStep, kMax);
        return Map.of(
                CragState.CURRENT_QUERY, searches.get(0),
                CragState.SEARCHES, searches,
                CragState.K, widenedK,
                CragState.ITERATIONS, state.iterations() + 1);
    }

    private List<String> rewrite(String prompt, List<String> current) {
        try {
            String rewritten = chatModel.chat(prompt);
            return rewritten == null || rewritten.isBlank() ? current
                    : rewritten.lines().map(String::strip).filter(line -> !line.isEmpty()).limit(LINES).toList();
        } catch (LangChain4jException e) {
            log.warn("Rewriting model unavailable, widening the same search: {}", e.getClass().getSimpleName());
            return current;
        }
    }
}
