package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.Ranking;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import io.github.mikel0ne.autoops.rag.crag.llm.QueryVariantGenerator.QueryVariants;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MultiQueryNodeTest {

    private static final DocChunk CHUNK = new DocChunk("text", "Title", "doc.md", "Section", "", "test", 0.5, "", 0, 0);

    private static CragState state(String query) {
        Map<String, Object> data = new HashMap<>();
        data.put("query", query);
        data.put("k", 5);
        return new CragState(data);
    }

    private static DocRetriever retriever() {
        return new DocRetriever() {
            @Override
            public List<DocChunk> candidates(String query, int k) {
                return List.of(CHUNK);
            }

            @Override
            public List<DocChunk> fullSection(String docId, String section) {
                return List.of();
            }

            @Override
            public List<DocChunk> neighboursInSection(String docId, String section, int order, int radius) {
                return List.of();
            }
        };
    }

    private static DocRetriever recording(List<String> searched, List<String> reranked) {
        return new DocRetriever() {
            @Override
            public List<DocChunk> candidates(String query, int k) {
                searched.add(query + " " + k);
                return List.of(CHUNK);
            }

            @Override
            public Ranking rank(String question, List<DocChunk> chunks, Map<String, Double> known) {
                reranked.add(question);
                return Ranking.unscored(chunks);
            }

            @Override
            public List<DocChunk> fullSection(String docId, String section) {
                return List.of();
            }

            @Override
            public List<DocChunk> neighboursInSection(String docId, String section, int order, int radius) {
                return List.of();
            }
        };
    }

    @Test
    void searches_the_original_query_and_its_variants() {
        List<String> searched = new ArrayList<>();
        var node = new MultiQueryNode(recording(searched, new ArrayList<>()),
                (q, n) -> new QueryVariants(List.of("variant")), 2, 20);

        node.apply(state("original"));

        assertThat(searched).containsExactly("original 20", "variant 20");
    }

    @Test
    void reranks_the_fused_results_once_and_against_the_original_question() {
        List<String> reranked = new ArrayList<>();
        var node = new MultiQueryNode(recording(new ArrayList<>(), reranked),
                (q, n) -> new QueryVariants(List.of("variant 1", "variant 2")), 3, 20);

        node.apply(state("original"));

        assertThat(reranked).containsExactly("original");
    }

    @Test
    void without_rerank_candidates_the_search_order_stands() {
        List<String> reranked = new ArrayList<>();
        var node = new MultiQueryNode(recording(new ArrayList<>(), reranked), (q, n) -> new QueryVariants(List.of("variant")), 2, 0);

        node.apply(state("original"));

        assertThat(reranked).isEmpty();
    }

    @Test
    void no_variants_at_all_degrade_to_the_original_query() {
        var node = new MultiQueryNode(retriever(), (q, n) -> null, 3, 20);

        assertThat(node.apply(state("original")).get("candidates")).isEqualTo(List.of(CHUNK));
    }

    @Test
    void unparseable_variants_degrade_to_the_original_query() {
        var node = new MultiQueryNode(retriever(), (q, n) -> {
            throw new OutputParsingException("not json", new IllegalArgumentException("unexpected token"));
        }, 3, 20);

        Map<String, Object> out = node.apply(state("original"));

        assertThat(out.get("candidates")).isEqualTo(List.of(CHUNK));
    }
}
