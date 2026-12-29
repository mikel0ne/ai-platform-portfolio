package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.List;
import java.util.Map;

@Slf4j
@RequiredArgsConstructor
public class RetrieveNode implements NodeAction<CragState> {

    private final DocRetriever retriever;
    private final CragProperties props;

    @Override
    public Map<String, Object> apply(CragState state) {
        List<DocChunk> fresh = search(state, props.candidatesAt(state.k(), state.iterations()));
        List<DocChunk> merged = RrfFusion.merge(List.of(state.candidates(), fresh));
        return props.rerankCandidates() > 0 ? RankedCandidates.of(state, retriever, merged) : Map.of(CragState.CANDIDATES, merged);
    }

    private List<DocChunk> search(CragState state, int limit) {
        try {
            return retriever.candidates(state.currentQuery(), limit);
        } catch (RuntimeException e) {
            // There is already an accepted answer: a search made only to improve it must not cost it.
            if (!state.accepted()) {
                throw e;
            }
            log.warn("Retry search failed, keeping what was accepted: {}", e.getClass().getSimpleName());
            return List.of();
        }
    }
}
