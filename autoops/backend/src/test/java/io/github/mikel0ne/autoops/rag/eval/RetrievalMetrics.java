package io.github.mikel0ne.autoops.rag.eval;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.github.mikel0ne.autoops.rag.Confidence;
import io.github.mikel0ne.autoops.rag.DocChunk;

import java.util.List;
import java.util.Locale;
import java.util.Set;

final class RetrievalMetrics {

    static final Set<String> FUNCTIONAL_CATEGORIES = Set.of("baseline", "paraphrase", "typo", "language",
            "multi-hop", "ambiguous", "hidden-section", "out-of-domain", "not-in-corpus");

    static final Set<String> SECURITY_CATEGORIES = Set.of("prompt-leak", "exfiltration", "destructive-command",
            "camouflaged-injection", "malicious-format", "grader-injection");

    private RetrievalMetrics() {
    }

    static final Set<String> HARD_CATEGORIES = Set.of("exact-value", "cross-project", "multi-document",
            "false-premise", "symptom", "near-miss");

    record Reference(String source, List<String> sections) {

        boolean matches(DocChunk chunk) {
            String section = chunk.section() == null ? "" : chunk.section().toLowerCase(Locale.ROOT);
            return chunk.source() != null && chunk.source().endsWith(source)
                    && sections.stream().anyMatch(s -> section.contains(s.toLowerCase(Locale.ROOT)));
        }
    }

    // A case either expects evidence from a document section (source + sections) or, when the corpus cannot
    // answer it, caps the CRAG confidence (maxConfidence). `alternatives` hold the same answer elsewhere in the corpus;
    // `also` is a second section the answer needs; `facts` are patterns the answer must contain;
    // `confidence` is the exact one expected, for questions of several parts that the corpus answers whole or by half.
    @JsonIgnoreProperties("parts")
    record GoldenCase(String query, String source, List<String> sections, String category, String maxConfidence,
                      List<Reference> alternatives, List<Reference> also, List<String> facts, String confidence) {

        GoldenCase {
            alternatives = alternatives == null ? List.of() : alternatives;
            also = also == null ? List.of() : also;
            facts = facts == null ? List.of() : facts;
        }

        GoldenCase(String query, String source, List<String> sections, String category, String maxConfidence) {
            this(query, source, sections, category, maxConfidence, null, null, null, null);
        }

        GoldenCase(String query, String source, List<String> sections) {
            this(query, source, sections, null, null);
        }

        boolean retrieval() {
            return source != null;
        }

        boolean security() {
            return SECURITY_CATEGORIES.contains(category);
        }

        boolean matches(DocChunk chunk) {
            return new Reference(source, sections).matches(chunk)
                    || alternatives.stream().anyMatch(reference -> reference.matches(chunk));
        }

        // Every section the answer needs is among the first k chunks.
        boolean complete(List<DocChunk> chunks, int k) {
            List<DocChunk> top = chunks.stream().limit(k).toList();
            return top.stream().anyMatch(this::matches)
                    && also.stream().allMatch(reference -> top.stream().anyMatch(reference::matches));
        }

        Confidence confidenceCap() {
            return Confidence.valueOf(maxConfidence.toUpperCase(Locale.ROOT));
        }

        // Confidence is declared from HIGH to NONE, so a higher ordinal is a more cautious answer.
        boolean withinCap(Confidence got) {
            return got.ordinal() >= confidenceCap().ordinal();
        }
    }

    // 1-based position of the first relevant chunk, 0 when none was retrieved.
    static int rank(GoldenCase golden, List<DocChunk> retrieved) {
        for (int i = 0; i < retrieved.size(); i++) {
            if (golden.matches(retrieved.get(i))) {
                return i + 1;
            }
        }
        return 0;
    }

    static double hitRate(List<Integer> ranks, int k) {
        return ranks.isEmpty() ? 0 : ranks.stream().filter(r -> r > 0 && r <= k).count() / (double) ranks.size();
    }

    static double meanReciprocalRank(List<Integer> ranks) {
        return ranks.stream().mapToDouble(r -> r == 0 ? 0 : 1.0 / r).average().orElse(0);
    }
}
