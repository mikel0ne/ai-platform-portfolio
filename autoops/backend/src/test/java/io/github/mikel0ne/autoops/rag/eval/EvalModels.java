package io.github.mikel0ne.autoops.rag.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import io.github.mikel0ne.autoops.llm.decision.DecisionModel;
import io.github.mikel0ne.autoops.llm.decision.GeminiDecisionClient.Decisions;
import io.github.mikel0ne.autoops.rag.crag.TranslationModel;
import io.github.mikel0ne.autoops.rag.parts.SplitModel;
import org.springframework.beans.factory.config.BeanPostProcessor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

// Every model answer is kept on disk, so a run cut short by the daily quota resumes where it stopped and two arms
// that ask the same thing get the same answer: their difference is the change under test, not sampling noise.
final class EvalModels implements BeanPostProcessor {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MIN_INTERVAL_MS = 4_300;
    private static final int MAX_ATTEMPTS = 5;

    record Exchange(String role, long ms, int inputTokens, int outputTokens, String output) {
    }

    record Reformulations(List<Exchange> rewrites) {
    }

    private final Path cache;
    private final String chatModelName;
    private final String embeddingModelName;
    private final String translationModelName;
    private final String splitModelName;
    private final Map<String, String> decisionModelNames;
    private final List<Exchange> exchanges = new ArrayList<>();
    private Map<String, Reformulations> pinned = Map.of();
    private Reformulations current;
    private int rewrites;
    private long waitedMs;
    private long replayedMs;
    private long lastCall;
    // RAG_EVAL_MAX_CALLS: the share of the daily quota this run may spend, retries included.
    private final int maxCalls = Integer.parseInt(RagEvalSupport.env("RAG_EVAL_MAX_CALLS", "2147483647"));
    private int calls;
    private IllegalStateException unavailable;

    EvalModels(Path cache, String chatModelName, String embeddingModelName, String translationModelName, String splitModelName,
               Map<String, String> decisionModelNames) {
        this.cache = cache;
        this.chatModelName = chatModelName;
        this.embeddingModelName = embeddingModelName;
        this.translationModelName = translationModelName;
        this.splitModelName = splitModelName;
        this.decisionModelNames = decisionModelNames;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof ChatModel chat) {
            return new RecordingChatModel(chat, chatModelName);
        }
        if (bean instanceof TranslationModel translation) {
            return new TranslationModel(new RecordingChatModel(translation.chat(), translationModelName));
        }
        if (bean instanceof SplitModel split) {
            return new SplitModel(new RecordingChatModel(split.chat(), splitModelName));
        }
        if (bean instanceof DecisionModel decisions && decisions.available()) {
            return new RecordingDecisionModel(decisions, decisionModelNames.get(beanName));
        }
        if (bean instanceof EmbeddingModel embedding) {
            return new CachedEmbeddingModel(embedding, beanName.startsWith("query") ? "query" : "doc");
        }
        return bean;
    }

    // Searching with the reformulations another run already used leaves the code as the only difference between both.
    void pin(Map<String, Reformulations> reformulations) {
        pinned = reformulations;
    }

    synchronized void startCase(String query) {
        current = pinned.get(query);
        rewrites = 0;
        exchanges.clear();
        waitedMs = 0;
        replayedMs = 0;
        unavailable = null;
    }

    // A retry that only looks for something better survives a failed search: the product may, the measurement may not.
    synchronized void failIfUnavailable() {
        if (unavailable != null) {
            throw unavailable;
        }
    }

    synchronized List<Exchange> exchanges() {
        return List.copyOf(exchanges);
    }

    synchronized void replayed(long ms) {
        replayedMs += ms;
    }

    // What the user would have waited: quota pauses out, the recorded time of replayed answers in.
    synchronized long adjusted(long elapsedMs) {
        return elapsedMs - waitedMs + replayedMs;
    }

    // As langchain4j reads it: whatever the model wrote around the object is ignored, and a broken one is no answer.
    static ObjectNode json(String text) {
        try {
            return (ObjectNode) JSON.readTree(text.substring(Math.max(0, text.indexOf('{')), text.lastIndexOf('}') + 1));
        } catch (IOException | RuntimeException e) {
            return JSON.createObjectNode();
        }
    }

    static String sha(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String roleOf(String prompt) {
        if (prompt.contains("Eres el evaluador")) return "grade";
        if (prompt.contains("Las dos líneas:")) return "rewrite";
        return prompt.contains("asistente de documentación interna") ? "answer" : "other";
    }

    private synchronized void pace() {
        long pause = lastCall + MIN_INTERVAL_MS - System.currentTimeMillis();
        if (pause > 0) {
            sleep(pause);
        }
        lastCall = System.currentTimeMillis();
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        synchronized (this) {
            waitedMs += ms;
        }
    }

    private final class RecordingChatModel implements ChatModel {

        private final ChatModel delegate;

        private final String modelName;

        private RecordingChatModel(ChatModel delegate, String modelName) {
            this.modelName = modelName;
            this.delegate = delegate;
        }

        @Override
        public ChatRequestParameters defaultRequestParameters() {
            return delegate.defaultRequestParameters();
        }

        @Override
        public Set<Capability> supportedCapabilities() {
            return delegate.supportedCapabilities();
        }

        @Override
        public ChatResponse chat(ChatRequest request) {
            String prompt = request.messages().toString();
            Exchange rewrite = "rewrite".equals(roleOf(prompt)) ? pinnedRewrite() : null;
            if (rewrite != null) {
                return ChatResponse.builder().aiMessage(AiMessage.from(rewrite.output())).build();
            }
            Path file = cache.resolve("chat-whole").resolve(sha(modelName + "|" + prompt + "|" + request.responseFormat()) + ".json");
            try {
                if (Files.exists(file)) {
                    JsonNode saved = JSON.readTree(file.toFile());
                    synchronized (EvalModels.this) {
                        replayedMs += saved.path("ms").asLong();
                    }
                    return record(prompt, saved);
                }
                ObjectNode saved = ask(request);
                Files.createDirectories(file.getParent());
                JSON.writeValue(file.toFile(), saved);
                return record(prompt, saved);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private ObjectNode ask(ChatRequest request) {
            for (int attempt = 1; ; attempt++) {
                if (calls++ >= maxCalls) {
                    // Read as a spent daily quota: the case is reported as not measured and a later run resumes it.
                    throw new IllegalStateException("model unavailable: call budget reached (PerDay)");
                }
                pace();
                long start = System.currentTimeMillis();
                try {
                    ChatResponse response = delegate.chat(request);
                    TokenUsage usage = response.tokenUsage();
                    return JSON.createObjectNode()
                            .put("ms", System.currentTimeMillis() - start)
                            .put("in", usage == null || usage.inputTokenCount() == null ? 0 : usage.inputTokenCount())
                            .put("out", usage == null || usage.outputTokenCount() == null ? 0 : usage.outputTokenCount())
                            .put("text", response.aiMessage().text());
                } catch (RuntimeException e) {
                    synchronized (EvalModels.this) {
                        waitedMs += System.currentTimeMillis() - start;
                    }
                    if (attempt == MAX_ATTEMPTS || String.valueOf(e.getMessage()).contains("PerDay")) {
                        // Not a LangChain4jException: the product answers something without its model, and that is not what is measured.
                        throw new IllegalStateException("model unavailable: " + e.getMessage(), e);
                    }
                    sleep(20_000L * attempt);
                }
            }
        }

        private Exchange pinnedRewrite() {
            synchronized (EvalModels.this) {
                if (current == null || rewrites == current.rewrites().size()) {
                    return null;
                }
                Exchange rewrite = current.rewrites().get(rewrites++);
                exchanges.add(rewrite);
                replayedMs += rewrite.ms();
                return rewrite;
            }
        }

        private ChatResponse record(String prompt, JsonNode saved) throws IOException {
            String text = saved.path("text").asText();
            synchronized (EvalModels.this) {
                exchanges.add(new Exchange(roleOf(prompt), saved.path("ms").asLong(), saved.path("in").asInt(),
                        saved.path("out").asInt(), text));
            }
            return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
        }
    }

    // The product grades with the chat model when the decision one fails: measured together, the two would be told apart by nobody.
    private final class RecordingDecisionModel implements DecisionModel {

        private static final ObjectMapper SORTED = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        private final DecisionModel delegate;
        private final String modelName;

        private RecordingDecisionModel(DecisionModel delegate, String modelName) {
            this.delegate = delegate;
            this.modelName = modelName;
        }

        @Override
        public Decisions decide(String step, String input, Map<String, Object> questions) {
            try {
                Path file = cache.resolve("decisions").resolve(sha(modelName + "|" + input + "|" + SORTED.writeValueAsString(questions)) + ".json");
                if (!Files.exists(file)) {
                    Decisions answered = ask(step, input, questions);
                    Files.createDirectories(file.getParent());
                    JSON.writeValue(file.toFile(), answered);
                }
                return JSON.readValue(file.toFile(), Decisions.class);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private Decisions ask(String step, String input, Map<String, Object> questions) {
            for (int attempt = 1; ; attempt++) {
                try {
                    return delegate.decide(step, input, questions);
                } catch (RuntimeException e) {
                    if (attempt == MAX_ATTEMPTS) {
                        synchronized (EvalModels.this) {
                            unavailable = new IllegalStateException("decision model unavailable (PerDay): " + e.getMessage(), e);
                            throw unavailable;
                        }
                    }
                    sleep(20_000L * attempt);
                }
            }
        }
    }

    private final class CachedEmbeddingModel implements EmbeddingModel {

        private static final int BATCH = 50;
        private final EmbeddingModel delegate;
        private final String task;

        private CachedEmbeddingModel(EmbeddingModel delegate, String task) {
            this.delegate = delegate;
            this.task = task;
        }

        private Path file(TextSegment segment) {
            return cache.resolve("embeddings").resolve(sha(embeddingModelName + "|" + task + "|" + segment.text()) + ".f32");
        }

        @Override
        public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
            try {
                List<TextSegment> missing = segments.stream().filter(s -> !Files.exists(file(s))).distinct().toList();
                Files.createDirectories(cache.resolve("embeddings"));
                for (int from = 0; from < missing.size(); from += BATCH) {
                    List<TextSegment> batch = missing.subList(from, Math.min(from + BATCH, missing.size()));
                    List<Embedding> vectors = delegate.embedAll(batch).content();
                    for (int i = 0; i < batch.size(); i++) {
                        write(file(batch.get(i)), vectors.get(i).vector());
                    }
                }
                List<Embedding> all = new ArrayList<>(segments.size());
                for (TextSegment segment : segments) {
                    all.add(Embedding.from(read(file(segment))));
                }
                return Response.from(all);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (LangChain4jException e) {
                // The product degrades to a keyword search here; measured as if it were the hybrid one it would be a lie.
                synchronized (EvalModels.this) {
                    unavailable = new IllegalStateException("embedding unavailable: " + e.getMessage(), e);
                    throw unavailable;
                }
            }
        }

        private static void write(Path file, float[] vector) throws IOException {
            ByteBuffer buffer = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            buffer.asFloatBuffer().put(vector);
            Files.write(file, buffer.array());
        }

        private static float[] read(Path file) throws IOException {
            ByteBuffer buffer = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
            float[] vector = new float[buffer.remaining() / Float.BYTES];
            buffer.asFloatBuffer().get(vector);
            return vector;
        }
    }
}
