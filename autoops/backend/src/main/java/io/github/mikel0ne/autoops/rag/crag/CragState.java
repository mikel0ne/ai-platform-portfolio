package io.github.mikel0ne.autoops.rag.crag;

import io.github.mikel0ne.autoops.rag.DocChunk;
import org.bsc.langgraph4j.state.AgentState;

import java.util.List;
import java.util.Map;

public class CragState extends AgentState {

    public static final String QUERY = "query";
    public static final String CURRENT_QUERY = "currentQuery";
    public static final String SEARCHES = "searches";
    public static final String K = "k";
    public static final String CANDIDATES = "candidates";
    public static final String RAW_CANDIDATES = "rawCandidates";
    public static final String COVERAGE = "coverage";
    public static final String MISSING_PARTS = "missingParts";
    public static final String JUDGED_CANDIDATES = "judgedCandidates";
    public static final String JUDGED_COVERAGE = "judgedCoverage";
    public static final String BEST_SCORE = "bestScore";
    public static final String SCORES = "scores";
    public static final String SCORER = "scorer";
    public static final String DECISION_SCORE = "decisionScore";
    public static final String SUFFICIENT = "sufficient";
    public static final String CONFIDENT = "confident";
    public static final String UNGRADED = "ungraded";
    public static final String ITERATIONS = "iterations";

    public CragState(Map<String, Object> initData) {
        super(initData);
    }

    public String query() {
        return this.<String>value(QUERY).orElseThrow();
    }

    public String currentQuery() {
        return this.<String>value(CURRENT_QUERY).orElseGet(this::query);
    }

    // What the next retrieval searches for: the same question in the language it was asked and in the other one.
    public List<String> searches() {
        return this.<List<String>>value(SEARCHES).orElseGet(() -> List.of(currentQuery()));
    }

    public int k() {
        return this.<Integer>value(K).orElse(5);
    }

    public List<DocChunk> candidates() {
        return this.<List<DocChunk>>value(CANDIDATES).orElseGet(List::of);
    }

    public List<DocChunk> rawCandidates() {
        return this.<List<DocChunk>>value(RAW_CANDIDATES).orElseGet(List::of);
    }

    public List<Coverage> coverage() {
        return this.<List<Coverage>>value(COVERAGE).orElseGet(List::of);
    }

    // What the user asked and the documents found so far do not answer.
    public List<String> missingParts() {
        return this.<List<String>>value(MISSING_PARTS).orElseGet(List::of);
    }

    // What the last readable grading kept, for a later round that ends without one.
    public List<DocChunk> judgedCandidates() {
        return this.<List<DocChunk>>value(JUDGED_CANDIDATES).orElseGet(List::of);
    }

    public List<Coverage> judgedCoverage() {
        return this.<List<Coverage>>value(JUDGED_COVERAGE).orElseGet(List::of);
    }

    public boolean judged() {
        return !judgedCoverage().isEmpty();
    }

    // What a round accepted as a full answer: a later one, launched by a doubt, must not take it away.
    public boolean accepted() {
        return judged() && judgedCoverage().stream().allMatch(Coverage.COVERED::equals);
    }

    // The decision model that gave the scores; null until one of them orders.
    public String scorer() {
        return this.<String>value(SCORER).orElse(null);
    }

    // P(yes) of the decision model for the original question, by chunk id, over every round.
    public Map<String, Double> scores() {
        return this.<Map<String, Double>>value(SCORES).orElseGet(Map::of);
    }

    // The best one of this round; NaN, which is below no threshold, when the decision model did not give the order.
    public double decisionScore() {
        return this.<Double>value(DECISION_SCORE).orElse(Double.NaN);
    }

    // Whether the last grading leaves nothing worth another search.
    public boolean confident() {
        return this.<Boolean>value(CONFIDENT).orElse(false);
    }

    public double bestScore() {
        return this.<Double>value(BEST_SCORE).orElse(0.0);
    }

    public boolean sufficient() {
        return this.<Boolean>value(SUFFICIENT).orElse(false);
    }

    // The model that judges the documents did not answer: they are returned as found, with low confidence.
    public boolean ungraded() {
        return this.<Boolean>value(UNGRADED).orElse(false);
    }

    public int iterations() {
        return this.<Integer>value(ITERATIONS).orElse(0);
    }
}
