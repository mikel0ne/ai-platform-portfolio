package io.github.mikel0ne.autoops.rag;

import java.util.List;
import java.util.Map;

/** Chunks, best first. The scores are those of the decision model, by chunk id: none when something else gave the order. */
public record Ranking(List<DocChunk> chunks, Map<String, Double> scores) {

    public static Ranking unscored(List<DocChunk> chunks) {
        return new Ranking(chunks, Map.of());
    }

    public double best() {
        return scores.values().stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
    }
}
