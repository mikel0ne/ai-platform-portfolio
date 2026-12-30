package io.github.mikel0ne.autoops.rag.crag;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("autoops.crag")
public record CragProperties(
        Integer k,
        Integer maxIterations,
        Double alpha,
        Integer kStep,
        Integer kMax,
        Integer rerankCandidates,
        Integer rerankCandidatesStep,
        Integer rerankCandidatesMax,
        Double minDecisionScore
) {
    @ConstructorBinding
    public CragProperties {
        if (k == null) k = 5;
        if (maxIterations == null) maxIterations = 2;
        if (alpha == null) alpha = 0.5;
        if (kStep == null) kStep = 3;
        if (kMax == null) kMax = 12;
        if (rerankCandidates == null) rerankCandidates = 0;
        if (rerankCandidatesStep == null) rerankCandidatesStep = 10;
        if (rerankCandidatesMax == null) rerankCandidatesMax = 25;
        if (minDecisionScore == null) minDecisionScore = 0.65;
    }

    public CragProperties(Integer k, Integer maxIterations, Double alpha, Integer kStep, Integer kMax) {
        this(k, maxIterations, alpha, kStep, kMax, null, null, null, null);
    }

    // Without a reranker, more candidates would only be cut again.
    public int candidatesAt(int k, int retry) {
        int widened = Math.min(rerankCandidates + retry * rerankCandidatesStep, Math.max(rerankCandidates, rerankCandidatesMax));
        return rerankCandidates > 0 ? Math.max(k, widened) : k;
    }
}
