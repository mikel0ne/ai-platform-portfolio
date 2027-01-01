package io.github.mikel0ne.autoops.rag.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.mikel0ne.autoops.config.HttpClientProperties;
import io.github.mikel0ne.autoops.config.RestClients;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.Ranking;
import io.github.mikel0ne.autoops.rag.rerank.FallbackReranker;
import io.github.mikel0ne.autoops.rag.rerank.GeminiDecisionReranker;
import io.github.mikel0ne.autoops.rag.rerank.Reranker;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

// The deployed reranker, asked as the product asks it. It scores the chunks of a request together, so what is
// saved are the scores of each whole request. Without it the run stops: the backup is not what is measured.
final class CachedReranking implements DocRetriever {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MIN_INTERVAL_MS = 4_000;
    private static final int MAX_ATTEMPTS = 5;
    private static long lastCall;

    private record Saved(List<Double> scores, long ms) {
    }

    private final DocRetriever delegate;
    private final EvalModels models;
    private final Path cache;
    private final String model;
    private final Reranker reranker;
    private final FallbackReranker order = new FallbackReranker(List.of(probability(this::score)));
    private int scored;

    CachedReranking(DocRetriever delegate, EvalModels models, Path cache, String apiKey, String model) {
        this.delegate = delegate;
        this.models = models;
        this.cache = cache;
        this.model = model;
        this.reranker = new GeminiDecisionReranker(apiKey, model,
                RestClients.builder(new HttpClientProperties(Duration.ofSeconds(5), Duration.ofSeconds(60))));
    }

    int takeScored() {
        int count = scored;
        scored = 0;
        return count;
    }

    @Override
    public List<DocChunk> candidates(String query, int limit) {
        return delegate.candidates(query, limit);
    }

    @Override
    public List<DocChunk> fullSection(String docId, String section) {
        return delegate.fullSection(docId, section);
    }

    @Override
    public List<DocChunk> neighboursInSection(String docId, String section, int order, int radius) {
        return delegate.neighboursInSection(docId, section, order, radius);
    }

    @Override
    public Ranking rank(String question, List<DocChunk> chunks, Map<String, Double> known, String scorer) {
        return order.rank(question, chunks, known, scorer);
    }

    List<Double> score(String question, List<DocChunk> chunks) {
        scored += chunks.size();
        String key = chunks.stream().map(c -> c.title() + "|" + c.section() + "\n" + c.text()).collect(Collectors.joining("\n\n"));
        Path file = cache.resolve(EvalModels.sha(model + "|" + question + "|" + key) + ".json");
        try {
            if (Files.exists(file)) {
                Saved saved = JSON.readValue(file.toFile(), Saved.class);
                models.replayed(saved.ms());
                return saved.scores();
            }
            long start = System.currentTimeMillis();
            Saved answer = ask(question, chunks);
            // The quota pauses are not time the user would have waited.
            models.replayed(answer.ms() - (System.currentTimeMillis() - start));
            Files.createDirectories(cache);
            Files.writeString(file, JSON.writeValueAsString(answer));
            return answer.scores();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Saved ask(String question, List<DocChunk> chunks) {
        for (int attempt = 1; ; attempt++) {
            pause(lastCall + MIN_INTERVAL_MS - System.currentTimeMillis());
            lastCall = System.currentTimeMillis();
            try {
                List<Double> scores = reranker.score(question, chunks);
                return new Saved(scores, System.currentTimeMillis() - lastCall);
            } catch (RuntimeException e) {
                if (attempt == MAX_ATTEMPTS || String.valueOf(e.getMessage()).contains("PerDay")) {
                    throw e;
                }
                pause(15_000L * attempt);
            }
        }
    }

    // A failure is an Error: the product survives any exception here and would be measured without its reranker.
    FallbackReranker orFail() {
        return new FallbackReranker(List.of(probability((question, chunks) -> {
            try {
                return score(question, chunks);
            } catch (RuntimeException e) {
                throw new AssertionError("reranker unavailable: " + e.getMessage(), e);
            }
        })));
    }

    private static Reranker probability(BiFunction<String, List<DocChunk>, List<Double>> scores) {
        return new Reranker() {
            @Override
            public List<Double> score(String question, List<DocChunk> chunks) {
                return scores.apply(question, chunks);
            }

            @Override
            public boolean probability() {
                return true;
            }

            @Override
            public String name() {
                return "CachedReranking";
            }
        };
    }

    private static void pause(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
