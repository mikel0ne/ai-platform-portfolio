package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.Coverage;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class SearchPartsNodeTest {

    private static final class PartRetriever implements DocRetriever {
        private final List<String> rerankedFor = new ArrayList<>();

        @Override
        public List<DocChunk> candidates(String query, int limit) {
            return IntStream.range(0, limit).mapToObj(i -> chunk(query + i, i)).toList();
        }

        @Override
        public List<DocChunk> rerank(String question, List<DocChunk> chunks, int k) {
            rerankedFor.add(question + " x" + chunks.size());
            return chunks.stream().sorted(Comparator.comparingInt(DocChunk::order).reversed()).limit(k).toList();
        }

        @Override
        public List<DocChunk> fullSection(String docId, String section) {
            return List.of();
        }

        @Override
        public List<DocChunk> neighboursInSection(String docId, String section, int order, int radius) {
            return List.of();
        }
    }

    private final PartRetriever retriever = new PartRetriever();
    private final SearchPartsNode node = new SearchPartsNode(retriever, new CragProperties(5, 2, 0.5, 3, 12, 1, 1, 10, 10, 0.5));

    @Test
    void what_was_already_good_goes_first_and_the_parts_take_turns() {
        Map<String, Object> delta = node.apply(state(0, List.of("b", "c"), Coverage.COVERED, Coverage.PARTIAL, Coverage.NOT_COVERED));

        assertThat(texts(delta)).containsExactly("good", "b19", "c19", "b18", "c18", "b17", "c17", "b16");
        assertThat(retriever.rerankedFor).containsExactly("b x20", "c x20");
        assertThat(delta).containsEntry(CragState.K, 8).containsEntry(CragState.ITERATIONS, 1)
                .containsEntry(CragState.CURRENT_QUERY, "b; c").containsEntry(CragState.DECISION_SCORE, Double.NaN);
    }

    @Test
    void searches_three_parts_at_most() {
        node.apply(state(0, List.of("a", "b", "c", "d"), Coverage.PARTIAL, Coverage.PARTIAL, Coverage.PARTIAL, Coverage.PARTIAL));

        assertThat(retriever.rerankedFor).hasSize(3);
    }

    @Test
    void only_a_question_of_several_parts_is_split_and_only_once() {
        assertThat(SearchPartsNode.applies(state(0, List.of("b"), Coverage.COVERED, Coverage.PARTIAL))).isTrue();
        assertThat(SearchPartsNode.applies(state(1, List.of("b"), Coverage.COVERED, Coverage.PARTIAL))).isFalse();
        assertThat(SearchPartsNode.applies(state(0, List.of("a"), Coverage.PARTIAL))).isFalse();
    }

    private static List<String> texts(Map<String, Object> delta) {
        return new CragState(new HashMap<>(delta)).candidates().stream().map(DocChunk::text).toList();
    }

    private static CragState state(int iterations, List<String> missing, Coverage... coverage) {
        return new CragState(Map.of(CragState.QUERY, "a, b y c", CragState.K, 5, CragState.ITERATIONS, iterations,
                CragState.MISSING_PARTS, missing, CragState.COVERAGE, List.of(coverage), CragState.JUDGED_CANDIDATES, List.of(chunk("good", 0))));
    }

    private static DocChunk chunk(String text, int order) {
        return new DocChunk(text, "Guía", "probes.md", "section", "", "test", 0.5, "", 0, order);
    }
}
