package io.github.mikel0ne.autoops.rag.parts;

import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.autoops.config.PromptTemplates;
import io.github.mikel0ne.autoops.llm.decision.DecisionModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Tells apart the things a question asks for, before anything is searched: a decision model finds the questions that ask for several
 * and a chat model writes the parts. Whatever fails, the question stays whole.
 */
@Slf4j
@RequiredArgsConstructor
public class QuestionSplitter {

    static final int MAX_PARTS = 3;
    private static final int MAX_WRITTEN = 5;

    private final DecisionModel decisions;
    private final Supplier<ChatModel> splitModel;
    private final String promptTemplate;
    private final QuestionPartsProperties properties;

    public List<String> parts(String question) {
        try {
            return asksSeveral(question) ? atMost(written(question)) : List.of(question);
        } catch (RuntimeException e) {
            log.warn("Decision model unavailable to look for several questions in one: {}", e.getClass().getSimpleName());
            return List.of(question);
        }
    }

    // The wording is the measured one: changing it voids the numbers of ADR-020.
    private boolean asksSeveral(String question) {
        return decisions.available() && decisions.decide("question-parts", "PREGUNTA:\n" + question + "\n", Map.of("kind", DecisionModel.choice("¿Cómo es esta PREGUNTA?",
                "SINGLE", "clara y pide una sola cosa",
                "SEVERAL", "pide dos o más cosas que se contestan por separado",
                "CONFUSING", "pide una sola cosa, pero hay que adivinar de qué habla: abreviada, con erratas o sin el nombre de las cosas")))
                .probability("kind", "SEVERAL") >= properties.minSeveral();
    }

    private List<String> written(String question) {
        try {
            String answer = splitModel.get().chat(PromptTemplates.render(promptTemplate, Map.of("query", question)));
            List<String> lines = answer == null ? List.of() : Arrays.stream(answer.split("\\R")).map(String::strip).filter(line -> !line.isEmpty()).distinct().toList();
            // More lines than anybody asks for at once are the model talking, not parts.
            return lines.size() > 1 && lines.size() <= MAX_WRITTEN ? lines : List.of(question);
        } catch (LangChain4jException e) {
            log.warn("Splitting model unavailable, searching the question whole: {}", e.getClass().getSimpleName());
            return List.of(question);
        }
    }

    // Each part costs a whole search, so what exceeds the limit shares the last one instead of being dropped.
    private static List<String> atMost(List<String> parts) {
        if (parts.size() <= MAX_PARTS) {
            return parts;
        }
        List<String> first = parts.subList(0, MAX_PARTS - 1);
        return IntStream.range(0, MAX_PARTS).mapToObj(i -> i < first.size() ? first.get(i) : String.join(" ", parts.subList(first.size(), parts.size()))).toList();
    }
}
