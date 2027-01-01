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
        Ranking ranking = retriever.rank(state.query(), found, state.scores(), state.scorer());
        // The scores of two models are never mixed: those of the one that ordered now replace the others.
        boolean replaces = ranking.scorer() != null && !ranking.scorer().equals(state.scorer());
        Map<String, Double> scores = new HashMap<>(replaces ? Map.of() : state.scores());
        scores.putAll(ranking.scores());
        Map<String, Object> update = new HashMap<>(Map.of(CragState.CANDIDATES, ranking.chunks().stream().limit(state.k()).toList(),
                CragState.SCORES, scores, CragState.DECISION_SCORE, ranking.best()));
        if (ranking.scorer() != null) {
            update.put(CragState.SCORER, ranking.scorer());
        }
        return update;
    }
}
