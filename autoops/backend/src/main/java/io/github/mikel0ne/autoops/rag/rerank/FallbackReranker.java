package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.opentelemetry.api.trace.Span;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/** The first reranker that answers decides the order. */
@Slf4j
@RequiredArgsConstructor
class FallbackReranker implements Reranker {

    private final List<Reranker> rerankers;

    @Override
    public List<DocChunk> rank(String question, List<DocChunk> chunks) {
        RuntimeException failure = new IllegalStateException("no reranker");
        for (Reranker reranker : rerankers) {
            String name = reranker.getClass().getSimpleName();
            long start = System.nanoTime();
            try {
                List<DocChunk> ranked = reranker.rank(question, chunks);
                log.info("{} ordered {} chunks in {} ms", name, chunks.size(), (System.nanoTime() - start) / 1_000_000);
                Span.current().setAttribute(LangfuseAttributes.OBSERVATION_METADATA_PREFIX + "reranker", name);
                return ranked;
            } catch (RuntimeException e) {
                log.warn("{} failed after {} ms: {}", name, (System.nanoTime() - start) / 1_000_000, e.getClass().getSimpleName());
                failure = e;
            }
        }
        throw failure;
    }
}
