package io.github.mikel0ne.autoops.rag;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

public record RagResult(List<DocChunk> chunks, int iterations, Confidence confidence,
                        List<DocChunk> discardedCandidates, @JsonIgnore boolean unjudged) {

    public RagResult(List<DocChunk> chunks, int iterations, Confidence confidence, List<DocChunk> discardedCandidates) {
        this(chunks, iterations, confidence, discardedCandidates, false);
    }

    public static RagResult empty(int iterations) {
        return new RagResult(List.of(), iterations, Confidence.NONE, List.of());
    }

    // For the MCP client, which reasons for itself: without graded chunks, the best discarded candidates.
    public List<DocChunk> evidence() {
        return chunks.isEmpty() ? discardedCandidates : chunks;
    }
}
