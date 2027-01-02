package io.github.mikel0ne.autoops.rag;

import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseScoreGateway;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.crag.Coverage;
import io.github.mikel0ne.autoops.rag.crag.CragGraph;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import io.github.mikel0ne.autoops.rag.parts.QuestionSplitter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.RunnableConfig;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
@RequiredArgsConstructor
public class RagService {

    private static final int MAX_DISCARDED = 3;
    private static final int MIN_PER_PART = 3;
    private static final int MAX_PER_PART = 5;

    private final QuestionSplitter splitter;
    private final CragGraph cragGraph;
    private final CragProperties props;
    private final LangfuseTracing tracing;
    private final LangfuseScoreGateway scores;

    /** Each thing the question asks for goes through the whole corrective loop on its own, and the findings are put together. */
    public RagResult search(String query, int k) {
        int effectiveK = k > 0 ? Math.min(k, props.kMax()) : props.k();
        List<String> parts = splitter.parts(query);
        int partK = parts.size() == 1 ? effectiveK : Math.min(effectiveK, Math.max(MIN_PER_PART, Math.min(MAX_PER_PART, props.kMax() / parts.size())));
        List<CragState> states = parts.stream().map(part -> invokeGraph(part, partK)).toList();

        List<DocChunk> chunks = states.size() == 1 ? states.get(0).candidates() : inTurns(states.stream().map(CragState::candidates).toList());
        int iterations = states.stream().mapToInt(CragState::iterations).max().orElse(0);
        List<Coverage> coverage = states.stream().flatMap(state -> state.coverage().stream()).toList();

        Confidence confidence = confidenceOf(coverage);
        List<DocChunk> discarded = confidence != Confidence.NONE ? List.of() : states.stream().flatMap(state -> state.rawCandidates().stream())
                .sorted(Comparator.comparingDouble(DocChunk::score).reversed())
                .distinct()
                .limit(MAX_DISCARDED)
                .toList();

        states.forEach(state -> log.debug("search_docs: query='{}' k={} iterations={} bestScore={} decisionScore={} coverage={}",
                state.query(), partK, state.iterations(), state.bestScore(), state.decisionScore(), state.coverage()));
        log.debug("search_docs: query='{}' parts={} confidence={}", query, parts.size(), confidence);

        publishTelemetry(effectiveK, parts.size(), chunks.size(), iterations, confidence, coverage);
        // Without a verdict of its own to keep, a failed grading says nothing about what the documentation covers.
        boolean unjudged = states.stream().allMatch(state -> state.ungraded() && (!state.judged() || confidenceOf(state.coverage()) == Confidence.NONE));
        return new RagResult(chunks, iterations, confidence, discarded, unjudged, parts);
    }

    // The best of each part first: a part with many findings must not push another one out.
    private List<DocChunk> inTurns(List<List<DocChunk>> found) {
        Map<String, DocChunk> merged = new LinkedHashMap<>();
        int longest = found.stream().mapToInt(List::size).max().orElse(0);
        for (int turn = 0; turn < longest; turn++) {
            for (List<DocChunk> chunks : found) {
                if (turn < chunks.size()) {
                    merged.putIfAbsent(chunks.get(turn).contentKey(), chunks.get(turn));
                }
            }
        }
        return merged.values().stream().limit(props.kMax()).toList();
    }

    // The node spans come from the global hook of CragGraph; this one groups them under "crag".
    private CragState invokeGraph(String query, int k) {
        Map<String, Object> input = Map.of(CragState.QUERY, query, CragState.CURRENT_QUERY, query, CragState.K, k);
        Span span = tracing.child("crag", LangfuseAttributes.TYPE_CHAIN);
        tracing.input(span, query);
        try (Scope ignored = span.makeCurrent()) {
            return cragGraph.get()
                    .invoke(input, RunnableConfig.empty())
                    .orElseThrow(() -> new IllegalStateException("The CRAG graph returned no final state"));
        } catch (RuntimeException e) {
            tracing.fail(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    // The "crag" span is already closed, so the current span is the trace root: trace metadata is
    // trace-level and scores reference the trace id, not an observation.
    private void publishTelemetry(int effectiveK, int parts, int chunks, int iterations, Confidence confidence,
                                  List<Coverage> coverage) {
        Span trace = Span.current();
        tracing.traceMetadata(trace, "confidence", confidence.code());
        tracing.traceMetadata(trace, "iterations", iterations);
        tracing.traceMetadata(trace, "k", effectiveK);
        tracing.traceMetadata(trace, "parts", parts);
        tracing.traceMetadata(trace, "chunks", chunks);
        tracing.traceMetadata(trace, "coverage", coverage);

        scores.send(tracing.currentTraceId(), List.of(
                LangfuseScoreGateway.categorical("rag_confidence", confidence.code()),
                LangfuseScoreGateway.numeric("crag_iterations", iterations)));
    }

    static Confidence confidenceOf(List<Coverage> coverage) {
        if (!coverage.isEmpty() && coverage.stream().allMatch(Coverage.COVERED::equals)) {
            return Confidence.HIGH;
        }
        if (coverage.stream().anyMatch(Coverage.COVERED::equals)) {
            return Confidence.MEDIUM;
        }
        if (coverage.stream().anyMatch(Coverage.PARTIAL::equals)) {
            return Confidence.LOW;
        }
        return Confidence.NONE;
    }
}
