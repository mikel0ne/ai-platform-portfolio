package io.github.mikel0ne.autoops.rag.eval;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import io.github.mikel0ne.autoops.rag.Chunk;
import io.github.mikel0ne.autoops.rag.Chunker;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.EmbeddingInput;
import io.github.mikel0ne.autoops.rag.WeaviateGateway;
import io.github.mikel0ne.autoops.rag.eval.RetrievalMetrics.GoldenCase;
import io.github.mikel0ne.autoops.rag.rerank.FallbackReranker;
import io.github.mikel0ne.autoops.rag.source.SourceDocument;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseChatModelListener;
import io.opentelemetry.api.trace.Tracer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

// Shared by the opt-in RAG evaluations: the frozen corpus, the golden sets, the model cache and the result files.
final class RagEvalSupport {

    static final int K = 5;
    static final String BASE_URL = "https://github.com/mikel0ne/ai-platform-portfolio/blob/main/";
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private static final Pattern H1 = Pattern.compile("(?m)^#\\s+(.+)$");
    private static final Map<String, String> SETS = Map.of("golden", "rag-golden-set.json", "hard", "rag-golden-hard.json", "blind", "rag-golden-blind.json",
            "blind2", "rag-golden-blind-v2.json", "review", "rag-golden-review.json", "parts", "rag-golden-parts.json", "compound", "rag-golden-compound.json",
            "synthetic", "rag-synthetic.json", "vague", "rag-golden-vague.json",
            "vague3", "rag-golden-vague3.json");

    private RagEvalSupport() {
    }

    @TestConfiguration
    static class Models {

        @Bean
        static EvalModels evalModels(Environment environment) {
            return new EvalModels(work().resolve("cache"), environment.getRequiredProperty("autoops.llm.chat-model-name"),
                    environment.getRequiredProperty("autoops.llm.embedding-model-name"),
                    environment.getRequiredProperty("autoops.translation.model"),
                    environment.getRequiredProperty("autoops.question-parts.split-model"),
                    Map.of("graderDecisions", environment.getRequiredProperty("autoops.grader.decision-model"),
                            "partsDecisions", environment.getRequiredProperty("autoops.question-parts.decision-model")));
        }

        // Any OpenAI-compatible endpoint, to compare two designs when the daily quota of the deployed model is gone.
        @Bean
        @Primary
        @ConditionalOnProperty("RAG_EVAL_ENDPOINT")
        ChatModel evalChatModel(Environment environment, Tracer langfuseTracer) {
            return OpenAiChatModel.builder().baseUrl(environment.getRequiredProperty("RAG_EVAL_ENDPOINT")).apiKey(environment.getRequiredProperty("RAG_EVAL_API_KEY"))
                    .modelName(environment.getRequiredProperty("autoops.llm.chat-model-name")).temperature(0.0).maxTokens(4000).timeout(Duration.ofSeconds(120)).maxRetries(0)
                    .listeners(List.of(new LangfuseChatModelListener(langfuseTracer, "eval", true))).build();
        }

        // The deployed reranker alone, without its backup. Its scores are saved, so a run can be repeated.
        @Bean
        @Primary
        FallbackReranker cachedReranker(WeaviateGateway gateway, EvalModels models) {
            return reranking(gateway, models).orFail();
        }
    }

    static CachedReranking reranking(WeaviateGateway gateway, EvalModels models) {
        return new CachedReranking(gateway, models, work().resolve("cache").resolve("rerank-decision2-scores"), env("GEMINI_API_KEY", "none"),
                env("AUTOOPS_RERANKER_DECISIONMODEL", "gemini-decision-2"));
    }

    // Rerankers of earlier designs are no longer served: a new run keeps what they measured on the same corpus and vectors.
    static Map<String, Map<String, Object>> earlierArms(Path file, String embeddingModel) throws IOException {
        Map<String, Map<String, Object>> arms = new HashMap<>();
        if (!Files.exists(file)) {
            return arms;
        }
        JsonNode saved = JSON.readTree(file.toFile());
        if (saved.path("corpusCommit").asText().equals(corpusCommit()) && saved.path("embeddingModel").asText("gemini-embedding-2").equals(embeddingModel)
                && saved.path("embeddingFormat").asText().equals(embeddingFormat(embeddingModel))) {
            saved.path("cases").forEach(row -> arms.put(row.path("query").asText(), JSON.convertValue(row.path("arms"), new TypeReference<LinkedHashMap<String, Object>>() {
            })));
        }
        return arms;
    }

    // What the question is embedded with around its words: vectors of two formats are not comparable. Empty for the plain text.
    static String embeddingFormat(String embeddingModel) {
        return EmbeddingInput.query(embeddingModel, "").strip();
    }

    static Path scripts() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.isDirectory(dir.resolve("scripts").resolve("eval"))) {
            dir = dir.getParent();
        }
        if (dir == null) {
            throw new IllegalStateException("scripts/eval not found above " + Path.of("").toAbsolutePath());
        }
        return dir.resolve("scripts").resolve("eval");
    }

    static Path work() {
        return scripts().resolve("out").resolve("rag");
    }

    static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    static String setName() {
        return env("RAG_EVAL_SET", "golden");
    }

    static List<GoldenCase> cases(String set) throws IOException {
        try (InputStream in = new ClassPathResource(SETS.get(set)).getInputStream()) {
            return new ObjectMapper().readValue(in, new TypeReference<>() {
            });
        }
    }

    // RAG_EVAL_QUERIES: a JSON list of questions, measured in that order instead of the whole set.
    static List<GoldenCase> chosen(List<GoldenCase> cases) throws IOException {
        String file = System.getenv("RAG_EVAL_QUERIES");
        if (file == null) {
            return cases;
        }
        List<String> queries = JSON.readValue(Path.of(file).toFile(), new TypeReference<>() {
        });
        return queries.stream().map(q -> cases.stream().filter(c -> c.query().equals(q)).findFirst().orElseThrow()).toList();
    }

    static String corpusCommit() throws IOException {
        Path file = work().resolve("commit.txt");
        return Files.exists(file) ? Files.readString(file).trim() : "unknown";
    }

    static List<Chunk> corpusChunks(String folder, int maxChars, int overlapChars) throws IOException {
        Path root = work().resolve(folder);
        List<Chunk> chunks = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return chunks;
        }
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".md")).sorted().toList()) {
                String path = root.relativize(file).toString().replace('\\', '/');
                String content = Files.readString(file, StandardCharsets.UTF_8);
                Matcher h1 = H1.matcher(content);
                String title = h1.find() ? h1.group(1).trim() : path;
                chunks.addAll(Chunker.splitDocument(new SourceDocument("ai-platform-portfolio:" + path, title, path, "git",
                        BASE_URL + path, content), maxChars, overlapChars));
            }
        }
        return chunks;
    }

    static Map<String, String> promptHashes() throws IOException {
        Map<String, String> hashes = new LinkedHashMap<>();
        for (String name : List.of("crag_grade.txt", "crag_rewrite.txt", "chat_answer.txt")) {
            try (InputStream in = new ClassPathResource("prompts/" + name).getInputStream()) {
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
                hashes.put(name, EvalModels.sha(text).substring(0, 12));
            }
        }
        return hashes;
    }

    // The local reranker runs on CPU and keeps working on requests whose client gave up: wait for it to drain.
    static <T> T patient(Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException e) {
                if (attempt == 6 || !e.toString().contains("Weaviate failed")) {
                    throw e;
                }
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    static Map<String, EvalModels.Reformulations> reformulations(String arm) throws IOException {
        Path file = scripts().resolve("results").resolve("rag-" + arm + "-" + setName() + ".json");
        Map<String, EvalModels.Reformulations> found = new LinkedHashMap<>();
        if (!Files.exists(file)) {
            return found;
        }
        for (JsonNode run : JSON.readTree(file.toFile()).path("cases")) {
            List<EvalModels.Exchange> rewrites = new ArrayList<>();
            for (JsonNode call : run.path("calls")) {
                String output = call.path("output").asText();
                if ("rewrite".equals(call.path("role").asText())) {
                    rewrites.add(new EvalModels.Exchange("rewrite", call.path("ms").asLong(), call.path("in").asInt(),
                            call.path("out").asInt(), output));
                }
            }
            found.put(run.path("query").asText(), new EvalModels.Reformulations(rewrites));
        }
        return found;
    }

    static boolean outOfQuota(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (String.valueOf(cause.getMessage()).contains("PerDay")) {
                return true;
            }
        }
        return false;
    }

    static List<String> references(List<DocChunk> chunks) {
        return chunks.stream().map(c -> c.source() + " · " + c.section()).toList();
    }

    static void write(Path file, Object value) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, JSON.writeValueAsString(value).replace("\r\n", "\n") + "\n", StandardCharsets.UTF_8);
    }
}
