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
    private final LangfuseTracing tracing;

    static final String NOT_COVERED = "La documentación interna no cubre esta consulta.";
    static final String NOT_COVERED_ENGLISH = "The internal documentation does not cover this question.";

    static final String NO_WRITER = "Ahora mismo no puedo redactar la respuesta. Estos son los documentos que ha encontrado la búsqueda, sin comprobar.";
    static final String NO_WRITER_ENGLISH = "I cannot write the answer right now. These are the documents the search found, unchecked.";

    public String compose(String query, RagResult rag) {
        // Abstaining is decided here, not by the writer: it never sees chunks the grader rejected.
        if (rag.confidence() == Confidence.NONE || rag.chunks().isEmpty()) {
            return QuestionLanguage.of(query) == QuestionLanguage.ENGLISH ? NOT_COVERED_ENGLISH : NOT_COVERED;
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
            String answer = Citations.resolve(chatModel.getObject().chat(prompt), base);
            tracing.output(span, answer);
            return answer;
        } catch (LangChain4jException e) {
            log.warn("Writing model unavailable, pointing at the documents found: {}", e.getClass().getSimpleName());
            tracing.fail(span, e);
            return QuestionLanguage.of(query) == QuestionLanguage.ENGLISH ? NO_WRITER_ENGLISH : NO_WRITER;
        } catch (RuntimeException e) {
            tracing.fail(span, e);
            throw e;
        } finally {
            span.end();
        }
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
