package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@RequiredArgsConstructor
public class RetrieveNode implements NodeAction<CragState> {

    private final DocRetriever retriever;
    private final CragProperties props;

    @Override
    public Map<String, Object> apply(CragState state) {
        int limit = props.candidatesAt(state.k(), state.iterations());
        List<List<DocChunk>> found = state.searches().stream().map(query -> search(state, query, limit)).toList();
        List<List<DocChunk>> lists = new ArrayList<>(List.of(state.candidates()));
        lists.addAll(props.rerankCandidates() > 0 ? withinCap(state, found) : found);
        List<DocChunk> merged = RrfFusion.merge(lists);
        return props.rerankCandidates() > 0 ? RankedCandidates.of(state, retriever, merged) : Map.of(CragState.CANDIDATES, merged);
    }

    // What was read or already scored stays; the new finds of each search take turns by rank until the cap.
    private List<List<DocChunk>> withinCap(CragState state, List<List<DocChunk>> found) {
        Set<String> kept = state.candidates().stream().map(DocChunk::contentKey).collect(Collectors.toCollection(HashSet::new));
        found.stream().flatMap(List::stream).filter(chunk -> state.scores().containsKey(chunk.contentId()))
                .forEach(chunk -> kept.add(chunk.contentKey()));
        int depth = found.stream().mapToInt(List::size).max().orElse(0);
        for (int rank = 0; rank < depth; rank++) {
            for (List<DocChunk> list : found) {
                if (rank < list.size() && kept.size() < props.maxRerankPassages()) {
                    kept.add(list.get(rank).contentKey());
                }
            }
        }
        return found.stream().map(list -> list.stream().filter(chunk -> kept.contains(chunk.contentKey())).toList()).toList();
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
