package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import lombok.RequiredArgsConstructor;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

// One embedding, and one reranking, of a question that asks for two things favour one of them: each part still
// without an answer gets a search and a reranking of its own. The grader has already told the parts apart.
@RequiredArgsConstructor
public class SearchPartsNode implements NodeAction<CragState> {

    private static final int MAX_PARTS = 3;
    private static final int MIN_PER_PART = 3;
    private static final int MAX_PER_PART = 5;

    private final DocRetriever retriever;
    private final CragProperties props;

    // Once is enough: a part that its own words did not find needs other words, and that is what the rewrite does.
    public static boolean applies(CragState state) {
        return state.iterations() == 0 && state.coverage().size() > 1 && !state.missingParts().isEmpty();
    }

    @Override
    public Map<String, Object> apply(CragState state) {
        List<String> parts = state.missingParts().stream().limit(MAX_PARTS).toList();
        List<DocChunk> approved = state.judgedCandidates();
        int quota = Math.max(MIN_PER_PART, Math.min(MAX_PER_PART, (props.kMax() - approved.size()) / parts.size()));
        int k = Math.min(state.k() + props.kStep(), props.kMax());
        int pool = Math.min(props.candidatesAt(k, state.iterations() + 1), props.maxRerankPassages());
        List<List<DocChunk>> found = parts.stream().map(part -> ranked(part, retriever.candidates(part, pool))).toList();

        List<DocChunk> merged = new ArrayList<>(approved.stream().limit(Math.max(0, props.kMax() - quota * parts.size())).toList());
        merged.addAll(inTurns(found, approved, quota));
        List<DocChunk> candidates = merged.stream().limit(props.kMax()).toList();
        return Map.of(
                CragState.CANDIDATES, candidates,
                CragState.CURRENT_QUERY, String.join("; ", state.missingParts()),
                CragState.K, Math.max(k, candidates.size()),
                // Each part was ordered against its own words: no score of this round is about the whole question.
                CragState.DECISION_SCORE, Double.NaN,
                CragState.ITERATIONS, state.iterations() + 1);
    }

    private List<DocChunk> ranked(String part, List<DocChunk> found) {
        return props.rerankCandidates() > 0 ? retriever.rerank(part, found, found.size()) : found;
    }

    private static List<DocChunk> inTurns(List<List<DocChunk>> lists, List<DocChunk> approved, int quota) {
        Set<String> taken = approved.stream().map(DocChunk::contentKey).collect(Collectors.toCollection(HashSet::new));
        List<DocChunk> merged = new ArrayList<>();
        for (int turn = 0; turn < quota; turn++) {
            for (List<DocChunk> list : lists) {
                list.stream().filter(chunk -> taken.add(chunk.contentKey())).findFirst().ifPresent(merged::add);
            }
        }
        return merged;
    }
}
