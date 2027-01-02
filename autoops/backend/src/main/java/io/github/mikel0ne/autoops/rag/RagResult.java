package io.github.mikel0ne.autoops.rag;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

/** The parts are what the question asks for, one entry each; empty or a single one when it asks for one thing. */
public record RagResult(List<DocChunk> chunks, int iterations, Confidence confidence,
                        List<DocChunk> discardedCandidates, @JsonIgnore boolean unjudged, @JsonIgnore List<String> parts) {

    public RagResult(List<DocChunk> chunks, int iterations, Confidence confidence, List<DocChunk> discardedCandidates, boolean unjudged) {
        this(chunks, iterations, confidence, discardedCandidates, unjudged, List.of());
    }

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
