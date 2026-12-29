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
        Integer multiQueryN,
        Integer retrievalParallelism,
        Integer rerankCandidates,
        Integer rerankCandidatesStep,
        Double minDecisionScore
) {
    @ConstructorBinding
    public CragProperties {
        if (k == null) k = 5;
        if (maxIterations == null) maxIterations = 2;
        if (alpha == null) alpha = 0.5;
        if (kStep == null) kStep = 3;
        if (kMax == null) kMax = 12;
        if (multiQueryN == null) multiQueryN = 1;
        if (retrievalParallelism == null || retrievalParallelism < 1) retrievalParallelism = 4;
        if (rerankCandidates == null) rerankCandidates = 0;
        if (rerankCandidatesStep == null) rerankCandidatesStep = 10;
        if (minDecisionScore == null) minDecisionScore = 0.5;
    }

    public CragProperties(Integer k, Integer maxIterations, Double alpha, Integer kStep, Integer kMax,
                          Integer multiQueryN) {
        this(k, maxIterations, alpha, kStep, kMax, multiQueryN, null, null, null, null);
    }

    // Without a reranker, more candidates would only be cut again.
    public int candidatesAt(int k, int retry) {
        return rerankCandidates > 0 ? Math.max(k, rerankCandidates + retry * rerankCandidatesStep) : k;
    }
}
