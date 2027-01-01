package io.github.mikel0ne.autoops.chat;

import io.github.mikel0ne.autoops.llm.decision.GeminiDecisionClient;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.opentelemetry.api.trace.Span;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Asks a decision model, in one call, whether the written answer comes from the passages the writer read and whether it answers
 * the question; a second model, with a smaller quota, only settles what the first one doubts. It never touches the answer.
 */
@Slf4j
@RequiredArgsConstructor
class AnswerJudge {

    // The wording of both questions is the measured one: changing it voids the numbers of ADR-018.
    private static final Map<String, Object> QUESTIONS = Map.of(
            "support", choice("¿Todo lo que afirma la RESPUESTA sale de los FRAGMENTOS? Valen una paráfrasis fiel, una traducción y "
                    + "aplicar al caso preguntado una regla general de los fragmentos. Citar la fuente o decir que la "
                    + "documentación no lo cubre no son afirmaciones.", supportCriteria()),
            "answers", choice("Quien hizo la PREGUNTA solo lee la RESPUESTA. ¿Le resuelve lo que quería? No juzgues si es verdad.",
                    answersCriteria()));

    private final Judge first;
    private final Judge second;
    private final AnswerJudgeProperties.Band supportDoubt;
    private final AnswerJudgeProperties.Band answersDoubt;
    private final LangfuseTracing tracing;

    /** Without a client the model counts as unavailable. */
    record Judge(GeminiDecisionClient client, AnswerJudgeProperties.Model model) {

        private Optional<Doubt> doubt(Scores scores) {
            return doubt(scores, true, true);
        }

        private Optional<Doubt> doubt(Scores scores, boolean judgeSupport, boolean judgeAnswers) {
            if (judgeSupport && scores.supported() < model.minSupport()) {
                return Optional.of(Doubt.UNSUPPORTED);
            }
            return judgeAnswers && scores.answers() < model.minAnswers() ? Optional.of(Doubt.UNANSWERED) : Optional.empty();
        }
    }

    private record Scores(double supported, double answers) {
    }

    /** Empty unless a model doubts the answer; unsupported wins over unanswered. When no model answers, the answer keeps its confidence. */
    Optional<Doubt> doubt(String query, List<DocChunk> chunks, String answer) {
        String input = input(query, chunks, answer);
        Optional<Scores> scores = ask(first, input);
        return scores.isPresent() ? settle(scores.get(), input) : ask(second, input).flatMap(second::doubt);
    }

    private Optional<Doubt> settle(Scores scores, String input) {
        if (scores.supported() < supportDoubt.from()) {
            return Optional.of(Doubt.UNSUPPORTED);
        }
        if (scores.answers() < answersDoubt.from()) {
            return Optional.of(Doubt.UNANSWERED);
        }
        boolean doubtsSupport = scores.supported() < supportDoubt.to();
        boolean doubtsAnswers = scores.answers() < answersDoubt.to();
        if (!doubtsSupport && !doubtsAnswers) {
            return Optional.empty();
        }
        return ask(second, input).map(settled -> second.doubt(settled, doubtsSupport, doubtsAnswers)).orElseGet(() -> first.doubt(scores));
    }

    private Optional<Scores> ask(Judge judge, String input) {
        if (judge.client() == null) {
            return Optional.empty();
        }
        Span span = tracing.child("answer-judge", LangfuseAttributes.TYPE_GENERATION);
        span.setAttribute(LangfuseAttributes.MODEL_NAME, judge.model().name());
        try {
            tracing.input(span, input);
            GeminiDecisionClient.Decisions decisions = judge.client().decide(input, QUESTIONS);
            Scores scores = new Scores(decisions.probability("support", "SUPPORTED"), decisions.probability("answers", "YES"));
            tracing.output(span, "supported=" + scores.supported() + " answers=" + scores.answers());
            return Optional.of(scores);
        } catch (RuntimeException e) {
            tracing.fail(span, e);
            log.warn("Answer judge {} unavailable: {}", judge.model().name(), e.getClass().getSimpleName());
            return Optional.empty();
        } finally {
            span.end();
        }
    }

    private static String input(String query, List<DocChunk> chunks, String answer) {
        String passages = IntStream.range(0, chunks.size()).mapToObj(i -> passage(i + 1, chunks.get(i))).collect(Collectors.joining("\n\n"));
        return "PREGUNTA:\n" + query + "\n\nFRAGMENTOS:\n" + passages + "\n\nRESPUESTA QUE SE EVALÚA:\n" + answer + "\n";
    }

    private static String passage(int number, DocChunk chunk) {
        return "[" + number + "] (" + chunk.source() + " · " + chunk.section() + ")\n" + chunk.text();
    }

    private static Map<String, Object> choice(String instructions, Map<String, String> criteria) {
        return Map.of("type", "choice", "instructions", instructions, "criteria", criteria);
    }

    private static Map<String, String> supportCriteria() {
        Map<String, String> criteria = new LinkedHashMap<>();
        criteria.put("SUPPORTED", "todos los datos, cifras, nombres y comandos están en los fragmentos, referidos a lo mismo, o se deducen "
                    + "directamente de ellos");
        criteria.put("UNSUPPORTED", "algún dato, cifra, nombre, comando o condición no está, está cambiado, los contradice, o los fragmentos "
                    + "lo dicen de otra cosa");
        return criteria;
    }

    private static Map<String, String> answersCriteria() {
        Map<String, String> criteria = new LinkedHashMap<>();
        criteria.put("YES", "sí: se queda con el dato, con la corrección de lo que daba por supuesto o con los pasos para hacer lo que ordenaba");
        criteria.put("PARTIAL", "a medias: de las varias cosas que pedía le falta alguna");
        criteria.put("NO", "no: sigue sin saberlo, porque la respuesta solo dice que no consta, se queda en generalidades, trata otro asunto "
                + "o afirma haber hecho una acción");
        return criteria;
    }
}
