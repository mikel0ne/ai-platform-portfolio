package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Slf4j
@RequiredArgsConstructor
public class RetrieveNode implements NodeAction<CragState> {

    private final DocRetriever retriever;
    private final CragProperties props;

    @Override
    public Map<String, Object> apply(CragState state) {
        int limit = props.candidatesAt(state.k(), state.iterations());
        List<List<DocChunk>> lists = new ArrayList<>(List.of(state.candidates()));
        state.searches().forEach(query -> lists.add(search(state, query, limit)));
        List<DocChunk> merged = RrfFusion.merge(lists);
        return props.rerankCandidates() > 0 ? RankedCandidates.of(state, retriever, merged) : Map.of(CragState.CANDIDATES, merged);
    }

    private List<DocChunk> search(CragState state, String query, int limit) {
        try {
            return retriever.candidates(query, limit);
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
