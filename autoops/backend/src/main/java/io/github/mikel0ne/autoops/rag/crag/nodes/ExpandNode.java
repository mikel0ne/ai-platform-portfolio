package io.github.mikel0ne.autoops.rag.crag.nodes;

import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import lombok.RequiredArgsConstructor;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

@RequiredArgsConstructor
public class ExpandNode implements NodeAction<CragState> {

    // About 2,000 tokens. A section that fits is read whole; of a larger one, only what surrounds each hit.
    private static final int MAX_SECTION_CHARS = 8000;

    private static final int NEIGHBOUR_RADIUS = 1;

    private final DocRetriever retriever;

    @Override
    public Map<String, Object> apply(CragState state) {
        if (!state.sufficient()) {
            return Map.of();
        }

        Map<String, List<DocChunk>> bySection = new LinkedHashMap<>();
        for (DocChunk c : state.candidates()) {
            bySection.computeIfAbsent(sectionKey(c), k -> new ArrayList<>()).add(c);
        }
        List<DocChunk> output = new ArrayList<>();
        for (List<DocChunk> group : bySection.values()) {
            output.addAll(expandGroup(group));
        }
        return Map.of(CragState.CANDIDATES, DocChunkDedup.merge(List.of(), output));
    }

    private List<DocChunk> expandGroup(List<DocChunk> hits) {
        DocChunk ref = hits.get(0);
        if (ref.docId() == null || ref.docId().isBlank()) {
            return hits;
        }
        Collection<DocChunk> context = ref.sectionChars() <= MAX_SECTION_CHARS
                ? retriever.fullSection(ref.docId(), ref.section()) : surroundings(hits);
        if (context.isEmpty()) {
            return hits;
        }
        String text = context.stream().map(DocChunk::text).collect(Collectors.joining("\n\n"));
        double score = hits.stream().mapToDouble(DocChunk::score).max().orElse(ref.score());
        return List.of(new DocChunk(text, ref.title(), ref.source(), ref.section(), ref.url(), ref.origin(),
                score, ref.docId(), ref.sectionChars(), ref.order()));
    }

    private Collection<DocChunk> surroundings(List<DocChunk> hits) {
        Map<Integer, DocChunk> byOrder = new TreeMap<>();
        for (DocChunk hit : hits) {
            byOrder.put(hit.order(), hit);
            retriever.neighboursInSection(hit.docId(), hit.section(), hit.order(), NEIGHBOUR_RADIUS)
                    .forEach(chunk -> byOrder.putIfAbsent(chunk.order(), chunk));
        }
        return byOrder.values();
    }

    private static String sectionKey(DocChunk c) {
        return c.docId() + " | " + c.section();
    }
}
