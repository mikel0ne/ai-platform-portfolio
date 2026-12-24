package io.github.mikel0ne.autoops.rag;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.embedding.EmbeddingModel;
import io.github.mikel0ne.platform.commons.langfuse.LangfuseAttributes;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.weaviate.client.WeaviateClient;
import io.weaviate.client.base.Result;
import io.weaviate.client.v1.batch.model.ObjectGetResponse;
import io.weaviate.client.v1.data.model.WeaviateObject;
import io.weaviate.client.v1.filters.Operator;
import io.weaviate.client.v1.filters.WhereFilter;
import io.weaviate.client.v1.graphql.model.GraphQLResponse;
import io.weaviate.client.v1.graphql.query.argument.HybridArgument;
import io.weaviate.client.v1.graphql.query.argument.SortArgument;
import io.weaviate.client.v1.graphql.query.argument.SortOrder;
import io.weaviate.client.v1.graphql.query.argument.WhereArgument;
import io.weaviate.client.v1.graphql.query.fields.Field;
import io.weaviate.client.v1.schema.model.Property;
import io.weaviate.client.v1.schema.model.WeaviateClass;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Component
@Slf4j
@RequiredArgsConstructor
public class WeaviateGateway implements DocRetriever {

    static final String TEXT = "text";
    private static final String TITLE = "title";
    private static final String SOURCE = "source";
    private static final String SECTION = "section";
    private static final String URL = "url";
    private static final String ORIGIN = "origin";
    private static final String DOC_ID = "docId";
    private static final String HASH = "hash";
    private static final String ORDER = "order";
    private static final String SECTION_CHARS = "sectionChars";

    private static final List<String> RESULT_PROPERTIES =
            List.of(TEXT, TITLE, SOURCE, SECTION, URL, ORIGIN, DOC_ID, SECTION_CHARS, ORDER);

    private static final Duration RATE_LIMIT_PAUSE = Duration.ofSeconds(60);
    private static final int MAX_RATE_LIMIT_RETRIES = 10;
    // Below the 100-content limit of Gemini batchEmbedContents.
    private static final int EMBEDDING_BATCH_SIZE = 50;
    private static final int EXISTING_DOCS_LIMIT = 10_000;

    private final WeaviateClient client;
    // Gemini embeds documents and queries with different task types (RETRIEVAL_DOCUMENT vs RETRIEVAL_QUERY).
    private final ObjectProvider<EmbeddingModel> docEmbeddingModel;
    @Qualifier("queryEmbeddingModel")
    private final ObjectProvider<EmbeddingModel> queryEmbeddingModel;
    private final WeaviateProperties props;
    private final CragProperties crag;
    private final LangfuseTracing tracing;

    public void ensureSchema() {
        Result<Boolean> exists = client.schema().exists().withClassName(props.className()).run();
        failOnError("checking the schema", exists);
        if (Boolean.TRUE.equals(exists.getResult())) {
            return;
        }
        WeaviateClass clazz = WeaviateClass.builder()
                .className(props.className())
                .description("Internal documentation chunks indexed by AutoOps")
                .vectorizer("none")
                .moduleConfig(Map.of("reranker-transformers", Map.of()))
                .properties(List.of(
                        textProperty(TEXT, null),
                        textProperty(TITLE, null),
                        textProperty(SOURCE, "field"),
                        textProperty(SECTION, null),
                        textProperty(URL, "field"),
                        textProperty(ORIGIN, "field"),
                        textProperty(DOC_ID, "field"),
                        textProperty(HASH, "field"),
                        Property.builder().name(ORDER).dataType(List.of("int")).build(),
                        Property.builder().name(SECTION_CHARS).dataType(List.of("int")).build()))
                .build();
        Result<Boolean> created = client.schema().classCreator().withClass(clazz).run();
        failOnError("creating class " + props.className(), created);
        log.info("Weaviate schema created: class {}", props.className());
    }

    private static Property textProperty(String name, String tokenization) {
        return Property.builder().name(name).dataType(List.of("text")).tokenization(tokenization).build();
    }

    public void dropSchema() {
        client.schema().classDeleter().withClassName(props.className()).run();
    }

    // Upserts first (chunk ids are stable per document position) and only then removes what the new
    // version no longer has, so a failure halfway never leaves a document deleted. The scope is the origin
    // (and optionally a docId prefix) that this batch is the complete picture of.
    public int ingest(List<Chunk> chunks, String origin, String docIdPrefix) {
        if (chunks.isEmpty()) {
            return 0;
        }
        EmbeddingModel embedder = docEmbeddingModel.getObject();
        List<Embedding> embeddings = new ArrayList<>(chunks.size());
        for (int from = 0; from < chunks.size(); from += EMBEDDING_BATCH_SIZE) {
            int to = Math.min(from + EMBEDDING_BATCH_SIZE, chunks.size());
            embeddings.addAll(embedWithRetry(embedder, chunks.subList(from, to)));
        }

        for (int from = 0; from < chunks.size(); from += EMBEDDING_BATCH_SIZE) {
            int to = Math.min(from + EMBEDDING_BATCH_SIZE, chunks.size());
            insert(chunks.subList(from, to), embeddings.subList(from, to));
        }

        chunkCounts(chunks).forEach(this::deleteChunksFrom);
        List<String> existing = existingDocIds(origin, docIdPrefix);
        List<String> stale = staleDocIds(existing, chunks);
        stale.forEach(this::deleteDocument);

        log.info("Weaviate ingestion: {} chunks inserted into {}, {} removed documents",
                chunks.size(), props.className(), stale.size());
        return chunks.size();
    }

    static Map<String, Integer> chunkCounts(List<Chunk> chunks) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        chunks.forEach(c -> counts.merge(c.docId(), 1, Integer::sum));
        return counts;
    }

    static List<String> staleDocIds(List<String> existing, List<Chunk> chunks) {
        Set<String> current = chunks.stream().map(Chunk::docId).collect(Collectors.toSet());
        return existing.stream().filter(id -> !current.contains(id)).toList();
    }

    List<String> existingDocIds(String origin, String docIdPrefix) {
        WhereFilter byOrigin = WhereFilter.builder().path(ORIGIN).operator(Operator.Equal).valueText(origin).build();
        WhereFilter filter = docIdPrefix == null ? byOrigin : WhereFilter.builder()
                .operator(Operator.And)
                .operands(new WhereFilter[]{byOrigin, WhereFilter.builder().path(DOC_ID).operator(Operator.Like)
                        .valueText(docIdPrefix + "*").build()})
                .build();
        Result<GraphQLResponse> result = client.graphQL().get()
                .withClassName(props.className())
                .withWhere(WhereArgument.builder().filter(filter).build())
                .withLimit(EXISTING_DOCS_LIMIT)
                .withFields(Field.builder().name(DOC_ID).build())
                .run();
        failOnError("listing the indexed documents of " + origin, result);
        List<DocChunk> rows = parse(result.getResult());
        if (rows.size() >= EXISTING_DOCS_LIMIT) {
            log.warn("More than {} chunks indexed for {}: skipping the removal of vanished documents",
                    EXISTING_DOCS_LIMIT, origin);
            return List.of();
        }
        return rows.stream().map(DocChunk::docId).distinct().toList();
    }

    void deleteChunksFrom(String docId, int firstStaleOrder) {
        WhereFilter filter = WhereFilter.builder()
                .operator(Operator.And)
                .operands(new WhereFilter[]{
                        WhereFilter.builder().path(DOC_ID).operator(Operator.Equal).valueText(docId).build(),
                        WhereFilter.builder().path(ORDER).operator(Operator.GreaterThanEqual)
                                .valueInt(firstStaleOrder).build()})
                .build();
        failOnError("deleting the stale chunks of " + docId, client.batch().objectsBatchDeleter()
                .withClassName(props.className()).withWhere(filter).run());
    }

    void deleteDocument(String docId) {
        Result<?> result = client.batch().objectsBatchDeleter()
                .withClassName(props.className())
                .withWhere(WhereFilter.builder().path(DOC_ID).operator(Operator.Equal).valueText(docId).build())
                .run();
        failOnError("deleting the chunks of " + docId, result);
    }

    private List<Embedding> embedWithRetry(EmbeddingModel embedder, List<Chunk> batch) {
        List<TextSegment> segments = batch.stream()
                .map(c -> TextSegment.from(props.contextualEmbeddings() ? contextual(c) : c.text())).toList();
        for (int attempt = 1; ; attempt++) {
            try {
                return embedder.embedAll(segments).content();
            } catch (RuntimeException e) {
                if (!isRateLimited(e) || attempt > MAX_RATE_LIMIT_RETRIES) {
                    throw e;
                }
                log.warn("429 on embedding (Gemini rate limit), retry {}/{} in {}s",
                        attempt, MAX_RATE_LIMIT_RETRIES, RATE_LIMIT_PAUSE.getSeconds());
                sleepSeconds(RATE_LIMIT_PAUSE.getSeconds());
            }
        }
    }

    public static String contextual(Chunk c) {
        String title = c.title() == null || c.section().startsWith(c.title()) ? "" : c.title() + " > ";
        return title + c.section() + "\n" + c.text();
    }

    void insert(List<Chunk> batch, List<Embedding> embeddings) {
        WeaviateObject[] objects = new WeaviateObject[batch.size()];
        for (int i = 0; i < batch.size(); i++) {
            objects[i] = toObject(batch.get(i), embeddings.get(i));
        }
        Result<ObjectGetResponse[]> result = client.batch().objectsBatcher().withObjects(objects).run();
        failOnError("inserting chunks", result);
        for (ObjectGetResponse response : result.getResult()) {
            if (response.getResult() != null && response.getResult().getErrors() != null) {
                throw new IllegalStateException("Weaviate rejected chunk " + response.getId() + ": "
                        + response.getResult().getErrors());
            }
        }
    }

    private WeaviateObject toObject(Chunk c, Embedding embedding) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(TEXT, c.text());
        properties.put(TITLE, c.title());
        properties.put(SOURCE, c.source());
        properties.put(SECTION, c.section());
        properties.put(URL, c.url());
        properties.put(ORIGIN, c.origin());
        properties.put(DOC_ID, c.docId());
        properties.put(HASH, c.hash());
        properties.put(ORDER, c.order());
        properties.put(SECTION_CHARS, c.sectionChars());

        return WeaviateObject.builder()
                .id(objectId(props.className(), c))
                .className(props.className())
                .properties(properties)
                .vector(toFloatArray(embedding))
                .build();
    }

    static String objectId(String className, Chunk c) {
        return objectId(className, c.docId(), c.order());
    }

    private static String objectId(String className, String docId, int order) {
        return UUID.nameUUIDFromBytes((className + "|" + docId + "|" + order)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    static boolean isRateLimited(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof RateLimitException) {
                return true;
            }
        }
        return false;
    }

    @Override
    public List<DocChunk> retrieve(String query, int k) {
        return traced("weaviate.retrieve",
                "{\"query\":\"" + jsonEscape(query) + "\",\"k\":" + k + ",\"alpha\":" + crag.alpha() + "}",
                () -> doRetrieve(query, k));
    }

    private List<DocChunk> doRetrieve(String query, int k) {
        return hybridSearch(query, k, searchFields(query));
    }

    // Without quota the keyword search answers at once: retrying a 429 only makes the user wait for the same result.
    private Embedding embedQuery(String query) {
        Span span = tracing.child("embed.query", LangfuseAttributes.TYPE_SPAN);
        EmbeddingModel model = queryEmbeddingModel.getObject();
        try {
            return model.embed(query).content();
        } catch (RateLimitException e) {
            tracing.fail(span, e);
            throw e;
        } catch (LangChain4jException e) {
            return model.embed(query).content();
        } finally {
            span.end();
        }
    }

    // The embedding quota is separate from the chat one: without it the keyword half of the search still answers.
    HybridArgument hybridArgument(String query) {
        try {
            Embedding queryVector = embedQuery(query);
            return HybridArgument.builder()
                    .query(query)
                    .vector(toFloatArray(queryVector))
                    .alpha(crag.alpha().floatValue())
                    .build();
        } catch (LangChain4jException e) {
            log.warn("Query embedding unavailable ({}): searching by keywords only", e.getClass().getSimpleName());
            Span.current().setAttribute(LangfuseAttributes.OBSERVATION_METADATA_PREFIX + "keywordOnly", "true");
            return HybridArgument.builder().query(query).alpha(0f).build();
        }
    }

    private List<DocChunk> hybridSearch(String query, int limit, Field[] fields) {
        Result<GraphQLResponse> result = client.graphQL().get()
                .withClassName(props.className())
                .withHybrid(hybridArgument(query))
                .withLimit(limit)
                .withFields(fields)
                .run();
        failOnError("searching Weaviate", result);

        return parse(result.getResult());
    }

    @Override
    public List<DocChunk> candidates(String query, int limit) {
        return traced("weaviate.candidates",
                "{\"query\":\"" + jsonEscape(query) + "\",\"limit\":" + limit + ",\"alpha\":" + crag.alpha() + "}",
                () -> hybridSearch(query, limit, scoreFields()));
    }

    // Weaviate only reranks inside a query, so the fused chunks are fetched again by id with the question attached.
    @Override
    public List<DocChunk> rerank(String question, List<DocChunk> chunks, int k) {
        if (chunks.isEmpty()) {
            return chunks;
        }
        return traced("weaviate.rerank",
                "{\"question\":\"" + jsonEscape(question) + "\",\"candidates\":" + chunks.size() + ",\"k\":" + k + "}",
                () -> doRerank(question, chunks, k));
    }

    private List<DocChunk> doRerank(String question, List<DocChunk> chunks, int k) {
        String[] ids = chunks.stream().map(c -> objectId(props.className(), c.docId(), c.order())).toArray(String[]::new);
        Result<GraphQLResponse> result = client.graphQL().get()
                .withClassName(props.className())
                .withWhere(WhereArgument.builder().filter(WhereFilter.builder()
                        .path("id").operator(Operator.ContainsAny).valueText(ids).build()).build())
                .withLimit(ids.length)
                .withFields(searchFields(question))
                .run();
        failOnError("reranking", result);
        return parse(result.getResult()).stream()
                .sorted(Comparator.comparingDouble(DocChunk::score).reversed())
                .limit(k)
                .toList();
    }

    @Override
    public List<DocChunk> fullSection(String docId, String section) {
        return traced("weaviate.fullSection",
                "{\"docId\":\"" + jsonEscape(docId) + "\",\"section\":\"" + jsonEscape(section) + "\"}",
                () -> doFullSection(docId, section));
    }

    private List<DocChunk> doFullSection(String docId, String section) {
        WhereFilter filter = WhereFilter.builder()
                .path(DOC_ID)
                .operator(Operator.Equal)
                .valueText(docId)
                .build();
        SortArgument byOrder = SortArgument.builder()
                .path(new String[]{ORDER})
                .order(SortOrder.asc)
                .build();

        Result<GraphQLResponse> result = client.graphQL().get()
                .withClassName(props.className())
                .withWhere(WhereArgument.builder().filter(filter).build())
                .withSort(byOrder)
                .withFields(resultFields())
                .run();
        failOnError("fetching the section of " + docId, result);

        return parse(result.getResult()).stream()
                .filter(c -> c.section().equals(section))
                .toList();
    }

    @Override
    public List<DocChunk> neighboursInSection(String docId, String section, int order, int radius) {
        return traced("weaviate.neighboursInSection",
                "{\"docId\":\"" + jsonEscape(docId) + "\",\"section\":\"" + jsonEscape(section)
                        + "\",\"order\":" + order + ",\"radius\":" + radius + "}",
                () -> doNeighboursInSection(docId, section, order, radius));
    }

    private List<DocChunk> doNeighboursInSection(String docId, String section, int order, int radius) {
        WhereFilter filter = WhereFilter.builder()
                .operator(Operator.And)
                .operands(new WhereFilter[]{
                        WhereFilter.builder().path(DOC_ID).operator(Operator.Equal).valueText(docId).build(),
                        WhereFilter.builder().path(ORDER).operator(Operator.GreaterThanEqual)
                                .valueInt(order - radius).build(),
                        WhereFilter.builder().path(ORDER).operator(Operator.LessThanEqual)
                                .valueInt(order + radius).build()
                })
                .build();
        SortArgument byOrder = SortArgument.builder()
                .path(new String[]{ORDER})
                .order(SortOrder.asc)
                .build();

        Result<GraphQLResponse> result = client.graphQL().get()
                .withClassName(props.className())
                .withWhere(WhereArgument.builder().filter(filter).build())
                .withSort(byOrder)
                .withFields(resultFields())
                .run();
        failOnError("fetching neighbours of " + docId, result);

        return parse(result.getResult()).stream()
                .filter(c -> c.section().equals(section))
                .toList();
    }

    // Retriever span whose output is references and scores, never the text.
    private List<DocChunk> traced(String name, String input, Supplier<List<DocChunk>> retrieval) {
        Span span = tracing.child(name, LangfuseAttributes.TYPE_RETRIEVER);
        tracing.input(span, input);
        try (Scope ignored = span.makeCurrent()) {
            List<DocChunk> chunks = retrieval.get();
            span.setAttribute(LangfuseAttributes.OBSERVATION_METADATA_PREFIX + "chunks", String.valueOf(chunks.size()));
            tracing.output(span, compact(chunks));
            return chunks;
        } catch (RuntimeException e) {
            tracing.fail(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    static String compact(List<DocChunk> chunks) {
        return chunks.stream()
                .map(c -> c.source() + " · " + c.section() + " (" + c.score() + ")")
                .collect(Collectors.joining("\n"));
    }

    static String jsonEscape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private static Field[] resultFields() {
        return RESULT_PROPERTIES.stream().map(name -> Field.builder().name(name).build()).toArray(Field[]::new);
    }

    static Field[] searchFields(String query) {
        return withAdditional(Field.builder().name("score").build(),
                Field.builder().name(rerankExpression(query)).build());
    }

    private static Field[] scoreFields() {
        return withAdditional(Field.builder().name("score").build());
    }

    private static Field[] withAdditional(Field... metadata) {
        Field additional = Field.builder().name("_additional").fields(metadata).build();
        Field[] fields = Arrays.copyOf(resultFields(), RESULT_PROPERTIES.size() + 1);
        fields[RESULT_PROPERTIES.size()] = additional;
        return fields;
    }

    static String rerankExpression(String query) {
        return "rerank(property: \"" + TEXT + "\" query: \"" + escape(query) + "\") { score }";
    }

    @SuppressWarnings("unchecked")
    private List<DocChunk> parse(GraphQLResponse response) {
        List<DocChunk> chunks = new ArrayList<>();
        Object data = response == null ? null : response.getData();
        if (!(data instanceof Map<?, ?> dataMap)) {
            return chunks;
        }
        Object get = dataMap.get("Get");
        if (!(get instanceof Map<?, ?> getMap)) {
            return chunks;
        }
        Object rows = getMap.get(props.className());
        if (!(rows instanceof List<?> list)) {
            return chunks;
        }
        for (Object row : list) {
            if (!(row instanceof Map<?, ?> obj)) {
                continue;
            }
            String text = str(obj.get(TEXT));
            String title = str(obj.get(TITLE));
            String source = str(obj.get(SOURCE));
            String section = str(obj.get(SECTION));
            String url = str(obj.get(URL));
            String origin = str(obj.get(ORIGIN));
            String docId = str(obj.get(DOC_ID));
            int sectionChars = intOf(obj.get(SECTION_CHARS));
            int order = intOf(obj.get(ORDER));
            double score = scoreOf((Map<String, Object>) obj.get("_additional"));
            chunks.add(new DocChunk(text, title, source, section, url, origin, score, docId, sectionChars, order));
        }
        return chunks;
    }

    @SuppressWarnings("unchecked")
    private static double scoreOf(Map<String, Object> additional) {
        if (additional == null) {
            return 0.0;
        }
        Object rerank = additional.get("rerank");
        if (rerank instanceof List<?> rerankList && !rerankList.isEmpty()
                && rerankList.get(0) instanceof Map<?, ?> first) {
            Double s = toDouble(first.get("score"));
            if (s != null) {
                return s;
            }
        }
        Double hybrid = toDouble(additional.get("score"));
        return hybrid == null ? 0.0 : hybrid;
    }

    private static int intOf(Object value) {
        Double d = toDouble(value);
        return d == null ? 0 : d.intValue();
    }

    private static void sleepSeconds(long seconds) {
        try {
            Thread.sleep(seconds * 1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ingestion interrupted while waiting to retry Gemini", e);
        }
    }

    private static Float[] toFloatArray(Embedding embedding) {
        float[] v = embedding.vector();
        Float[] boxed = new Float[v.length];
        for (int i = 0; i < v.length; i++) {
            boxed[i] = v[i];
        }
        return boxed;
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    private static Double toDouble(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        if (o instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replaceAll("\\s+", " ");
    }

    private static void failOnError(String action, Result<?> result) {
        if (result.hasErrors()) {
            throw new IllegalStateException("Weaviate failed " + action + ": " + result.getError());
        }
    }
}
