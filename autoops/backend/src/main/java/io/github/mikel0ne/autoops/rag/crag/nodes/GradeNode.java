package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.crag.ChunkVerdict;
import io.github.mikel0ne.autoops.rag.crag.Coverage;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import io.github.mikel0ne.autoops.rag.crag.llm.GradeResult;
import io.github.mikel0ne.autoops.rag.crag.llm.GradeResult.PartGrade;
import io.github.mikel0ne.autoops.rag.crag.llm.Grader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Slf4j
@RequiredArgsConstructor
public class GradeNode implements NodeAction<CragState> {

    private final Grader grader;
    private final int maxIterations;

    @Override
    public Map<String, Object> apply(CragState state) {
        List<DocChunk> candidates = state.candidates();
        double best = candidates.stream().mapToDouble(DocChunk::score).max().orElse(0.0);

        if (candidates.isEmpty()) {
            return Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, false,
                    CragState.CANDIDATES, List.of(),
                    CragState.COVERAGE, List.of(Coverage.NOT_COVERED), CragState.MISSING_PARTS, List.of(state.query()));
        }

        // Relevance is always judged by the LLM: a high hybrid/rerank score is not a reliable proxy for it.
        GradeResult result;
        try {
            result = grade(state.query(), candidates);
        } catch (LangChain4jException e) {
            log.warn("Grading model unavailable, returning the search results unjudged: {}", e.getClass().getSimpleName());
            List<DocChunk> found = state.judged() ? state.judgedCandidates() : candidates;
            return Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, false, CragState.UNGRADED, true,
                    CragState.CANDIDATES, found,
                    CragState.COVERAGE, state.judged() ? state.judgedCoverage() : List.of(Coverage.PARTIAL));
        }
        // An answer that cannot be read says nothing about the documents, so it must not undo what an earlier round judged.
        if (result == GradeResult.UNGRADED && state.judged()) {
            boolean last = state.iterations() >= maxIterations;
            return Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, false,
                    CragState.CANDIDATES, last ? state.judgedCandidates() : candidates, CragState.COVERAGE, state.judgedCoverage());
        }
        Map<Integer, ChunkVerdict> verdicts = new HashMap<>();
        nonNull(result.chunks()).forEach(c -> verdicts.putIfAbsent(c.index(), c.verdict()));

        List<DocChunk> kept = new ArrayList<>();
        boolean hasSufficient = false;
        boolean hasAmbiguous = false;
        for (int i = 0; i < candidates.size(); i++) {
            ChunkVerdict verdict = verdicts.getOrDefault(i + 1, ChunkVerdict.INSUFFICIENT);
            if (verdict == ChunkVerdict.SUFFICIENT) {
                kept.add(candidates.get(i));
                hasSufficient = true;
            } else if (verdict == ChunkVerdict.AMBIGUOUS) {
                kept.add(candidates.get(i));
                hasAmbiguous = true;
            }
        }
        Coverage ceiling = hasSufficient ? Coverage.COVERED : hasAmbiguous ? Coverage.PARTIAL : Coverage.NOT_COVERED;

        List<PartGrade> parts = nonNull(result.parts());
        if (parts.isEmpty()) {
            parts = List.of(new PartGrade(state.query(), ceiling));
        }
        List<Coverage> coverage = parts.stream().map(part -> supported(part.coverage(), ceiling)).toList();
        List<String> missing = parts.stream().filter(part -> supported(part.coverage(), ceiling) != Coverage.COVERED)
                .map(PartGrade::part).filter(Objects::nonNull).toList();
        boolean sufficient = coverage.stream().allMatch(Coverage.COVERED::equals);

        // Only the last round filters for good: a chunk misgraded once gets re-evaluated on the next retry.
        boolean terminal = sufficient || state.iterations() >= maxIterations;
        List<DocChunk> outputCandidates = terminal ? kept : candidates;

        Map<String, Object> update = new HashMap<>(Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, sufficient,
                CragState.CANDIDATES, outputCandidates, CragState.COVERAGE, coverage, CragState.MISSING_PARTS, missing));
        if (result != GradeResult.UNGRADED) {
            update.put(CragState.JUDGED_CANDIDATES, kept);
            update.put(CragState.JUDGED_COVERAGE, coverage);
        }
        return update;
    }

    // The model may call a part covered while rejecting every chunk; a part is never better covered than the best chunk.
    private static Coverage supported(Coverage graded, Coverage ceiling) {
        return graded == null || graded.ordinal() < ceiling.ordinal() ? ceiling : graded;
    }

    private GradeResult grade(String question, List<DocChunk> candidates) {
        try {
            return grader.grade(question, buildContext(candidates));
        } catch (OutputParsingException e) {
            log.warn("Unparseable grading, treating every chunk as insufficient: {}", e.getMessage());
            return GradeResult.UNGRADED;
        }
    }

    private static <T> List<T> nonNull(List<T> list) {
        return list == null ? List.of() : list.stream().filter(Objects::nonNull).toList();
    }

    private static String buildContext(List<DocChunk> candidates) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < candidates.size(); i++) {
            if (i > 0) {
                sb.append("\n\n");
            }
            DocChunk c = candidates.get(i);
            sb.append('[').append(i + 1).append("] [").append(c.source()).append(" · ").append(c.section())
                    .append("]\n").append(c.text());
        }
        return sb.toString();
    }
}
