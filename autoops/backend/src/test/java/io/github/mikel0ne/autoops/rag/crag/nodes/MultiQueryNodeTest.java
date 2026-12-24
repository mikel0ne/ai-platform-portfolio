package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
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
            public List<DocChunk> retrieve(String query, int k) {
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
            public List<DocChunk> retrieve(String query, int k) {
                searched.add(query + " " + k);
                return List.of(CHUNK);
            }

            @Override
            public List<DocChunk> rerank(String question, List<DocChunk> chunks, int k) {
                reranked.add(question + " " + k);
                return chunks;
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
                (q, n) -> new QueryVariants(List.of("variant"), List.of()), 2, 20);

        node.apply(state("original"));

        assertThat(searched).containsExactly("original 20", "variant 20");
    }

    @Test
    void reranks_the_fused_results_once_and_against_the_original_question() {
        List<String> reranked = new ArrayList<>();
        var node = new MultiQueryNode(recording(new ArrayList<>(), reranked),
                (q, n) -> new QueryVariants(List.of("variant 1", "variant 2"), List.of()), 3, 20);

        node.apply(state("original"));

        assertThat(reranked).containsExactly("original 5");
    }

    @Test
    void without_rerank_candidates_the_search_order_stands() {
        List<String> reranked = new ArrayList<>();
        var node = new MultiQueryNode(recording(new ArrayList<>(), reranked), (q, n) -> new QueryVariants(List.of("variant"), null), 2, 0);

        node.apply(state("original"));

        assertThat(reranked).isEmpty();
    }

    @Test
    void search_variants_are_not_questions_to_cover() {
        var node = new MultiQueryNode(retriever(), (q, n) -> new QueryVariants(List.of("variant"), null), 2, 20);

        assertThat(node.apply(state("original")).get("questions")).isEqualTo(List.of("original"));
    }

    @Test
    void the_parts_of_a_compound_question_are_covered_one_by_one() {
        var node = new MultiQueryNode(retriever(),
                (q, n) -> new QueryVariants(List.of("variant"), List.of("part 1", "part 2")), 2, 20);

        assertThat(node.apply(state("original")).get("questions")).isEqualTo(List.of("original", "part 1", "part 2"));
    }

    @Test
    void a_single_part_is_the_question_itself() {
        var node = new MultiQueryNode(retriever(),
                (q, n) -> new QueryVariants(List.of("variant"), List.of("the same thing")), 2, 20);

        assertThat(node.apply(state("original")).get("questions")).isEqualTo(List.of("original"));
    }

    @Test
    void unparseable_variants_degrade_to_the_original_query() {
        var node = new MultiQueryNode(retriever(), (q, n) -> {
            throw new OutputParsingException("not json", new IllegalArgumentException("unexpected token"));
        }, 3, 20);

        Map<String, Object> out = node.apply(state("original"));

        assertThat(out.get("questions")).isEqualTo(List.of("original"));
        assertThat(out.get("candidates")).isEqualTo(List.of(CHUNK));
    }
}
