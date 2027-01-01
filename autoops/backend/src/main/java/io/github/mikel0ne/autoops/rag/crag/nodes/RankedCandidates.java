package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.Ranking;
import io.github.mikel0ne.autoops.rag.crag.CragState;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class RankedCandidates {

    private RankedCandidates() {
    }

    // Always against what the user asked, whatever query found them: that is what lets a score serve in later rounds.
    static Map<String, Object> of(CragState state, DocRetriever retriever, List<DocChunk> found) {
        Ranking ranking = retriever.rank(state.query(), found, state.scores());
        Map<String, Double> scores = new HashMap<>(state.scores());
        scores.putAll(ranking.scores());
        return Map.of(CragState.CANDIDATES, ranking.chunks().stream().limit(state.k()).toList(),
                CragState.SCORES, scores, CragState.DECISION_SCORE, ranking.best());
    }
}
