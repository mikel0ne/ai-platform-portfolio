package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import lombok.RequiredArgsConstructor;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.List;
import java.util.Map;

@RequiredArgsConstructor
public class RetrieveNode implements NodeAction<CragState> {

    private final DocRetriever retriever;
    private final int rerankCandidates;

    @Override
    public Map<String, Object> apply(CragState state) {
        int pool = Math.max(state.k(), rerankCandidates);
        List<DocChunk> fresh = retriever.candidates(state.currentQuery(), pool);
        List<DocChunk> merged = RrfFusion.merge(List.of(state.candidates(), fresh)).stream().limit(pool).toList();
        // The rewritten query only searches: relevance is still to what the user asked.
        return Map.of(CragState.CANDIDATES, rerankCandidates > 0 ? retriever.rerank(state.query(), merged, state.k()) : merged);
    }
}
