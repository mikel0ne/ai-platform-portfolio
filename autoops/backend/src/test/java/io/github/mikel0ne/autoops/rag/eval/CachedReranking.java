package io.github.mikel0ne.autoops.rag.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

// The same cross-encoder Weaviate calls, asked directly: it scores each (question, chunk) pair on its own, so a pair
// that several designs share is scored once. On CPU each one takes about a second.
@RequiredArgsConstructor
final class CachedReranking implements DocRetriever {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int BATCH = 5;

    private record Score(double value, long ms) {
    }

    private final DocRetriever delegate;
    private final EvalModels models;
    private final Path cache;
    private final String url;
    // Whether the cross-encoder reads "section + text", as a person would, or the bare text.
    private final Function<DocChunk, String> reading;
    private int scored;

    int takeScored() {
        int count = scored;
        scored = 0;
        return count;
    }

    @Override
    public List<DocChunk> retrieve(String query, int k) {
        return rerank(query, candidates(query, k), k);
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
    public List<DocChunk> rerank(String question, List<DocChunk> chunks, int k) {
        scored += chunks.size();
        List<Score> scores = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i += BATCH) {
            scores.addAll(scores(question, chunks.subList(i, Math.min(i + BATCH, chunks.size())).stream().map(reading).toList()));
        }
        List<Map.Entry<DocChunk, Score>> pairs = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            pairs.add(Map.entry(chunks.get(i), scores.get(i)));
        }
        return pairs.stream().sorted(Comparator.comparingDouble((Map.Entry<DocChunk, Score> p) -> p.getValue().value()).reversed())
                .limit(k).map(Map.Entry::getKey).toList();
    }

    private List<Score> scores(String question, List<String> texts) {
        try {
            List<String> missing = texts.stream().distinct().filter(t -> !Files.exists(file(question, t))).toList();
            long measured = 0;
            if (!missing.isEmpty()) {
                long start = System.currentTimeMillis();
                JsonNode answer = ask(question, missing);
                measured = System.currentTimeMillis() - start;
                Files.createDirectories(cache);
                for (int i = 0; i < missing.size(); i++) {
                    Files.writeString(file(question, missing.get(i)), JSON.writeValueAsString(Map.of(
                            "score", answer.path("scores").path(i).path("score").asDouble(), "ms", measured / missing.size())));
                }
            }
            List<Score> scores = new ArrayList<>();
            long total = 0;
            for (String text : texts) {
                JsonNode saved = JSON.readTree(file(question, text).toFile());
                scores.add(new Score(saved.path("score").asDouble(), saved.path("ms").asLong()));
                total += saved.path("ms").asLong();
            }
            models.replayed(total - measured);
            return scores;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private JsonNode ask(String question, List<String> texts) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url + "/rerank")).timeout(Duration.ofMinutes(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("query", question, "documents", texts))))
                .build();
        try {
            HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode body = JSON.readTree(response.body());
            if (response.statusCode() != 200 || body.path("scores").size() != texts.size()) {
                throw new IOException("reranker answered HTTP " + response.statusCode());
            }
            return body;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private Path file(String question, String text) {
        return cache.resolve(EvalModels.sha(question + "|" + text) + ".json");
    }
}
