package io.github.mikel0ne.autoops.rag.crag.nodes;

import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.crag.CragState;
import io.github.mikel0ne.autoops.rag.crag.llm.QueryVariantGenerator;
import io.github.mikel0ne.autoops.rag.crag.llm.QueryVariantGenerator.QueryVariants;
import io.opentelemetry.context.Context;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

@Slf4j
public class MultiQueryNode implements NodeAction<CragState> {

    private final DocRetriever retriever;
    private final QueryVariantGenerator generator;
    private final int n;
    private final int rerankCandidates;
    private final Executor executor;

    public MultiQueryNode(DocRetriever retriever, QueryVariantGenerator generator, int n, int rerankCandidates) {
        this(retriever, generator, n, rerankCandidates, Runnable::run);
    }

    public MultiQueryNode(DocRetriever retriever, QueryVariantGenerator generator, int n, int rerankCandidates,
                          Executor executor) {
        this.retriever = retriever;
        this.generator = generator;
        this.n = n;
        this.rerankCandidates = rerankCandidates;
        this.executor = Context.taskWrapping(executor);
    }

    @Override
    public Map<String, Object> apply(CragState state) {
        String original = state.currentQuery();
        int pool = Math.max(state.k(), rerankCandidates);
        // The fan-out runs on the first pass only; retries use a single rewritten query to bound LLM cost.
        if (n <= 1) {
            return ranked(state, retriever.candidates(original, pool));
        }

        QueryVariants generated = generate(original, n - 1);
        List<String> searches = new ArrayList<>();
        searches.add(original);
        searches.addAll(distinct(generated.variants(), original, n - 1));

        List<DocChunk> fused = RrfFusion.merge(searchAll(searches, pool)).stream().limit(pool).toList();
        return ranked(state, fused);
    }

    private Map<String, Object> ranked(CragState state, List<DocChunk> found) {
        return rerankCandidates > 0 ? RankedCandidates.of(state, retriever, found) : Map.of(CragState.CANDIDATES, found);
    }

    // Futures are joined in variant order, so fusion sees the same input as a sequential loop and the first
    // failure by variant order surfaces with its original exception.
    private List<List<DocChunk>> searchAll(List<String> variants, int limit) {
        List<CompletableFuture<List<DocChunk>>> futures = variants.stream()
                .map(v -> CompletableFuture.supplyAsync(() -> retriever.candidates(v, limit), executor))
                .toList();
        try {
            return futures.stream().map(CompletableFuture::join).toList();
        } catch (CompletionException e) {
            futures.forEach(f -> f.cancel(true));
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw e;
        }
    }

    private QueryVariants generate(String query, int count) {
        try {
            QueryVariants generated = generator.generate(query, count);
            if (generated == null) {
                log.warn("Empty query variants, searching with the original query only");
                return new QueryVariants(List.of());
            }
            return generated;
        } catch (OutputParsingException e) {
            log.warn("Unparseable query variants, searching with the original query only: {}", e.getMessage());
            return new QueryVariants(List.of());
        }
    }

    private static List<String> distinct(List<String> texts, String query, int count) {
        if (texts == null) {
            return List.of();
        }
        return texts.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(v -> !v.isBlank() && !v.equalsIgnoreCase(query))
                .distinct()
                .limit(count)
                .toList();
    }
}
