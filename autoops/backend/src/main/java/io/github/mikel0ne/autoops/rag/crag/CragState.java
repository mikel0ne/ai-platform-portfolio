package io.github.mikel0ne.autoops.rag.crag;

import io.github.mikel0ne.autoops.rag.DocChunk;
import org.bsc.langgraph4j.state.AgentState;

import java.util.List;
import java.util.Map;

public class CragState extends AgentState {

    public CragState(Map<String, Object> initData) {
        super(initData);
    }

    public String query() {
        return this.<String>value("query").orElseThrow();
    }

    public String currentQuery() {
        return this.<String>value("currentQuery").orElseGet(this::query);
    }

    public int k() {
        return this.<Integer>value("k").orElse(5);
    }

    public List<DocChunk> candidates() {
        return this.<List<DocChunk>>value("candidates").orElseGet(List::of);
    }

    public List<DocChunk> rawCandidates() {
        return this.<List<DocChunk>>value("rawCandidates").orElseGet(List::of);
    }

    public List<Coverage> coverage() {
        return this.<List<Coverage>>value("coverage").orElseGet(List::of);
    }

    // What the user asked and the documents found so far do not answer.
    public List<String> missingParts() {
        return this.<List<String>>value("missingParts").orElseGet(List::of);
    }

    // What the last readable grading kept, for a later round that ends without one.
    public List<DocChunk> judgedCandidates() {
        return this.<List<DocChunk>>value("judgedCandidates").orElseGet(List::of);
    }

    public List<Coverage> judgedCoverage() {
        return this.<List<Coverage>>value("judgedCoverage").orElseGet(List::of);
    }

    public boolean judged() {
        return !judgedCoverage().isEmpty();
    }

    public double bestScore() {
        return this.<Double>value("bestScore").orElse(0.0);
    }

    public boolean sufficient() {
        return this.<Boolean>value("sufficient").orElse(false);
    }

    // The model that judges the documents did not answer: they are returned as found, with low confidence.
    public boolean ungraded() {
        return this.<Boolean>value("ungraded").orElse(false);
    }

    public int iterations() {
        return this.<Integer>value("iterations").orElse(0);
    }
}
