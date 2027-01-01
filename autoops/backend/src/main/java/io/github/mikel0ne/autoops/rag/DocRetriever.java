package io.github.mikel0ne.autoops.rag;

import java.util.List;
import java.util.Map;

public interface DocRetriever {

    // Search without the reranker: callers fuse several lists and rerank the result once.
    List<DocChunk> candidates(String query, int limit);

    // The known scores, by chunk id, belong to this same question: the scorer that gave them does not score those chunks again.
    default Ranking rank(String question, List<DocChunk> chunks, Map<String, Double> known, String scorer) {
        return Ranking.unscored(chunks);
    }

    default List<DocChunk> rerank(String question, List<DocChunk> chunks, int k) {
        return rank(question, chunks, Map.of(), null).chunks().stream().limit(k).toList();
    }

    List<DocChunk> fullSection(String docId, String section);

    List<DocChunk> neighboursInSection(String docId, String section, int order, int radius);
}
