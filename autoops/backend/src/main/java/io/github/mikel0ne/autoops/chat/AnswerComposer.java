package io.github.mikel0ne.autoops.chat;

import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.model.chat.ChatModel;
import io.github.mikel0ne.autoops.config.PromptLoader;
import io.github.mikel0ne.autoops.config.PromptTemplates;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.Confidence;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.RagResult;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Slf4j
@Component
@RequiredArgsConstructor
public class AnswerComposer {

    private final ObjectProvider<ChatModel> chatModel;
    private final PromptLoader prompts;
    private final AnswerJudge answerJudge;
    private final LangfuseTracing tracing;

    static final String NOT_COVERED = "La documentación interna no cubre esta consulta.";

    static final String UNAVAILABLE = "Ahora mismo no puedo responder: el servicio de IA no responde o ha agotado su cuota. Inténtalo de nuevo más tarde.";

    /**
     * The confidence is the final one: what the search found, lowered when the text cites none of it or states something the
     * passages do not say or may not answer the question. The sources are the cited ones, in the order of their footnotes. None means the documentation has no
     * answer, whether the grader or the writer says so; a null confidence means the models did not answer. Neither lists anything.
     * The doubt is set only when the judge is the one that lowered the confidence.
     */
    public record Answer(String text, Confidence confidence, List<DocChunk> sources, boolean cited, Doubt doubt) {
    }

    public Answer compose(String query, RagResult rag) {
        if (rag.unjudged()) {
            return unavailable();
        }
        // Abstaining is decided here, not by the writer: it never sees chunks the grader rejected.
        if (rag.confidence() == Confidence.NONE || rag.chunks().isEmpty()) {
            return notCovered();
        }
        List<DocChunk> base = rag.chunks();
        Span span = tracing.child("compose", LangfuseAttributes.TYPE_CHAIN);
        tracing.input(span, query);
        try (Scope ignored = span.makeCurrent()) {
            String context = IntStream.range(0, base.size()).mapToObj(i -> formatChunk(i + 1, base.get(i)))
                    .collect(Collectors.joining("\n\n"));
            String prompt = PromptTemplates.render(prompts.load("chat_answer.txt"), Map.of(
                    "warning", warning(rag.confidence()),
                    "query", query,
                    "context", context));
            String written = chatModel.getObject().chat(prompt);
            if (written == null || written.isBlank()) {
                log.warn("Writing model answered without text");
                return unavailable();
            }
            Citations.Resolved answer = Citations.resolve(written, base);
            if (answer.declined()) {
                Answer declined = answer.text().isEmpty() ? notCovered() : new Answer(answer.text(), Confidence.NONE, List.of(), false, null);
                tracing.output(span, declined.text());
                return declined;
            }
            tracing.output(span, answer.text());
            // An uncited text shows no sources: listing them would present it as backed by them.
            boolean cited = !answer.sources().isEmpty();
            // The judge cannot lower a confidence that is already low.
            Doubt doubt = cited && rag.confidence() != Confidence.LOW
                    ? answerJudge.doubt(query, rag.parts(), rag.chunks(), Citations.withoutNumbers(written)).orElse(null) : null;
            Confidence confidence = cited && doubt == null ? rag.confidence() : Confidence.LOW;
            return new Answer(answer.text(), confidence, answer.sources(), cited, doubt);
        } catch (LangChain4jException e) {
            log.warn("Writing model unavailable: {}", e.getClass().getSimpleName());
            tracing.fail(span, e);
            return unavailable();
        } catch (RuntimeException e) {
            tracing.fail(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    private static Answer unavailable() {
        return new Answer(UNAVAILABLE, null, List.of(), false, null);
    }

    private static Answer notCovered() {
        return new Answer(NOT_COVERED, Confidence.NONE, List.of(), false, null);
    }

    private static String warning(Confidence confidence) {
        return switch (confidence) {
            case MEDIUM -> """
                    - AVISO: la información recuperada solo cubre una parte de la pregunta. Responde con lo \
                    que sí está cubierto y señala explícitamente qué parte no has podido confirmar con la \
                    documentación.
                    """;
            case LOW -> """
                    - AVISO: la información recuperada es solo tangencial, no se ha confirmado como respuesta \
                    directa. Indica claramente, al PRINCIPIO y al FINAL de tu respuesta, que la información \
                    no se ha catalogado como buena y debe tomarse con cautela.
                    """;
            case HIGH, NONE -> "";
        };
    }

    // The path tells the project: two documents of different projects can share title and section.
    private static String formatChunk(int number, DocChunk c) {
        return "[" + number + "] " + c.source() + " · " + c.section() + "\n" + c.text();
    }
}
