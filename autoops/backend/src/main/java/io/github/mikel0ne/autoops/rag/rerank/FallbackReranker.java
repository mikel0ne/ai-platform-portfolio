package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.Ranking;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.opentelemetry.api.trace.Span;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The first reranker that answers decides the whole order: scores of two rerankers are never compared. */
@Slf4j
@RequiredArgsConstructor
public class FallbackReranker {

    private final List<Reranker> rerankers;

    public Ranking rank(String question, List<DocChunk> chunks, Map<String, Double> known, String scorer) {
        RuntimeException failure = new IllegalStateException("no reranker");
        for (Reranker reranker : rerankers) {
            String name = reranker.name();
            long start = System.nanoTime();
            try {
                Map<String, Double> scores = scores(reranker, question, chunks,
                        reranker.probability() && name.equals(scorer) ? known : Map.of());
                List<DocChunk> ranked = chunks.stream()
                        .sorted(Comparator.comparing((DocChunk chunk) -> scores.get(chunk.contentId())).reversed()).toList();
                log.info("{} ordered {} chunks in {} ms", name, chunks.size(), (System.nanoTime() - start) / 1_000_000);
                Span.current().setAttribute(LangfuseAttributes.OBSERVATION_METADATA_PREFIX + "reranker", name);
                return reranker.probability() ? new Ranking(ranked, scores, name) : Ranking.unscored(ranked);
            } catch (RuntimeException e) {
                log.warn("{} failed after {} ms: {}", name, (System.nanoTime() - start) / 1_000_000, e.getClass().getSimpleName());
                failure = e;
            }
        }
        throw failure;
    }

    private static Map<String, Double> scores(Reranker reranker, String question, List<DocChunk> chunks, Map<String, Double> known) {
        Map<String, Double> scores = new HashMap<>();
        chunks.stream().map(DocChunk::contentId).filter(known::containsKey).forEach(id -> scores.put(id, known.get(id)));
        List<DocChunk> pending = chunks.stream().filter(chunk -> !known.containsKey(chunk.contentId())).toList();
        if (!pending.isEmpty()) {
            List<Double> fresh = reranker.score(question, pending);
            for (int i = 0; i < pending.size(); i++) {
                scores.put(pending.get(i).contentId(), fresh.get(i));
            }
        }
        return scores;
    }
}
