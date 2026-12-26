package io.github.mikel0ne.autoops.rag;

import java.util.List;

public interface DocRetriever {

    // Search without the reranker: callers fuse several lists and rerank the result once.
    List<DocChunk> candidates(String query, int limit);

    default List<DocChunk> rerank(String question, List<DocChunk> chunks, int k) {
        return chunks.stream().limit(k).toList();
    }

    List<DocChunk> fullSection(String docId, String section);

    List<DocChunk> neighboursInSection(String docId, String section, int order, int radius);
}
