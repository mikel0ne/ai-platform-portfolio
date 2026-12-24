package io.github.mikel0ne.autoops.rag;

import java.util.List;

public interface DocRetriever {

    List<DocChunk> retrieve(String query, int k);

    // Search without the reranker, for callers that fuse several lists and rerank the result once.
    default List<DocChunk> candidates(String query, int limit) {
        return retrieve(query, limit);
    }

    default List<DocChunk> rerank(String question, List<DocChunk> chunks, int k) {
        return chunks.stream().limit(k).toList();
    }

    List<DocChunk> fullSection(String docId, String section);

    List<DocChunk> neighboursInSection(String docId, String section, int order, int radius);
}
