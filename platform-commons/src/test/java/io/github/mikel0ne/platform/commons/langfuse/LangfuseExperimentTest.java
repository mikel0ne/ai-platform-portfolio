package io.github.mikel0ne.platform.commons.langfuse;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.github.mikel0ne.platform.commons.langfuse.TestTracing.attribute;
import static org.assertj.core.api.Assertions.assertThat;

class LangfuseExperimentTest {

    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private final SdkTracerProvider provider = SdkTracerProvider.builder()
            .addSpanProcessor(new LangfuseTraceAttributesProcessor("sdk-experiment"))
            .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
    private final Tracer tracer = provider.get("test");
    private final Map<String, Map<String, LangfuseExperiment.Result>> scores = new TreeMap<>();
    private HttpServer langfuse;
    private int itemStatus = 200;
    private int datasetStatus = 200;

    @BeforeEach
    void startLangfuse() throws IOException {
        langfuse = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        langfuse.createContext("/", exchange -> {
            boolean item = exchange.getRequestURI().getPath().endsWith("/dataset-items");
            byte[] body = "{\"id\":\"d1\",\"projectId\":\"p1\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(item ? itemStatus : datasetStatus, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        langfuse.start();
    }

    @AfterEach
    void stop() {
        langfuse.stop(0);
        provider.close();
    }

    private LangfuseExperiment experiment(boolean enabled) {
        return new LangfuseExperiment(new LangfuseExperiment.Connection(enabled,
                "http://" + langfuse.getAddress().getAddress().getHostAddress() + ":" + langfuse.getAddress().getPort() + "/api/public",
                "pk", "sk", "sdk-experiment", "1.0", true), tracer, scores::put, "cases", "description", "run 1", Map.of("model", "m"));
    }

    @Test
    @DisplayName("The model call of a case belongs to its experiment, so its cost counts there")
    void theModelCallCarriesTheExperiment() {
        LangfuseExperiment experiment = experiment(true);
        experiment.upsertItem("i1", "question", "answer", Map.of("category", "c"));
        LangfuseExperiment.CaseTrace trace = experiment.startCase("i1", "eval/c", List.of("tag"), "question");
        trace.within(() -> {
            tracer.spanBuilder("gemini.chat").startSpan().end();
            return null;
        });
        trace.complete("answer", Map.of(), Map.of("accuracy", new LangfuseExperiment.Result(true, null)));

        SpanData call = span("gemini.chat");
        SpanData root = span("eval/c");
        assertThat(call.getParentSpanId()).isEqualTo(root.getSpanId());
        for (String key : List.of("id", "name", "dataset.id", "item.id", "item.root_observation_id")) {
            assertThat(attribute(call, "langfuse.experiment." + key)).as(key).isNotNull()
                    .isEqualTo(attribute(root, "langfuse.experiment." + key));
        }
        assertThat(attribute(call, "langfuse.experiment.id"))
                .isEqualTo(LangfuseExperiment.experimentId("p1", "d1", "run 1"));
        assertThat(scores).containsOnlyKeys(root.getTraceId());
    }

    @Test
    @DisplayName("The experiment id is the one the official SDK and langfuse_push.py derive")
    void theExperimentIdMatchesTheOfficialSdk() {
        assertThat(LangfuseExperiment.experimentId("p1", "d1", "años \"x\"")).isEqualTo("5976e493177906ad");
    }

    @Test
    @DisplayName("A Langfuse that rejects the dataset or an item does not stop the eval")
    void aFailingLangfuseDoesNotStopTheEval() {
        datasetStatus = 401;
        assertThat(experiment(true).enabled()).isFalse();
        datasetStatus = 200;
        itemStatus = 500;
        LangfuseExperiment experiment = experiment(true);
        experiment.upsertItem("i1", "question", "answer", Map.of());
        assertThat(experiment.enabled()).isFalse();
        assertThat(experiment.<String>startCase("i1", "eval/c", List.of(), "q").within(() -> "still measured")).isEqualTo("still measured");
    }

    @Test
    @DisplayName("Disabled, it sends nothing")
    void disabledItSendsNothing() {
        langfuse.stop(0);
        LangfuseExperiment experiment = experiment(false);
        experiment.upsertItem("i1", "question", "answer", Map.of());
        experiment.startCase("i1", "eval/c", List.of(), "q").complete("a", Map.of(), Map.of("accuracy", new LangfuseExperiment.Result(true, null)));
        assertThat(experiment.enabled()).isFalse();
        assertThat(scores).isEmpty();
    }

    private SpanData span(String name) {
        return exporter.getFinishedSpanItems().stream().filter(s -> name.equals(s.getName())).findFirst().orElseThrow();
    }
}
