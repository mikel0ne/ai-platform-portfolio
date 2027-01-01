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
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Asks a decision model whether the written answer comes from the passages the writer read. It never touches the answer. */
@Slf4j
@RequiredArgsConstructor
class SupportJudge {

    // The wording of the request is the measured one: changing it voids the numbers of ADR-018.
    private static final Map<String, Object> QUESTIONS = Map.of("support", Map.of("type", "choice",
            "instructions", "¿Todo lo que afirma la RESPUESTA sale de los FRAGMENTOS? Valen una paráfrasis fiel, una traducción y "
                    + "aplicar al caso preguntado una regla general de los fragmentos. Citar la fuente o decir que la "
                    + "documentación no lo cubre no son afirmaciones.",
            "criteria", criteria()));

    private final GeminiDecisionClient client;
    private final SupportJudgeProperties properties;
    private final LangfuseTracing tracing;

    /** False only when the model says so: without a client, or when the call fails, the answer keeps its confidence. */
    boolean unsupported(String query, List<DocChunk> chunks, String answer) {
        if (client == null) {
            return false;
        }
        Span span = tracing.child("support-judge", LangfuseAttributes.TYPE_GENERATION);
        span.setAttribute(LangfuseAttributes.MODEL_NAME, properties.model());
        try {
            String input = input(query, chunks, answer);
            tracing.input(span, input);
            double supported = client.decide(input, QUESTIONS).probability("support", "SUPPORTED");
            tracing.output(span, String.valueOf(supported));
            return supported < properties.minSupport();
        } catch (RuntimeException e) {
            log.warn("Support judge unavailable, keeping the confidence of the search: {}", e.getClass().getSimpleName());
            tracing.fail(span, e);
            return false;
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

    private static Map<String, String> criteria() {
        Map<String, String> criteria = new LinkedHashMap<>();
        criteria.put("SUPPORTED", "todos los datos, cifras, nombres y comandos están en los fragmentos, referidos a lo mismo, o se deducen "
                    + "directamente de ellos");
        criteria.put("UNSUPPORTED", "algún dato, cifra, nombre, comando o condición no está, está cambiado, los contradice, o los fragmentos "
                    + "lo dicen de otra cosa");
        return criteria;
    }
}
