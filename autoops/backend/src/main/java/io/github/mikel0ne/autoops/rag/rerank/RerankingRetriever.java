package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/** The reranker decides the order of what the search found. When it fails, the order of the search stands. */
@Slf4j
@RequiredArgsConstructor
public class RerankingRetriever implements DocRetriever {

    private final DocRetriever search;
    private final Reranker reranker;
    private final LangfuseTracing tracing;

    @Override
    public List<DocChunk> candidates(String query, int limit) {
        return search.candidates(query, limit);
    }

    @Override
    public List<DocChunk> rerank(String question, List<DocChunk> chunks, int k) {
        if (chunks.size() < 2) {
            return first(chunks, k);
        }
        Span span = tracing.child("rerank", LangfuseAttributes.TYPE_RETRIEVER);
        try (Scope ignored = span.makeCurrent()) {
            List<DocChunk> ranked = first(reranker.rank(question, chunks), k);
            tracing.output(span, ranked.stream().map(DocChunk::section).toList().toString());
            return ranked;
        } catch (RuntimeException e) {
            log.warn("No reranker available, keeping the order of the search: {}", e.getClass().getSimpleName());
            tracing.fail(span, e);
            return first(chunks, k);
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

    private static List<DocChunk> first(List<DocChunk> chunks, int k) {
        return chunks.stream().limit(k).toList();
    }
}
