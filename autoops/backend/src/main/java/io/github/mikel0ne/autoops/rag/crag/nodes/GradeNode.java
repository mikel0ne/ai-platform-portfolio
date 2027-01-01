package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.crag.ChunkVerdict;
import io.github.mikel0ne.autoops.rag.crag.Coverage;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import io.github.mikel0ne.autoops.rag.crag.DecisionGrader;
import io.github.mikel0ne.autoops.rag.crag.DecisionGrader.Grading;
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
import java.util.Optional;

@Slf4j
@RequiredArgsConstructor
public class GradeNode implements NodeAction<CragState> {

    private final DecisionGrader decisionGrader;
    private final Grader grader;
    private final int maxIterations;
    private final double minDecisionScore;

    @Override
    public Map<String, Object> apply(CragState state) {
        List<DocChunk> candidates = state.candidates();
        double best = candidates.stream().mapToDouble(DocChunk::score).max().orElse(0.0);

        if (candidates.isEmpty()) {
            return Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, false,
                    CragState.CANDIDATES, List.of(),
                    CragState.COVERAGE, List.of(Coverage.NOT_COVERED), CragState.MISSING_PARTS, List.of(state.query()));
        }

        // Relevance is always judged by a model: a high hybrid/rerank score is not a reliable proxy for it.
        Grading grading;
        try {
            grading = decide(state, candidates).orElseGet(() -> read(state, candidates));
        } catch (LangChain4jException e) {
            log.warn("Grading model unavailable, returning the search results unjudged: {}", e.getClass().getSimpleName());
            List<DocChunk> found = state.judged() ? state.judgedCandidates() : candidates;
            return Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, state.accepted(), CragState.UNGRADED, true,
                    CragState.CANDIDATES, found,
                    CragState.COVERAGE, state.judged() ? state.judgedCoverage() : List.of(Coverage.PARTIAL));
        }
        GradeResult result = grading.result();
        // No round could be read: after the last one the documents are still unjudged, not rejected.
        if (result == GradeResult.UNGRADED && !state.judged() && state.iterations() >= maxIterations) {
            return Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, false, CragState.UNGRADED, true,
                    CragState.CANDIDATES, candidates, CragState.COVERAGE, List.of(Coverage.PARTIAL));
        }
        // An answer that cannot be read says nothing about the documents, so it must not undo what an earlier round judged.
        if (result == GradeResult.UNGRADED && state.judged()) {
            boolean last = state.iterations() >= maxIterations;
            return Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, last && state.accepted(),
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

        boolean last = state.iterations() >= maxIterations;
        // A later round may add to what was found, never take it away: neither an accepted answer nor a partial one.
        if (state.accepted() && !sufficient || rejectsWhatWasFound(state, coverage)) {
            return last
                    ? Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, state.accepted(), CragState.CANDIDATES, state.judgedCandidates(),
                            CragState.COVERAGE, state.judgedCoverage(), CragState.MISSING_PARTS, state.accepted() ? List.of() : missing)
                    : Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, false, CragState.CANDIDATES, candidates,
                            CragState.COVERAGE, coverage, CragState.MISSING_PARTS, missing);
        }
        List<DocChunk> approved = state.accepted() ? DocChunkDedup.merge(kept, state.judgedCandidates()) : kept;

        // Only the last round filters for good: a chunk misgraded once gets re-evaluated on the next retry.
        boolean terminal = last || sufficient && grading.confident();
        List<DocChunk> outputCandidates = terminal ? approved : candidates;

        Map<String, Object> update = new HashMap<>(Map.of(CragState.BEST_SCORE, best, CragState.SUFFICIENT, sufficient, CragState.CONFIDENT, grading.confident(),
                CragState.CANDIDATES, outputCandidates, CragState.COVERAGE, coverage, CragState.MISSING_PARTS, missing));
        if (result != GradeResult.UNGRADED) {
            update.put(CragState.JUDGED_CANDIDATES, approved);
            update.put(CragState.JUDGED_COVERAGE, coverage);
        }
        return update;
    }

    private static boolean rejectsWhatWasFound(CragState state, List<Coverage> coverage) {
        return coverage.stream().allMatch(Coverage.NOT_COVERED::equals)
                && state.judgedCoverage().stream().anyMatch(previous -> previous != Coverage.NOT_COVERED);
    }

    // The model may call a part covered while rejecting every chunk; a part is never better covered than the best chunk.
    private static Coverage supported(Coverage graded, Coverage ceiling) {
        return graded == null || graded.ordinal() < ceiling.ordinal() ? ceiling : graded;
    }

    private Optional<Grading> decide(CragState state, List<DocChunk> candidates) {
        if (!decisionGrader.available()) {
            return Optional.empty();
        }
        try {
            return Optional.of(decisionGrader.grade(state.query(), candidates, buildContext(candidates), state.scores(), state.decisionScore()));
        } catch (RuntimeException e) {
            log.warn("Decision model unavailable, the chat model grades: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    // The chat model is sure of too much: a low best score searches again even when it is satisfied.
    private Grading read(CragState state, List<DocChunk> candidates) {
        return new Grading(grade(state.query(), candidates), !(state.decisionScore() < minDecisionScore));
    }

    private GradeResult grade(String question, List<DocChunk> candidates) {
        try {
            GradeResult result = grader.grade(question, buildContext(candidates));
            if (result == null || result.chunks() == null) {
                log.warn("Empty grading, treating every chunk as insufficient");
                return GradeResult.UNGRADED;
            }
            return result;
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
