package io.github.mikel0ne.autoops.chat;

import io.github.mikel0ne.autoops.rag.Confidence;
import io.github.mikel0ne.autoops.rag.DocChunk;

import java.util.List;

// With cited, the n-th citation is the footnote n of the answer; without it they are only what the search found.
// doubt is why the judge lowered the confidence, null when it did not.
public record SearchResponse(String answer, List<DocChunk> citations, Confidence confidence, boolean cited, Doubt doubt) {}
