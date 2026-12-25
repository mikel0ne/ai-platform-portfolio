package io.github.mikel0ne.platform.commons.langfuse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.BaggageBuilder;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

// An eval run as a Langfuse experiment: the golden set is a dataset and each case a trace marked with the
// langfuse.experiment.* attributes of the official SDK; Langfuse v4 in events_only mode ignores dataset-run-items.
// Best effort: if Langfuse fails, the eval goes on without it, because its model calls spend a daily quota.
@Slf4j
public final class LangfuseExperiment {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final String EXPERIMENT = "langfuse.experiment.";
    private static final AttributeKey<String> VERSION = AttributeKey.stringKey("langfuse.version");

    private record Item(String expectedOutput, String metadata) {
    }

    // The comment is the reader's explanation of a failure; null leaves the score without one.
    public record Result(boolean passed, String comment) {
    }

    public record Connection(boolean enabled, String apiEndpoint, String publicKey, String secretKey,
                             String environment, String release, boolean captureContent) {
    }

    private final Connection connection;
    private final Tracer tracer;
    private final BiConsumer<String, Map<String, Result>> scores;
    private final String dataset;
    private final String runName;
    private final String description;
    private final Map<String, String> runMetadata;
    private final Map<String, Item> items = new HashMap<>();
    // The JDK client offers an h2c upgrade by default and Langfuse answers by closing the connection.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private boolean enabled;
    private String datasetId;
    private String experimentId;

    // `scores` receives the trace id and its results by score name.
    public LangfuseExperiment(Connection connection, Tracer tracer, BiConsumer<String, Map<String, Result>> scores,
                              String dataset, String description, String runName, Map<String, String> runMetadata) {
        this.connection = connection;
        this.tracer = tracer;
        this.scores = scores;
        this.dataset = dataset;
        this.runName = runName;
        this.description = description;
        this.runMetadata = Map.copyOf(runMetadata);
        JsonNode stored = connection.enabled() ? ensureDataset() : null;
        if (stored != null) {
            datasetId = stored.path("id").asText();
            experimentId = experimentId(stored.path("projectId").asText(), datasetId, runName);
            enabled = true;
        }
    }

    // Same derivation as the Python SDK, so every resumed session of a run lands in the same experiment.
    static String experimentId(String projectId, String datasetId, String runName) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(json(
                    List.of("langfuse-experiment-v1", projectId, datasetId, runName)).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public String runName() {
        return runName;
    }

    public void upsertItem(String itemId, Object input, Object expectedOutput, Map<String, ?> metadata) {
        if (!enabled()) {
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("datasetName", dataset);
        body.put("id", itemId);
        body.put("input", input);
        body.put("expectedOutput", expectedOutput);
        body.put("metadata", metadata);
        HttpResponse<String> response = send("POST", "/dataset-items", body);
        if (!isSuccess(response)) {
            giveUp("dataset item " + itemId, response);
            return;
        }
        items.put(itemId, new Item(json(expectedOutput), json(metadata)));
    }

    public CaseTrace startCase(String itemId, String traceName, List<String> tags, String input) {
        Span span = tracer.spanBuilder(traceName)
                .setAttribute(LangfuseAttributes.TRACE_NAME, traceName)
                .setAttribute(LangfuseAttributes.OBSERVATION_TYPE, LangfuseAttributes.TYPE_CHAIN)
                .setAttribute(LangfuseAttributes.ENVIRONMENT, connection.environment())
                .setAttribute(LangfuseAttributes.RELEASE, connection.release())
                .setAttribute(LangfuseAttributes.TRACE_TAGS, tags)
                .setAttribute(VERSION, runMetadata.getOrDefault("model", "unknown"))
                .startSpan();
        if (connection.captureContent()) {
            span.setAttribute(LangfuseAttributes.OBSERVATION_INPUT, String.valueOf(input));
        }
        Item item = items.get(itemId);
        Map<String, String> experiment = new LinkedHashMap<>();
        if (enabled() && item != null) {
            experiment.put(EXPERIMENT + "id", experimentId);
            experiment.put(EXPERIMENT + "name", runName);
            experiment.put(EXPERIMENT + "description", description);
            experiment.put(EXPERIMENT + "metadata", json(runMetadata));
            experiment.put(EXPERIMENT + "dataset.id", datasetId);
            experiment.put(EXPERIMENT + "item.id", itemId);
            experiment.put(EXPERIMENT + "item.expected_output", item.expectedOutput());
            experiment.put(EXPERIMENT + "item.metadata", item.metadata());
            experiment.put(EXPERIMENT + "item.root_observation_id", span.getSpanContext().getSpanId());
            experiment.forEach(span::setAttribute);
        }
        return new CaseTrace(span, experiment);
    }

    public final class CaseTrace {

        private final Span span;
        private final Baggage baggage;

        private CaseTrace(Span span, Map<String, String> experiment) {
            this.span = span;
            BaggageBuilder builder = Baggage.builder();
            experiment.forEach(builder::put);
            this.baggage = builder.build();
        }

        // The model call made here becomes a child of the case and, through the baggage, part of the experiment.
        public <T> T within(Supplier<T> work) {
            try (Scope ignored = baggage.storeInContext(Context.current().with(span)).makeCurrent()) {
                return work.get();
            } catch (RuntimeException e) {
                span.setAttribute(LangfuseAttributes.OBSERVATION_LEVEL, LangfuseAttributes.LEVEL_ERROR);
                span.recordException(e);
                span.end();
                throw e;
            }
        }

        public void complete(String output, Map<String, String> metadata, Map<String, Result> results) {
            if (connection.captureContent()) {
                span.setAttribute(LangfuseAttributes.OBSERVATION_OUTPUT, output);
            }
            metadata.forEach((key, value) -> span.setAttribute(LangfuseAttributes.TRACE_METADATA_PREFIX + key,
                    String.valueOf(value)));
            span.end();
            String traceId = traceId();
            if (traceId == null || !enabled()) {
                return;
            }
            scores.accept(traceId, results);
        }

        public void abandon(String reason) {
            span.setAttribute(LangfuseAttributes.OBSERVATION_LEVEL, LangfuseAttributes.LEVEL_ERROR);
            span.setAttribute(LangfuseAttributes.OBSERVATION_STATUS_MESSAGE, reason);
            span.end();
        }

        private String traceId() {
            return span.getSpanContext().isValid() ? span.getSpanContext().getTraceId() : null;
        }
    }

    private JsonNode ensureDataset() {
        String path = "/v2/datasets/" + URLEncoder.encode(dataset, StandardCharsets.UTF_8).replace("+", "%20");
        HttpResponse<String> existing = send("GET", path, null);
        if (isSuccess(existing)) {
            return tree(existing.body());
        }
        if (existing == null || existing.statusCode() != 404) {
            return giveUp("reading dataset " + dataset, existing);
        }
        HttpResponse<String> created = send("POST", "/v2/datasets", Map.of("name", dataset, "description", description));
        if (!isSuccess(created)) {
            return giveUp("creating dataset " + dataset, created);
        }
        return tree(created.body());
    }

    private JsonNode giveUp(String what, HttpResponse<String> response) {
        enabled = false;
        log.warn("Langfuse failed on {} ({}): the eval goes on without uploading its cases", what, describe(response));
        return null;
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static JsonNode tree(String body) {
        try {
            return JSON.readTree(body);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private HttpResponse<String> send(String method, String path, Object body) {
        try {
            HttpRequest.BodyPublisher publisher = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json(body));
            HttpRequest request = HttpRequest.newBuilder(URI.create(connection.apiEndpoint() + path))
                    .timeout(TIMEOUT)
                    .header("Authorization", "Basic " + basicAuth())
                    .header("Content-Type", "application/json")
                    .method(method, publisher)
                    .build();
            try {
                return http.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (IOException staleConnection) {
                return http.send(request, HttpResponse.BodyHandlers.ofString());
            }
        } catch (IOException e) {
            log.warn("Langfuse {} {} failed", method, path, e);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static boolean isSuccess(HttpResponse<String> response) {
        return response != null && response.statusCode() / 100 == 2;
    }

    private static String describe(HttpResponse<String> response) {
        if (response == null) {
            return "no response";
        }
        String text = response.body();
        return response.statusCode() + " " + (text.length() <= 300 ? text : text.substring(0, 300));
    }

    private String basicAuth() {
        return Base64.getEncoder().encodeToString(
                (connection.publicKey() + ":" + connection.secretKey()).getBytes(StandardCharsets.UTF_8));
    }
}
