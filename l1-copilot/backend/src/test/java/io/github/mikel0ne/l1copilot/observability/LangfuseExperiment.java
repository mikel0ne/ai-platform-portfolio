package io.github.mikel0ne.l1copilot.observability;

import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.BaggageBuilder;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

// An eval run as a Langfuse experiment: the golden set is a dataset and each case a trace marked with the
// langfuse.experiment.* attributes of the official SDK; Langfuse v4 in events_only mode ignores dataset-run-items.
@Slf4j
public final class LangfuseExperiment {

    private static final JsonMapper JSON = new JsonMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final String EXPERIMENT = "langfuse.experiment.";
    private static final AttributeKey<String> VERSION = AttributeKey.stringKey("langfuse.version");

    private record Item(String expectedOutput, String metadata) {
    }

    // The comment is the reader's explanation of a failure; null leaves the score without one.
    public record Result(boolean passed, String comment) {
    }

    private final LangfuseProperties properties;
    private final Tracer tracer;
    private final LangfuseScoreGateway scores;
    private final OpenTelemetrySdk sdk;
    private final String dataset;
    private final String runName;
    private final String description;
    private final Map<String, String> runMetadata;
    private final Map<String, Item> items = new HashMap<>();
    private final HttpClient http = LangfuseScoreGateway.http11Client();
    private String datasetId;
    private String experimentId;

    public LangfuseExperiment(LangfuseProperties properties, Tracer tracer, LangfuseScoreGateway scores,
                              OpenTelemetrySdk sdk, String dataset, String description, String runName,
                              Map<String, String> runMetadata) {
        this.properties = properties;
        this.tracer = tracer;
        this.scores = scores;
        this.sdk = sdk;
        this.dataset = dataset;
        this.runName = runName;
        this.description = description;
        this.runMetadata = Map.copyOf(runMetadata);
        if (enabled()) {
            JsonNode stored = ensureDataset();
            datasetId = stored.path("id").asString();
            experimentId = experimentId(stored.path("projectId").asString(), datasetId, runName);
        }
    }

    // Same derivation as the Python SDK, so every resumed session of a run lands in the same experiment.
    static String experimentId(String projectId, String datasetId, String runName) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(
                    List.of("langfuse-experiment-v1", projectId, datasetId, runName)));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public boolean enabled() {
        return properties.isEnabled() && sdk != null;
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
            throw new IllegalStateException("Langfuse rejected dataset item " + itemId + ": " + describe(response));
        }
        items.put(itemId, new Item(JSON.writeValueAsString(expectedOutput), JSON.writeValueAsString(metadata)));
    }

    public CaseTrace startCase(String itemId, String traceName, List<String> tags, String input) {
        Span span = tracer.spanBuilder(traceName)
                .setAttribute(LangfuseAttributes.TRACE_NAME, traceName)
                .setAttribute(LangfuseAttributes.OBSERVATION_TYPE, LangfuseAttributes.TYPE_CHAIN)
                .setAttribute(LangfuseAttributes.ENVIRONMENT, properties.environment())
                .setAttribute(LangfuseAttributes.RELEASE, properties.release())
                .setAttribute(LangfuseAttributes.TRACE_TAGS, tags)
                .setAttribute(VERSION, runMetadata.getOrDefault("model", "unknown"))
                .startSpan();
        if (properties.isCaptureContent()) {
            span.setAttribute(LangfuseAttributes.OBSERVATION_INPUT, String.valueOf(input));
        }
        Item item = items.get(itemId);
        Map<String, String> experiment = new LinkedHashMap<>();
        if (enabled() && item != null) {
            experiment.put(EXPERIMENT + "id", experimentId);
            experiment.put(EXPERIMENT + "name", runName);
            experiment.put(EXPERIMENT + "description", description);
            experiment.put(EXPERIMENT + "metadata", JSON.writeValueAsString(runMetadata));
            experiment.put(EXPERIMENT + "dataset.id", datasetId);
            experiment.put(EXPERIMENT + "item.id", itemId);
            experiment.put(EXPERIMENT + "item.expected_output", item.expectedOutput());
            experiment.put(EXPERIMENT + "item.metadata", item.metadata());
            experiment.put(EXPERIMENT + "item.root_observation_id", span.getSpanContext().getSpanId());
            experiment.forEach(span::setAttribute);
        }
        return new CaseTrace(span, experiment);
    }

    public void flush() {
        if (sdk != null) {
            sdk.getSdkTracerProvider().forceFlush().join(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }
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
            if (properties.isCaptureContent()) {
                span.setAttribute(LangfuseAttributes.OBSERVATION_OUTPUT, output);
            }
            metadata.forEach((key, value) -> span.setAttribute(LangfuseAttributes.TRACE_METADATA_PREFIX + key,
                    String.valueOf(value)));
            span.end();
            String traceId = traceId();
            if (traceId == null || !enabled()) {
                return;
            }
            results.forEach((name, result) -> scores.send(traceId, name, result.passed() ? 100 : 0,
                    LangfuseScoreGateway.NUMERIC, result.comment()));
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
            return JSON.readTree(existing.body());
        }
        if (existing == null || existing.statusCode() != 404) {
            throw new IllegalStateException("Could not read Langfuse dataset " + dataset + ": " + describe(existing));
        }
        HttpResponse<String> created = send("POST", "/v2/datasets", Map.of("name", dataset, "description", description));
        if (!isSuccess(created)) {
            throw new IllegalStateException("Could not create Langfuse dataset " + dataset + ": " + describe(created));
        }
        return JSON.readTree(created.body());
    }

    private HttpResponse<String> send(String method, String path, Object body) {
        try {
            HttpRequest.BodyPublisher publisher = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body));
            HttpRequest request = HttpRequest.newBuilder(URI.create(properties.apiEndpoint() + path))
                    .timeout(TIMEOUT)
                    .header("Authorization", "Basic " + basicAuth())
                    .header("Content-Type", "application/json")
                    .method(method, publisher)
                    .build();
            return http.send(request, HttpResponse.BodyHandlers.ofString());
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
                (properties.publicKey() + ":" + properties.secretKey()).getBytes(StandardCharsets.UTF_8));
    }
}
