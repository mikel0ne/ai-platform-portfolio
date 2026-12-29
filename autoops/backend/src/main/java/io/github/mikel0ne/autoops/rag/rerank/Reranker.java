package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.autoops.rag.DocChunk;

import java.util.List;

/** Reads the question next to each chunk and scores it: one score per chunk, in the order given. */
public interface Reranker {

    List<Double> score(String question, List<DocChunk> chunks);

    /** Whether the score is a probability, which can be compared with the ones of another call and with a threshold. */
    default boolean probability() {
        return false;
    }

    default String name() {
        return getClass().getSimpleName();
    }
}
