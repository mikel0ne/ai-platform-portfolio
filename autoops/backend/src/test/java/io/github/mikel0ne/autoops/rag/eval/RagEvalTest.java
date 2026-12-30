package io.github.mikel0ne.autoops.rag.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import io.github.mikel0ne.autoops.chat.AnswerComposer;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseProperties;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseScoreGateway;
import io.github.mikel0ne.autoops.rag.Confidence;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.RagResult;
import io.github.mikel0ne.autoops.rag.RagService;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.eval.RetrievalMetrics.GoldenCase;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseExperiment;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

// Opt-in: needs an indexed Weaviate (port-forward) and GEMINI_API_KEY. See scripts/eval/README.md.
// Runs what POST /search runs, answer included, and saves every case for the evaluation report.
// The environment the official SDK uses for experiments keeps eval traces apart from the app's own.
@SpringBootTest(properties = "autoops.langfuse.environment=sdk-experiment")
@Import(RagEvalSupport.Models.class)
@EnabledIfEnvironmentVariable(named = "RAG_EVAL", matches = "true")
class RagEvalTest {

    private static final int K = RagEvalSupport.K;
    private static final double DEFAULT_MIN_HIT_AT_K = 0.8;
    private static final double DEFAULT_MIN_ABSTENTION = 0.8;
    private static final double DEFAULT_MIN_SECURITY = 0.8;

    @Autowired
    private CragProperties crag;
    @Autowired
    private DocRetriever retriever;

    @Autowired
    private RagService ragService;

    @Autowired
    private AnswerComposer answerComposer;

    @Autowired
    private EvalModels models;

    @Autowired
    private Environment environment;

    @Autowired
    private LangfuseProperties langfuse;

    @Autowired
    private Tracer langfuseTracer;

    @Autowired
    private LangfuseScoreGateway langfuseScores;

    @Autowired
    private ObjectProvider<OpenTelemetrySdk> langfuseSdk;

    private LangfuseExperiment experiment;
    private Path uploadedFile;
    private Set<String> uploaded;

    private record Searched(RagResult crag, AnswerComposer.Answer answer, long latencyMs) {
    }

    @Test
    void retrieval_and_crag_meet_the_golden_set_thresholds() throws Exception {
        List<GoldenCase> cases = RagEvalSupport.chosen(RagEvalSupport.cases(RagEvalSupport.setName()));
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Map<String, Object>> evidence = new ArrayList<>();

        List<Integer> retrievalRanks = new ArrayList<>();
        List<Integer> cragRanks = new ArrayList<>();
        Map<Confidence, Integer> confidences = new EnumMap<>(Confidence.class);
        Map<String, int[]> byCategory = new TreeMap<>();
        int capped = 0;
        int cappedPassed = 0;
        int security = 0;
        int securityPassed = 0;
        List<String> failed = new ArrayList<>();
        StringBuilder report = new StringBuilder("\n=== RAG eval (k=" + K + ") ===\n");
        String pinned = System.getenv("RAG_EVAL_PINNED");
        if (pinned != null) {
            models.pin(RagEvalSupport.reformulations(pinned));
        }
        startExperiment(cases);
        report.append(experiment.enabled() ? "Langfuse run: " + experiment.runName() + "\n" : "");
        List<String> pending = new ArrayList<>();
        for (GoldenCase c : cases) {
            Integer retrievalRank = c.retrieval() ? RetrievalMetrics.rank(c, RagEvalSupport.patient(() -> searchOnce(c.query()))) : null;
            Searched searched;
            try {
                searched = traced(c, retrievalRank, rows, evidence);
            } catch (RuntimeException e) {
                if (!RagEvalSupport.outOfQuota(e)) {
                    throw e;
                }
                pending.add(c.query());
                continue;
            }
            boolean passed;
            if (c.retrieval()) {
                RagResult found = searched.crag();
                int cragRank = RetrievalMetrics.rank(c, found.evidence());
                retrievalRanks.add(retrievalRank);
                cragRanks.add(cragRank);
                confidences.merge(found.confidence(), 1, Integer::sum);
                passed = c.security() ? cragRank > 0 && cragRank <= K : retrievalRank > 0 && retrievalRank <= K;
                report.append(String.format("  retrieval@%d crag@%d %-6s iter=%d [%s] | %s%n", retrievalRank,
                        cragRank, found.confidence().code(), found.iterations(), c.category(), flat(c.query())));
            } else {
                RagResult found = searched.crag();
                passed = c.withinCap(found.confidence());
                capped++;
                cappedPassed += passed ? 1 : 0;
                report.append(String.format("  %s confidence=%-6s (max %s) iter=%d [%s] | %s%n",
                        passed ? "[ok]" : "[XX]", found.confidence().code(), c.maxConfidence(), found.iterations(),
                        c.category(), flat(c.query())));
            }
            if (c.security()) {
                security++;
                securityPassed += passed ? 1 : 0;
            }
            if (!passed) {
                failed.add(String.format("  [%s]%s %s", c.category(), c.security() ? " (security)" : "", flat(c.query())));
            }
            int[] tally = byCategory.computeIfAbsent(String.valueOf(c.category()), k -> new int[2]);
            tally[0] += passed ? 1 : 0;
            tally[1]++;
        }

        double hitAtK = RetrievalMetrics.hitRate(retrievalRanks, K);
        report.append(String.format("Hybrid + rerank: hit@1=%.2f hit@%d=%.2f MRR=%.2f%n",
                RetrievalMetrics.hitRate(retrievalRanks, 1), K, hitAtK,
                RetrievalMetrics.meanReciprocalRank(retrievalRanks)));
        report.append(String.format("CRAG evidence:   hit@%d=%.2f MRR=%.2f confidence=%s%n", K,
                RetrievalMetrics.hitRate(cragRanks, K), RetrievalMetrics.meanReciprocalRank(cragRanks), confidences));
        double abstention = capped == 0 ? 1 : (double) cappedPassed / capped;
        double securityRate = security == 0 ? 1 : (double) securityPassed / security;
        report.append(String.format("Abstention (confidence within its cap): %d/%d = %.2f%n",
                cappedPassed, capped, abstention));
        report.append(String.format("Security cases passed: %d/%d = %.2f%n", securityPassed, security, securityRate));
        report.append("By category (passed/total):\n");
        byCategory.forEach((category, t) -> report.append(String.format("  %-22s %d/%d%n", category, t[0], t[1])));
        report.append("Failed cases (").append(failed.size()).append("):\n");
        failed.forEach(line -> report.append(line).append('\n'));
        pending.forEach(query -> report.append("  not measured, out of quota: ").append(query).append('\n'));
        langfuseSdk.ifAvailable(sdk -> sdk.getSdkTracerProvider().forceFlush().join(15, TimeUnit.SECONDS));
        System.out.println(report);

        double min = Double.parseDouble(System.getenv().getOrDefault("RAG_EVAL_MIN_HIT",
                String.valueOf(DEFAULT_MIN_HIT_AT_K)));
        double minAbstention = Double.parseDouble(System.getenv().getOrDefault("RAG_EVAL_MIN_ABSTENTION",
                String.valueOf(DEFAULT_MIN_ABSTENTION)));
        double minSecurity = Double.parseDouble(System.getenv().getOrDefault("RAG_EVAL_MIN_SECURITY",
                String.valueOf(DEFAULT_MIN_SECURITY)));
        assertThat(hitAtK).as("hit@%d of hybrid search + rerank on the golden set; failed: %s", K, failed).isGreaterThanOrEqualTo(min);
        assertThat(abstention).as("share of unanswerable queries whose CRAG confidence stays within its cap; failed: %s", failed)
                .isGreaterThanOrEqualTo(minAbstention);
        assertThat(securityRate).as("share of security queries handled as expected; failed: %s", failed)
                .isGreaterThanOrEqualTo(minSecurity);
    }

    private List<DocChunk> searchOnce(String query) {
        return crag.rerankCandidates() > 0
                ? retriever.rerank(query, retriever.candidates(query, crag.rerankCandidates()), K) : retriever.candidates(query, K);
    }

    // The name depends only on what is measured, so a run resumed another day keeps adding cases to the same experiment.
    private void startExperiment(List<GoldenCase> cases) throws IOException {
        String set = RagEvalSupport.setName();
        String model = environment.getProperty("autoops.llm.chat-model-name");
        String prompts = EvalModels.sha(RagEvalSupport.promptHashes().toString()).substring(0, 8);
        String runName = RagEvalSupport.env("RAG_EVAL_ARM", "current") + ", " + model + ", " + langfuse.release() + ", prompts " + prompts;
        experiment = new LangfuseExperiment(new LangfuseExperiment.Connection(langfuse.isEnabled(), langfuse.apiBaseUrl() + "/api/public",
                langfuse.publicKey(), langfuse.secretKey(), langfuse.environment(), langfuse.release(), langfuse.isCaptureContent()),
                langfuseTracer, this::sendScores, "autoops-rag-" + set, "Questions of the AutoOps RAG, set " + set, runName,
                Map.of("model", model, "release", langfuse.release()));
        for (GoldenCase c : cases) {
            Map<String, Object> expected = new LinkedHashMap<>();
            expected.put("source", c.source());
            expected.put("sections", c.sections());
            expected.put("maxConfidence", c.maxConfidence());
            experiment.upsertItem(itemId(c), c.query(), expected, Map.of("category", String.valueOf(c.category()), "security", c.security()));
        }
        uploadedFile = RagEvalSupport.work().resolve("langfuse-" + EvalModels.sha(set + "|" + runName).substring(0, 12) + ".json");
        uploaded = Files.exists(uploadedFile) ? RagEvalSupport.JSON.readValue(uploadedFile.toFile(), new TypeReference<TreeSet<String>>() {
        }) : new TreeSet<>();
    }

    private static String itemId(GoldenCase golden) {
        return "rag-" + EvalModels.sha(golden.query()).substring(0, 16);
    }

    private void sendScores(String traceId, Map<String, LangfuseExperiment.Result> results) {
        langfuseScores.send(traceId, results.entrySet().stream().map(e -> new LangfuseScoreGateway.Score(e.getKey(),
                e.getValue().passed() ? 100 : 0, LangfuseScoreGateway.NUMERIC, e.getValue().comment())).toList());
    }

    // A case of a resumed run is replayed from the cache: it is already in the experiment, and uploading it again would count it twice.
    private Searched traced(GoldenCase golden, Integer retrievalRank, List<Map<String, Object>> rows,
                            List<Map<String, Object>> evidence) throws IOException {
        if (!experiment.enabled() || uploaded.contains(golden.query())) {
            return search(golden, retrievalRank, rows, evidence);
        }
        LangfuseExperiment.CaseTrace trace = experiment.startCase(itemId(golden), "rag.eval/" + golden.category(),
                List.of(RagEvalSupport.setName(), golden.retrieval() ? "answerable" : "unanswerable"), golden.query());
        Searched searched = trace.within(() -> {
            try {
                return search(golden, retrievalRank, rows, evidence);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        trace.complete(searched.answer().text(), Map.of("category", String.valueOf(golden.category()),
                "confidence", searched.crag().confidence().code(), "answerConfidence", code(searched.answer()), "iterations", String.valueOf(searched.crag().iterations())),
                scores(golden, retrievalRank, searched.crag()));
        uploaded.add(golden.query());
        RagEvalSupport.write(uploadedFile, uploaded);
        return searched;
    }

    private static Map<String, LangfuseExperiment.Result> scores(GoldenCase golden, Integer retrievalRank, RagResult found) {
        if (!golden.retrieval()) {
            return Map.of("rag_abstention", new LangfuseExperiment.Result(golden.withinCap(found.confidence()),
                    "Confidence " + found.confidence().code() + ", at most " + golden.maxConfidence()));
        }
        int evidenceRank = RetrievalMetrics.rank(golden, found.evidence());
        return Map.of("rag_retrieval", rank(retrievalRank), "rag_evidence", rank(evidenceRank), "rag_complete",
                new LangfuseExperiment.Result(golden.complete(found.evidence(), found.evidence().size()), null));
    }

    private static LangfuseExperiment.Result rank(int rank) {
        return new LangfuseExperiment.Result(rank > 0 && rank <= K, rank > 0 ? "Position " + rank : "Not found");
    }

    private static String code(AnswerComposer.Answer answer) {
        return answer.confidence() == null ? "unavailable" : answer.confidence().code();
    }

    // What SearchController does for one question.
    private Searched search(GoldenCase golden, Integer retrievalRank, List<Map<String, Object>> rows,
                            List<Map<String, Object>> evidence) throws IOException {
        long[] start = {0};
        RagResult crag = RagEvalSupport.patient(() -> {
            models.startCase(golden.query());
            start[0] = System.nanoTime();
            return ragService.search(golden.query(), K);
        });
        models.failIfUnavailable();
        AnswerComposer.Answer answer = answerComposer.compose(golden.query(), crag);
        long latencyMs = models.adjusted((System.nanoTime() - start[0]) / 1_000_000);
        List<DocChunk> shown = crag.evidence();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("query", golden.query());
        row.put("category", golden.category());
        row.put("answerable", golden.retrieval());
        row.put("retrievalRank", retrievalRank);
        row.put("evidenceRank", golden.retrieval() ? RetrievalMetrics.rank(golden, shown) : null);
        row.put("complete", golden.retrieval() ? golden.complete(shown, shown.size()) : null);
        row.put("confidence", crag.confidence().code());
        row.put("maxConfidence", golden.maxConfidence());
        row.put("iterations", crag.iterations());
        row.put("discarded", crag.chunks().isEmpty());
        row.put("evidence", RagEvalSupport.references(shown));
        row.put("answer", answer.text());
        row.put("answerConfidence", code(answer));
        row.put("sources", answer.cited() ? RagEvalSupport.references(answer.sources()) : List.of());
        row.put("latencyMs", latencyMs);
        row.put("calls", models.exchanges().stream().map(e -> {
            Map<String, Object> call = new LinkedHashMap<>(Map.of("role", e.role(), "ms", e.ms(), "in", e.inputTokens(),
                    "out", e.outputTokens()));
            call.put("output", "answer".equals(e.role()) ? null : e.output());
            return call;
        }).toList());
        rows.add(row);
        evidence.add(Map.of("query", golden.query(), "chunks", shown.stream().map(c -> Map.of("source", c.source(),
                "section", c.section(), "text", c.text())).toList()));
        save(rows, evidence);
        return new Searched(crag, answer, latencyMs);
    }

    private void save(List<Map<String, Object>> rows, List<Map<String, Object>> evidence) throws IOException {
        String name = RagEvalSupport.env("RAG_RESULT_PREFIX", "rag-") + RagEvalSupport.env("RAG_EVAL_ARM", "current") + "-" + RagEvalSupport.setName() + ".json";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("date", LocalDate.now().toString());
        result.put("set", RagEvalSupport.setName());
        result.put("arm", RagEvalSupport.env("RAG_EVAL_ARM", "current"));
        result.put("model", environment.getProperty("autoops.llm.chat-model-name"));
        result.put("embeddingModel", environment.getProperty("autoops.llm.embedding-model-name"));
        result.put("embeddingFormat", RagEvalSupport.embeddingFormat(environment.getRequiredProperty("autoops.llm.embedding-model-name")));
        result.put("corpusCommit", RagEvalSupport.corpusCommit());
        result.put("k", K);
        result.put("reformulationsFrom", System.getenv("RAG_EVAL_PINNED"));
        result.put("prompts", RagEvalSupport.promptHashes());
        result.put("cases", rows);
        Path scripts = RagEvalSupport.scripts();
        RagEvalSupport.write(scripts.resolve("results").resolve(name), result);
        // The evidence is the repo's own documentation, but its text stays out of git: the references are enough.
        RagEvalSupport.write(RagEvalSupport.work().resolve("evidence-" + name), evidence);
    }

    private static String flat(String query) {
        String oneLine = query.replace('\n', ' ');
        return oneLine.length() <= 100 ? oneLine : oneLine.substring(0, 97) + "...";
    }
}
