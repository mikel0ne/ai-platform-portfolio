package io.github.mikel0ne.autoops.rag;

import java.util.List;
import java.util.Map;

/** Chunks, best first. The scores, by chunk id, are those of the decision model named by scorer: none when something else gave the order. */
public record Ranking(List<DocChunk> chunks, Map<String, Double> scores, String scorer) {

    public static Ranking unscored(List<DocChunk> chunks) {
        return new Ranking(chunks, Map.of(), null);
    }

    public double best() {
        return scores.values().stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
    }
}
