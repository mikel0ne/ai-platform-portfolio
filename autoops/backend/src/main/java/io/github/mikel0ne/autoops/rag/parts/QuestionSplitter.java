package io.github.mikel0ne.autoops.rag.parts;

import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.autoops.config.PromptTemplates;
import io.github.mikel0ne.autoops.llm.decision.DecisionModel;
import io.github.mikel0ne.autoops.llm.decision.GeminiDecisionClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Tells apart the things a question asks for, before anything is searched. Code cuts the obvious ones, a decision model finds the
 * rest, and a chat model writes the parts only when the cut ones would not be understood alone. Whatever fails, the question stays whole.
 */
@Slf4j
@RequiredArgsConstructor
public class QuestionSplitter {

    static final int MAX_PARTS = 3;
    private static final int MAX_WRITTEN = 5;
    private static final int MIN_WORDS = 3;
    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;
    private static final Pattern NEXT_QUESTION = Pattern.compile("(?<=\\?)\\s+");
    private static final Pattern AND_ANOTHER = Pattern.compile("[,;]?\\s+y\\s+(?=(?:de paso,?\\s*)?¿?(?:en |de |con |a |para |por |desde |hasta |cada )?"
            + "(?:qu[eé]|c[oó]mo|cu[aá]l(?:es)?|cu[aá]nt[oa]s?|cu[aá]ndo|d[oó]nde|qui[eé]n(?:es)?|por qu[eé])\\b)", FLAGS);

    private final DecisionModel decisions;
    private final Supplier<ChatModel> splitModel;
    private final String promptTemplate;
    private final QuestionPartsProperties properties;

    public List<String> parts(String question) {
        List<String> cut = cut(question);
        try {
            if (cut.size() > 1 ? standalone(question, cut) : !asksSeveral(question)) {
                return cut.size() > 1 ? atMost(cut) : List.of(question);
            }
        } catch (RuntimeException e) {
            log.warn("Decision model unavailable to look for several questions in one: {}", e.getClass().getSimpleName());
            if (cut.size() < 2) {
                return List.of(question);
            }
        }
        return atMost(written(question));
    }

    private static List<String> cut(String question) {
        return NEXT_QUESTION.splitAsStream(question.strip()).flatMap(AND_ANOTHER::splitAsStream).map(String::strip)
                .filter(part -> !part.isEmpty()).toList();
    }

    private boolean standalone(String question, List<String> cut) {
        if (!decisions.available() || cut.stream().anyMatch(part -> part.split("\\s+").length < MIN_WORDS)) {
            return false;
        }
        Map<String, Object> asked = new LinkedHashMap<>();
        IntStream.range(0, cut.size()).forEach(i -> asked.put("needs" + i, DecisionModel.choice(
                "La PREGUNTA se ha cortado en trozos y uno es: «" + cut.get(i) + "». Para buscar su respuesta, ¿hace falta algo dicho en los otros trozos?",
                "YES", "sí: sin ellos no se sabe de qué o de quién habla",
                "NO", "no: se entiende y se puede buscar tal cual")));
        GeminiDecisionClient.Decisions answers = ask(question, asked);
        return asked.keySet().stream().allMatch(id -> answers.probability(id, "YES") <= properties.maxDependent());
    }

    // The wording is the measured one: changing it voids the numbers of ADR-020.
    private boolean asksSeveral(String question) {
        return decisions.available() && ask(question, Map.of("kind", DecisionModel.choice("¿Cómo es esta PREGUNTA?",
                "SINGLE", "clara y pide una sola cosa",
                "SEVERAL", "pide dos o más cosas que se contestan por separado",
                "CONFUSING", "pide una sola cosa, pero hay que adivinar de qué habla: abreviada, con erratas o sin el nombre de las cosas")))
                .probability("kind", "SEVERAL") >= properties.minSeveral();
    }

    private GeminiDecisionClient.Decisions ask(String question, Map<String, Object> questions) {
        return decisions.decide("question-parts", "PREGUNTA:\n" + question + "\n", questions);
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
