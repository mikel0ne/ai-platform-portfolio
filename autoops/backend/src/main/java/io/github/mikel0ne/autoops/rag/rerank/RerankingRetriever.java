package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.Ranking;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;

/** The reranker decides the order of what the search found. When it fails, the order of the search stands. */
@Slf4j
@RequiredArgsConstructor
public class RerankingRetriever implements DocRetriever {

    private final DocRetriever search;
    private final FallbackReranker reranker;
    private final LangfuseTracing tracing;

    @Override
    public List<DocChunk> candidates(String query, int limit) {
        return search.candidates(query, limit);
    }

    @Override
    public Ranking rank(String question, List<DocChunk> chunks, Map<String, Double> known, String scorer) {
        if (chunks.size() < 2) {
            return Ranking.unscored(chunks);
        }
        Span span = tracing.child("rerank", LangfuseAttributes.TYPE_RETRIEVER);
        try (Scope ignored = span.makeCurrent()) {
            Ranking ranked = reranker.rank(question, chunks, known, scorer);
            tracing.output(span, ranked.chunks().stream().map(DocChunk::section).toList().toString());
            return ranked;
        } catch (RuntimeException e) {
            log.warn("No reranker available, keeping the order of the search: {}", e.getClass().getSimpleName());
            tracing.fail(span, e);
            return Ranking.unscored(chunks);
        } finally {
            span.end();
        }
    }

    @Override
    public List<DocChunk> fullSection(String docId, String section) {
        return search.fullSection(docId, section);
    }

    @Override
    public List<DocChunk> neighboursInSection(String docId, String section, int order, int radius) {
        return search.neighboursInSection(docId, section, order, radius);
    }
}
