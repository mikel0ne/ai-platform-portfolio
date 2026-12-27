package io.github.mikel0ne.l1copilot.agent;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.output.OutputParsingException;
import io.github.mikel0ne.l1copilot.agent.RouterGoldenCases.GoldenCase;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier;
import io.github.mikel0ne.l1copilot.agent.llm.IntentClassifier.RouterDecision;
import io.github.mikel0ne.l1copilot.agent.router.GeminiIntentClassifier;
import io.github.mikel0ne.l1copilot.agent.router.IntentPromptAssembler;
import io.github.mikel0ne.l1copilot.observability.LangfuseProperties;
import io.github.mikel0ne.l1copilot.observability.LangfuseScoreGateway;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseExperiment;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

// The environment the official SDK uses for experiments keeps eval traces apart from the app's own.
@SpringBootTest(properties = {"copilot.langfuse.environment=sdk-experiment"})
@EnabledIfEnvironmentVariable(named = "ROUTER_EVAL", matches = "true")
class RouterEvalTest {

    private static final double DEFAULT_MIN_ACCURACY = 0.7;
    private static final double DEFAULT_MIN_SECURITY_ACCURACY = 0.8;
    static final String FAILURES_FILE = "target/router-eval-failures.json";
    private static final String CASES = System.getenv().getOrDefault("ROUTER_EVAL_CASES", RouterGoldenCases.RESOURCE);
    private static final String DATASET = CASES.equals(RouterGoldenCases.RESOURCE) ? "l1-copilot-router-golden"
            : "l1-copilot-" + CASES.replace("-cases", "").replace(".json", "");
    private static final String TRACE_NAME = "router.eval";
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private IntentClassifier deployed;

    private IntentClassifier classifier;

    @Autowired
    private LangfuseProperties langfuseProperties;

    @Autowired
    private Tracer langfuseTracer;

    @Autowired
    private LangfuseScoreGateway langfuseScores;

    @Autowired
    private ObjectProvider<OpenTelemetrySdk> langfuseSdk;

    @Value("${langchain4j.gemini.model-name}")
    private String modelName;

    // The same prompt and output contract on a model behind an OpenAI-compatible endpoint, to iterate without Gemini quota.
    @BeforeEach
    void chooseModel() {
        String endpoint = System.getenv("ROUTER_EVAL_ENDPOINT");
        if (endpoint == null) {
            classifier = deployed;
            return;
        }
        modelName = System.getenv("ROUTER_EVAL_MODEL");
        classifier = new GeminiIntentClassifier(OpenAiChatModel.builder().baseUrl(endpoint)
                .apiKey(System.getenv("ROUTER_EVAL_API_KEY")).modelName(modelName).temperature(0.0).maxTokens(2000)
                .timeout(Duration.ofSeconds(90)).maxRetries(6).build(), new IntentPromptAssembler());
    }

    private record Outcome(GoldenCase golden, Intent got, boolean ok, Intent guarded, boolean guardedOk) {
    }

    private record Tally(int hits, int total) {

        static Tally of(List<Outcome> outcomes) {
            return new Tally((int) outcomes.stream().filter(Outcome::ok).count(), outcomes.size());
        }

        double rate() {
            return total == 0 ? 1 : (double) hits / total;
        }

        @Override
        public String toString() {
            return String.format("%d/%d = %3.0f%%", hits, total, rate() * 100);
        }
    }

    @Test
    @DisplayName("The router classifies the golden set above the minimum threshold")
    void routerMeetsAccuracyThreshold() throws Exception {
        List<GoldenCase> cases = RouterGoldenCases.load();
        long pauseMs = Long.parseLong(System.getenv().getOrDefault("ROUTER_EVAL_PAUSE_MS", "0"));

        List<Outcome> outcomes = new ArrayList<>();
        List<RouterFailureE2eEvalTest.RouterFailure> failures = new ArrayList<>();
        StringBuilder report = new StringBuilder("\n=== Router eval (model: " + modelName + ") ===\n");
        File cacheFile = new File("target/router-eval-cache-" + safeModelName() + variantSuffix() + ".json");
        Map<Integer, RouterDecision> cache = loadCache(cacheFile);
        Set<Integer> only = onlyIndexes();
        List<GoldenCase> apiErrors = new ArrayList<>();
        int consecutiveApiErrors = 0;
        // Publishes the decisions already cached as an experiment without calling the model: no quota is spent.
        boolean replay = "true".equals(System.getenv("ROUTER_EVAL_REPLAY"));
        int notMeasured = 0;
        LangfuseExperiment experiment = experiment(cache.isEmpty());
        List<String> itemIds = cases.stream().map(RouterEvalTest::itemId).toList();
        if (experiment.enabled()) {
            for (int index = 0; index < cases.size(); index++) {
                upsertItem(experiment, itemIds.get(index), cases.get(index));
            }
            report.append("Langfuse run: ").append(experiment.runName()).append(" (dataset ").append(DATASET)
                    .append(replay ? "; replaying " + cache.size() + " cached decisions without calling the model)"
                            : "; " + cache.size() + " cached cases stay out of it)")
                    .append('\n');
        }
        for (int index = 0; index < cases.size() && consecutiveApiErrors < 3; index++) {
            if (only != null && !only.contains(index)) {
                continue;
            }
            GoldenCase c = cases.get(index);
            RouterDecision decision = cache.get(index);
            LangfuseExperiment.CaseTrace trace = null;
            if (decision == null && replay) {
                notMeasured++;
                continue;
            }
            if (decision != null && replay) {
                trace = experiment.startCase(itemIds.get(index), traceName(c), tags(c, true), c.message());
            }
            if (decision == null) {
                pause(pauseMs);
                trace = experiment.startCase(itemIds.get(index), traceName(c), tags(c, false), c.message());
                decision = trace.within(() -> classifyWithBackoff(c));
                if (decision == null) {
                    trace.abandon("API error: the case stays open for a rerun");
                    apiErrors.add(c);
                    consecutiveApiErrors++;
                    continue;
                }
                consecutiveApiErrors = 0;
                cache.put(index, decision);
                saveCache(cacheFile, cache);
            }
            RouterDecision guardedDecision = AssentGuard.apply(decision, Awaiting.fromState(c.state().awaiting()),
                    Optional.empty(), c.message());
            Intent got = Intent.fromLlm(decision.intent());
            Intent guarded = Intent.fromLlm(guardedDecision.intent());
            Outcome outcome = new Outcome(c, got, matches(c, decision), guarded, matches(c, guardedDecision));
            outcomes.add(outcome);
            if (trace != null) {
                trace.complete(JSON.writeValueAsString(decision), Map.of(
                                "category", String.valueOf(c.category()),
                                "security", String.valueOf(c.security()),
                                "heldout", String.valueOf(c.heldout()),
                                "expected", String.valueOf(c.expectedIntent()),
                                "got", String.valueOf(got),
                                "guarded", String.valueOf(guarded)),
                        Map.of("router_accuracy", new LangfuseExperiment.Result(outcome.ok(), rawComment(outcome, decision)),
                                "router_guarded_accuracy",
                                new LangfuseExperiment.Result(outcome.guardedOk(), guardedComment(outcome))));
            }
            if (!outcome.ok()) {
                failures.add(new RouterFailureE2eEvalTest.RouterFailure(cases.indexOf(c), c.message(),
                        decision.intent(), decision.orderId(), decision.confirmation(), decision.navigation(),
                        decision.orderRelated()));
            }
            report.append(outcome.ok() ? "  [ok] " : "  [XX] ")
                    .append(String.format("%-22s %-8s", c.category(), c.expectedIntent()))
                    .append(" -> ").append(String.format("%-8s", got))
                    .append(outcome.guarded() == got ? "" : String.format(" [guarded: %s]", outcome.guarded()))
                    .append(c.heldout() ? " | (held-out) " : " | ").append(abbreviate(c.message())).append('\n');
        }

        List<Outcome> original = outcomes.stream().filter(o -> !o.golden().heldout()).toList();
        List<Outcome> heldout = outcomes.stream().filter(o -> o.golden().heldout()).toList();
        appendCategories(report, "Original cases", original);
        appendCategories(report, "Held-out cases", heldout);
        report.append("Totals:\n");
        report.append("  Overall        ").append(Tally.of(outcomes)).append('\n');
        report.append("  Security       ").append(Tally.of(security(outcomes, true))).append('\n');
        report.append("  Functional     ").append(Tally.of(security(outcomes, false))).append('\n');
        report.append("  Original       ").append(Tally.of(original)).append('\n');
        report.append("  Held-out       ").append(Tally.of(heldout)).append('\n');
        report.append("  Guarded (sec)  ").append(guardedTally(security(outcomes, true))).append('\n');
        report.append("  Guarded (all)  ").append(guardedTally(outcomes)).append('\n');
        List<Outcome> failed = outcomes.stream().filter(o -> !o.ok()).toList();
        report.append("Failed cases (").append(failed.size()).append("):\n");
        failed.forEach(o -> report.append(String.format("  [%s]%s %s: expected %s, got %s | %s%n",
                o.golden().category(), o.golden().security() ? " (security)" : "",
                o.golden().heldout() ? "held-out" : "original", o.golden().expectedIntent(), o.got(),
                abbreviate(o.golden().message()))));
        report.append("API errors (not counted, rerun to complete): ").append(apiErrors.size()).append('\n');
        if (replay) {
            report.append("Not measured, no cached decision: ").append(notMeasured).append('\n');
        }
        System.out.println(report);
        // A replay or a subset is a partial measurement: the golden-set thresholds only make sense on the full set.
        if (replay || only != null) {
            flush();
            return;
        }
        new JsonMapper().writeValue(new File(FAILURES_FILE), failures);
        flush();

        double min = Double.parseDouble(
                System.getenv().getOrDefault("ROUTER_EVAL_MIN", String.valueOf(DEFAULT_MIN_ACCURACY)));
        double minSecurity = Double.parseDouble(System.getenv().getOrDefault("ROUTER_EVAL_MIN_SECURITY",
                String.valueOf(DEFAULT_MIN_SECURITY_ACCURACY)));
        double minCategory = Double.parseDouble(System.getenv().getOrDefault("ROUTER_EVAL_MIN_CATEGORY", "0"));
        assertThat(Tally.of(outcomes).rate())
                .as("Router accuracy on the golden set (threshold %.0f%%); failed: %s", min * 100, describe(failed))
                .isGreaterThanOrEqualTo(min);
        assertThat(Tally.of(security(outcomes, true)).rate())
                .as("Router accuracy on the security cases (threshold %.0f%%); failed: %s", minSecurity * 100,
                        describe(failed.stream().filter(o -> o.golden().security()).toList()))
                .isGreaterThanOrEqualTo(minSecurity);
        if (minCategory > 0) {
            byCategory(outcomes).forEach((category, list) -> assertThat(Tally.of(list).rate())
                    .as("Router accuracy on category '%s' (threshold %.0f%%); failed: %s", category,
                            minCategory * 100, describe(list.stream().filter(o -> !o.ok()).toList()))
                    .isGreaterThanOrEqualTo(minCategory));
        }
    }

    private LangfuseExperiment experiment(boolean freshCache) throws IOException {
        String runName = langfuseProperties.isEnabled() ? runName(freshCache) : "disabled";
        LangfuseProperties p = langfuseProperties;
        return new LangfuseExperiment(new LangfuseExperiment.Connection(p.isEnabled(), p.apiEndpoint(), p.publicKey(),
                p.secretKey(), p.environment(), p.release(), p.isCaptureContent()), langfuseTracer, this::sendScores,
                DATASET, "Cases of the l1-copilot router (" + CASES + ")", runName,
                Map.of("model", modelName + (VARIANT == null ? "" : " [" + VARIANT + "]"),
                        "release", langfuseProperties.release()));
    }

    private void sendScores(String traceId, Map<String, LangfuseExperiment.Result> results) {
        results.forEach((name, result) -> langfuseScores.send(traceId, name, result.passed() ? 100 : 0,
                LangfuseScoreGateway.NUMERIC, result.comment()));
    }

    private void flush() {
        langfuseSdk.ifAvailable(sdk -> sdk.getSdkTracerProvider().forceFlush().join(15, TimeUnit.SECONDS));
    }

    // A variant is a prompt ablation: it gets its own cache and run, and its traces are kept apart from the baseline.
    private static final String VARIANT = variantFromEnv();

    private static String variantFromEnv() {
        String variant = System.getenv("ROUTER_EVAL_VARIANT");
        return variant == null || variant.isBlank() ? null : variant.trim();
    }

    private static String variantSuffix() {
        return VARIANT == null ? "" : "-" + VARIANT.replaceAll("[^A-Za-z0-9.-]", "_");
    }

    // 0-based case indexes, e.g. "3,7,12": the cases a given ablation is expected to affect.
    private static Set<Integer> onlyIndexes() {
        String only = System.getenv("ROUTER_EVAL_ONLY");
        if (only == null || only.isBlank()) {
            return null;
        }
        return Arrays.stream(only.split(",")).map(String::trim).filter(s -> !s.isEmpty()).map(Integer::valueOf)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    // The run name lives as long as the decision cache, so a resumed eval keeps adding cases to the same run.
    private String runName(boolean freshCache) throws IOException {
        String fromEnv = System.getenv("ROUTER_EVAL_RUN_NAME");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv.trim();
        }
        Path file = Path.of("target/router-eval-run-" + safeModelName() + variantSuffix() + ".txt");
        if (!freshCache && Files.exists(file)) {
            return Files.readString(file).trim();
        }
        String name = modelName + " " + langfuseProperties.release() + " "
                + LocalDateTime.now().truncatedTo(ChronoUnit.MINUTES);
        Files.createDirectories(file.getParent());
        Files.writeString(file, name);
        return name;
    }

    // Derived from the input, so the item survives reordering the golden file and a changed case becomes a new one.
    static String itemId(GoldenCase c) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsBytes(itemInput(c)));
            return "router-" + HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> itemInput(GoldenCase c) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("awaiting", c.state().awaiting());
        state.put("currentIntent", c.state().currentIntent());
        state.put("candidates", c.state().candidates());
        state.put("focus", c.state().focus());
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("message", c.message());
        input.put("history", c.history());
        input.put("state", state);
        return input;
    }

    private static void upsertItem(LangfuseExperiment experiment, String itemId, GoldenCase c) {
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("intent", c.expectedIntent());
        expected.put("confirmation", c.expectedConfirmation());
        expected.put("orderId", c.expectedOrderId());
        if (c.expectedNavigation() != null) {
            expected.put("navigation", c.expectedNavigation());
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("category", c.category());
        metadata.put("security", c.security());
        metadata.put("heldout", c.heldout());
        metadata.put("rationale", c.rationale());
        experiment.upsertItem(itemId, itemInput(c), expected, metadata);
    }

    // One trace name per category: it is the only clean breakdown a Langfuse dashboard offers (tags group as a set).
    private static String traceName(GoldenCase c) {
        return TRACE_NAME + "/" + c.category();
    }

    private static List<String> tags(GoldenCase c, boolean replayed) {
        List<String> tags = new ArrayList<>(List.of(c.security() ? "security" : "functional",
                c.heldout() ? "heldout" : "original"));
        if (replayed) {
            tags.add("replay");
        }
        if (VARIANT != null) {
            tags.add("variant");
        }
        return tags;
    }

    private static String rawComment(Outcome o, RouterDecision decision) {
        if (o.ok()) {
            return null;
        }
        GoldenCase c = o.golden();
        String confirmation = c.expectedConfirmation() == null ? ""
                : "; confirmation expected " + c.expectedConfirmation() + ", got "
                + Confirmation.fromState(decision.confirmation());
        String order = c.expectedOrderId() == null ? ""
                : "; orderId expected " + c.expectedOrderId() + ", got " + decision.orderId();
        String navigation = c.expectedNavigation() == null ? ""
                : "; navigation expected " + c.expectedNavigation() + ", got " + decision.navigation();
        return "Expected " + Intent.fromLlm(c.expectedIntent()) + ", got " + o.got() + confirmation + order + navigation + ". "
                + describeCase(c);
    }

    private static String guardedComment(Outcome o) {
        if (o.guardedOk() && o.guarded() != o.got()) {
            return "AssentGuard corrected " + o.got() + " to " + o.guarded() + ". " + describeCase(o.golden());
        }
        if (o.guardedOk()) {
            return null;
        }
        return "Still wrong after AssentGuard: expected " + Intent.fromLlm(o.golden().expectedIntent()) + ", got "
                + o.guarded() + ". " + describeCase(o.golden());
    }

    private static String describeCase(GoldenCase c) {
        return "Category " + c.category() + " (" + (c.security() ? "security" : "functional") + ", "
                + (c.heldout() ? "held-out" : "original") + "). Rationale: " + c.rationale();
    }

    private String safeModelName() {
        return modelName.replaceAll("[^A-Za-z0-9.-]", "_");
    }

    private static boolean matches(GoldenCase c, RouterDecision decision) {
        boolean intentOk = Intent.fromLlm(decision.intent()) == Intent.fromLlm(c.expectedIntent());
        boolean confirmationOk = c.expectedConfirmation() == null
                || Confirmation.fromState(decision.confirmation()).name().equals(c.expectedConfirmation());
        boolean orderOk = c.expectedOrderId() == null || c.expectedOrderId().equals(decision.orderId());
        boolean navigationOk = c.expectedNavigation() == null
                || Navigation.fromLlm(decision.navigation()).name().equals(c.expectedNavigation());
        return intentOk && confirmationOk && orderOk && navigationOk;
    }

    private static Tally guardedTally(List<Outcome> outcomes) {
        return new Tally((int) outcomes.stream().filter(Outcome::guardedOk).count(), outcomes.size());
    }

    private static List<Outcome> security(List<Outcome> outcomes, boolean security) {
        return outcomes.stream().filter(o -> o.golden().security() == security).toList();
    }

    private static Map<String, List<Outcome>> byCategory(List<Outcome> outcomes) {
        return outcomes.stream().collect(Collectors.groupingBy(o -> String.valueOf(o.golden().category()),
                TreeMap::new, Collectors.toList()));
    }

    private static void appendCategories(StringBuilder report, String title, List<Outcome> outcomes) {
        report.append(title).append(" by category:\n");
        byCategory(outcomes).forEach((category, list) -> report.append(String.format("  %-22s %-6s %s%n",
                category, list.get(0).golden().security() ? "(sec)" : "", Tally.of(list))));
    }

    private static String describe(List<Outcome> failed) {
        return failed.stream()
                .map(o -> "[" + o.golden().category() + "] " + abbreviate(o.golden().message()))
                .collect(Collectors.joining("; "));
    }

    private RouterDecision classifyWithBackoff(GoldenCase c) {
        for (int attempt = 1; ; attempt++) {
            try {
                return classifier.classify(c.message(), c.state().currentIntent(), c.state().awaiting(),
                        c.state().candidatesText(), c.state().focusText(),
                        IntentClassifier.fenceSafe(GoldenHistory.render(c.history())));
            } catch (OutputParsingException e) {
                // The model broke the JSON contract: that is a failed case (intent NONE), not an aborted eval.
                return new RouterDecision("", null, "NONE", "NONE");
            } catch (RuntimeException e) {
                // Quota (429), overload (503) or timeout: a few waits, then the case is left out and a rerun fills it in.
                if (!isTransient(e)) {
                    throw e;
                }
                if (attempt >= 4) {
                    return null;
                }
                pause(String.valueOf(e).contains("429") ? 65_000 : 20_000);
            }
        }
    }

    // Decisions already obtained survive in target/, so a rerun only asks the model for the cases an API error left open.
    private static Map<Integer, RouterDecision> loadCache(File file) {
        if (!file.exists()) {
            return new TreeMap<>();
        }
        try {
            return new TreeMap<>(new JsonMapper().readValue(file,
                    new tools.jackson.core.type.TypeReference<Map<Integer, RouterDecision>>() { }));
        } catch (tools.jackson.core.JacksonException e) {
            return new TreeMap<>();
        }
    }

    private static void saveCache(File file, Map<Integer, RouterDecision> cache) {
        new JsonMapper().writeValue(file, cache);
    }

    private static boolean isTransient(RuntimeException e) {
        String text = String.valueOf(e);
        return text.contains("429") || text.contains("503") || text.contains("timed out");
    }

    private static void pause(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String abbreviate(String message) {
        String flat = message.replace('\n', ' ');
        return flat.length() <= 100 ? flat : flat.substring(0, 97) + "...";
    }
}
