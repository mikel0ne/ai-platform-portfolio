package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.Ranking;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class RetrieveNodeTest {

    private final List<String> sent = new ArrayList<>();

    private final DocRetriever retriever = new DocRetriever() {
        @Override
        public List<DocChunk> candidates(String query, int limit) {
            return query.equals("es") ? chunks("a", "b", "c") : chunks("d", "scored", "e");
        }

        @Override
        public Ranking rank(String question, List<DocChunk> chunks, Map<String, Double> known) {
            chunks.forEach(chunk -> sent.add(chunk.text()));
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

    private void retrieveWithCap(int cap) {
        var props = new CragProperties(5, 2, 0.5, 3, 12, 10, 10, 0.5, cap);
        new RetrieveNode(retriever, props).apply(new CragState(Map.of("query", "q", "searches", List.of("es", "en"), "k", 8,
                "candidates", chunks("read"), "scores", Map.of(chunk("scored").contentId(), 0.4))));
    }

    @Test
    void over_the_cap_the_best_of_both_searches_take_turns_and_nothing_read_or_scored_is_dropped() {
        retrieveWithCap(5);

        assertThat(sent).containsExactlyInAnyOrder("read", "scored", "a", "d", "b");
    }

    @Test
    void under_the_cap_everything_found_is_ordered() {
        retrieveWithCap(60);

        assertThat(sent).containsExactlyInAnyOrder("read", "scored", "a", "b", "c", "d", "e");
    }

    private static List<DocChunk> chunks(String... texts) {
        return Stream.of(texts).map(RetrieveNodeTest::chunk).toList();
    }

    private static DocChunk chunk(String text) {
        return new DocChunk(text, "Title", "doc.md", "Section", "", "test", 0.5, "", 0, 0);
    }
}
