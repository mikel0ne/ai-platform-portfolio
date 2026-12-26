package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.autoops.rag.DocChunk;

import java.util.List;

/** Reads the question next to each chunk and returns the same chunks, best first. */
public interface Reranker {

    List<DocChunk> rank(String question, List<DocChunk> chunks);

    default String name() {
        return getClass().getSimpleName();
    }
}
