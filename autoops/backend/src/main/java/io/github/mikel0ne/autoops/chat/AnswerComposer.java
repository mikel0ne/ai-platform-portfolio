package io.github.mikel0ne.autoops.chat;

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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class AnswerComposer {

    private final ObjectProvider<ChatModel> chatModel;
    private final PromptLoader prompts;
    private final LangfuseTracing tracing;

    static final String NOT_COVERED = "La documentación interna no cubre esta consulta.";

    public String compose(String query, RagResult rag) {
        // Abstaining is decided here, not by the writer: it never sees chunks the grader rejected.
        if (rag.confidence() == Confidence.NONE || rag.chunks().isEmpty()) {
            return NOT_COVERED;
        }
        List<DocChunk> base = rag.chunks();
        Span span = tracing.child("compose", LangfuseAttributes.TYPE_CHAIN);
        tracing.input(span, query);
        try (Scope ignored = span.makeCurrent()) {
            String context = base.stream().map(AnswerComposer::formatChunk).collect(Collectors.joining("\n\n"));
            String prompt = PromptTemplates.render(prompts.load("chat_answer.txt"), Map.of(
                    "warning", warning(rag.confidence()),
                    "query", query,
                    "context", context));
            String answer = chatModel.getObject().chat(prompt).trim();
            tracing.output(span, answer);
            return answer;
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

    private static String formatChunk(DocChunk c) {
        String title = c.title() == null || c.title().isBlank() ? c.source() : c.title();
        String header = "[" + title + " · " + c.section() + "]";
        if (c.url() != null && !c.url().isBlank()) {
            header += " (" + c.url() + ")";
        }
        return header + "\n" + c.text();
    }
}
