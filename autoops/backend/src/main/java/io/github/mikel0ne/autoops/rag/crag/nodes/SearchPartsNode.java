package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import lombok.RequiredArgsConstructor;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

// One embedding, and one reranking, of a question that asks for two things favour one of them: each part still
// without an answer gets a search and a reranking of its own. The grader has already told the parts apart.
@RequiredArgsConstructor
public class SearchPartsNode implements NodeAction<CragState> {

    private static final int MAX_PARTS = 3;

    private final DocRetriever retriever;
    private final CragProperties props;

    // Once is enough: a part that its own words did not find needs other words, and that is what the rewrite does.
    public static boolean applies(CragState state) {
        return state.iterations() == 0 && state.coverage().size() > 1 && !state.missingParts().isEmpty();
    }

    @Override
    public Map<String, Object> apply(CragState state) {
        int k = Math.min(state.k() + props.kStep(), props.kMax());
        int pool = props.candidatesAt(k, state.iterations() + 1);
        List<List<DocChunk>> found = state.missingParts().stream().limit(MAX_PARTS)
                .map(part -> ranked(part, retriever.candidates(part, pool), k))
                .toList();
        return Map.of(
                CragState.CANDIDATES, DocChunkDedup.merge(state.judgedCandidates(), inTurns(found)).stream().limit(k).toList(),
                CragState.CURRENT_QUERY, String.join("; ", state.missingParts()),
                CragState.K, k,
                // Each part was ordered against its own words: no score of this round is about the whole question.
                CragState.DECISION_SCORE, Double.NaN,
                CragState.ITERATIONS, state.iterations() + 1);
    }

    private List<DocChunk> ranked(String part, List<DocChunk> found, int k) {
        return props.rerankCandidates() > 0 ? retriever.rerank(part, found, k) : found;
    }

    private static List<DocChunk> inTurns(List<List<DocChunk>> lists) {
        int longest = lists.stream().mapToInt(List::size).max().orElse(0);
        List<DocChunk> merged = new ArrayList<>();
        for (int i = 0; i < longest; i++) {
            for (List<DocChunk> list : lists) {
                if (i < list.size()) {
                    merged.add(list.get(i));
                }
            }
        }
        return merged;
    }
}
