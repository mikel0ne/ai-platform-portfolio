package io.github.mikel0ne.autoops.rag.eval;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.service.AiServices;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.Chunk;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.github.mikel0ne.autoops.rag.WeaviateGateway;
import io.github.mikel0ne.autoops.rag.WeaviateProperties;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.github.mikel0ne.autoops.rag.crag.llm.QueryVariantGenerator;
import io.github.mikel0ne.autoops.rag.crag.nodes.RrfFusion;
import io.github.mikel0ne.autoops.rag.eval.RetrievalMetrics.GoldenCase;
import io.weaviate.client.WeaviateClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;

// Which retrieval design finds the right section, with no LLM grading involved. Opt-in, on Weaviate classes of its own.
@SpringBootTest
@Import(RagEvalSupport.Models.class)
class RagRetrievalEvalTest {

    private static final int K = RagEvalSupport.K;
    private static final int MAX_CHARS = 2000;
    private static final int OVERLAP_CHARS = 200;
    // What gets the "title > section" prefix: nothing, only the embedded text, or the stored text as well.
    private static final String PLAIN = "RagEvalPlain";
    private static final String CONTEXT_VECTOR = "RagEvalContextVector";
    private static final String CONTEXT_TEXT = "RagEvalContextText";
    // The same corpus plus out/rag/corpus-extra: documents about to be published, such as a translation of indexed ones.
    private static final String EXTRA = "RagEvalExtra";

    @Autowired
    private WeaviateClient client;
    @Autowired
    private ObjectProvider<EmbeddingModel> embeddings;
    @Autowired
    @Qualifier("queryEmbeddingModel")
    private ObjectProvider<EmbeddingModel> queryEmbeddings;
    @Autowired
    private ObjectProvider<ChatModel> chatModel;
    @Autowired
    private WeaviateProperties weaviate;
    @Autowired
    private LangfuseTracing tracing;
    @Autowired
    private EvalModels models;

    // Another embedding model needs indexes of its own: RAG_CLASS_SUFFIX keeps them apart.
    private static String indexName(String className) {
        return className + RagEvalSupport.env("RAG_CLASS_SUFFIX", "");
    }

    private CachedReranking retriever(String className, double alpha) {
        return RagEvalSupport.reranking(gateway(className, alpha), models);
    }

    private WeaviateGateway gateway(String className, double alpha) {
        return new WeaviateGateway(client, embeddings, queryEmbeddings,
                new WeaviateProperties(weaviate.scheme(), weaviate.host(), weaviate.port(), indexName(className), CONTEXT_VECTOR.equals(className)),
                new CragProperties(K, 2, alpha, 3, 12, 3), tracing);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RAG_INDEX", matches = ".+")
    void builds_the_experimental_indexes() throws Exception {
        List<Chunk> chunks = RagEvalSupport.corpusChunks("corpus", MAX_CHARS, OVERLAP_CHARS);
        List<Chunk> prefixed = chunks.stream().map(c -> new Chunk(WeaviateGateway.contextual(c), c.docId(), c.title(), c.source(),
                c.section(), c.url(), c.origin(), c.order(), c.hash(), c.sectionChars())).toList();
        List<Chunk> extended = new ArrayList<>(chunks);
        extended.addAll(RagEvalSupport.corpusChunks("corpus-extra", MAX_CHARS, OVERLAP_CHARS));
        Map<String, List<Chunk>> indexes = Map.of(PLAIN, chunks, CONTEXT_VECTOR, chunks, CONTEXT_TEXT, prefixed, EXTRA, extended);
        String only = System.getenv("RAG_INDEX");
        for (Map.Entry<String, List<Chunk>> index : indexes.entrySet()) {
            if (!"true".equals(only) && !index.getKey().equals(only)) {
                continue;
            }
            WeaviateGateway gateway = gateway(index.getKey(), 0.5);
            gateway.dropSchema();
            gateway.ensureSchema();
            assertThat(gateway.ingest(index.getValue(), "git", null)).isEqualTo(index.getValue().size());
            System.out.println(index.getKey() + ": " + index.getValue().size() + " chunks");
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RAG_RETRIEVAL_EVAL", matches = "true")
    void compares_the_retrieval_designs() throws Exception {
        QueryVariantGenerator generator = AiServices.create(QueryVariantGenerator.class, chatModel.getObject());
        boolean searchOnly = "search".equals(System.getenv("RAG_ARMS"));
        Map<String, Design> arms = searchOnly ? searchArms() : arms();
        Map<String, EvalModels.Reformulations> pinned = RagEvalSupport.reformulations(RagEvalSupport.env("RAG_EVAL_PINNED", "none"));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (GoldenCase golden : RagEvalSupport.cases(RagEvalSupport.setName())) {
            if (!golden.retrieval()) {
                continue;
            }
            List<String> variants = new ArrayList<>(List.of(golden.query()));
            List<String> generated = searchOnly ? List.of() : pinned.containsKey(golden.query()) ? pinned.get(golden.query()).variants()
                    : generator.generate(golden.query(), 2).variants();
            generated.stream().map(String::trim)
                    .filter(v -> !v.isBlank() && !v.equalsIgnoreCase(golden.query())).distinct().limit(2).forEach(variants::add);
            Map<String, Object> byArm = new LinkedHashMap<>();
            arms.forEach((name, arm) -> {
                arm.retriever().takeScored();
                List<DocChunk> found = arm.search().apply(golden.query(), variants);
                byArm.put(name, Map.of("rank", RetrievalMetrics.rank(golden, found), "complete", golden.complete(found, K),
                        "reranked", arm.retriever().takeScored(), "top", RagEvalSupport.references(found)));
            });
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("query", golden.query());
            row.put("category", golden.category());
            row.put("source", golden.source());
            row.put("sections", golden.sections());
            row.put("variants", variants.subList(1, variants.size()));
            row.put("arms", byArm);
            rows.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("date", LocalDate.now().toString());
        result.put("set", RagEvalSupport.setName());
        result.put("k", K);
        result.put("embeddingModel", System.getenv().getOrDefault("AUTOOPS_LLM_EMBEDDING_MODEL_NAME", "gemini-embedding-2"));
        result.put("corpusCommit", RagEvalSupport.corpusCommit());
        result.put("cases", rows);
        RagEvalSupport.write(RagEvalSupport.scripts().resolve("results").resolve((searchOnly ? "ranking-" : "rag-retrieval-") + RagEvalSupport.setName() + RagEvalSupport.env("RAG_RESULT_SUFFIX", "") + ".json"), result);
        arms.keySet().forEach(name -> {
            List<Integer> ranks = rows.stream().map(r -> (int) ((Map<?, ?>) ((Map<?, ?>) r.get("arms")).get(name)).get("rank")).toList();
            System.out.printf("%-34s hit@1=%.2f hit@%d=%.2f MRR=%.2f%n", name, RetrievalMetrics.hitRate(ranks, 1), K,
                    RetrievalMetrics.hitRate(ranks, K), RetrievalMetrics.meanReciprocalRank(ranks));
        });
    }

    private record Design(CachedReranking retriever, BiFunction<String, List<String>, List<DocChunk>> search) {
    }

    // How much say the cross-encoder gets over the order of the search: none, all of it, or one vote next to the search's own.
    private Map<String, Design> searchArms() {
        WeaviateGateway gateway = gateway(PLAIN, 0.5);
        Map<String, Design> arms = new LinkedHashMap<>();
        for (double alpha : new double[]{0, 0.25, 0.5, 0.65, 0.75, 1}) {
            CachedReranking weighted = retriever(PLAIN, alpha);
            arms.put(alpha == 0 ? "keyword" : alpha == 1 ? "vector" : alpha == 0.5 ? "hybrid" : "hybrid, alpha " + alpha,
                    new Design(weighted, (q, v) -> weighted.candidates(q, K)));
        }
        addRerankings(arms, "", RagEvalSupport.reranking(gateway, models));
        addRerankings(arms, "titled ", RagEvalSupport.reranking(gateway, models, "rerank",
                RagEvalSupport.env("RAG_RERANKER_URL", "http://127.0.0.1:8089"), RagRetrievalEvalTest::titled));
        alternative().ifPresent(other -> {
            addRerankings(arms, other.name() + ": ", RagEvalSupport.reranking(gateway, models, "rerank-" + other.name(), other.url()));
            addRerankings(arms, other.name() + ", alpha 0.65: ", RagEvalSupport.reranking(gateway(PLAIN, 0.65), models, "rerank-" + other.name(), other.url()));
            addRerankings(arms, other.name() + ": titled ", RagEvalSupport.reranking(gateway, models, "rerank-" + other.name(),
                    other.url(), RagRetrievalEvalTest::titled));
        });
        return arms;
    }

    private static String titled(DocChunk chunk) {
        return chunk.section() + "\n" + chunk.text();
    }

    private static void addRerankings(Map<String, Design> arms, String prefix, CachedReranking retriever) {
        for (int pool : new int[]{10, 20}) {
            arms.put(prefix + "rerank@" + pool, new Design(retriever, (q, v) -> retriever.rerank(q, retriever.candidates(q, pool), K)));
            arms.put(prefix + "vote@" + pool, new Design(retriever, (q, v) -> {
                List<DocChunk> found = retriever.candidates(q, pool);
                return first(RrfFusion.merge(List.of(found, retriever.rerank(q, found, pool))), K);
            }));
        }
    }

    private record Alternative(String name, String url) {
    }

    // Another model behind the same API, as name=url: see scripts/eval/rerank_proxy.py.
    private static Optional<Alternative> alternative() {
        return Optional.ofNullable(System.getenv("RAG_ALT_RERANKER")).map(spec -> spec.split("=", 2))
                .map(spec -> new Alternative(spec[0], spec[1]));
    }

    private Map<String, Design> arms() {
        CachedReranking plain = retriever(PLAIN, 0.5);
        CachedReranking keyword = retriever(PLAIN, 0);
        CachedReranking vector = retriever(PLAIN, 1);
        Map<String, Design> arms = new LinkedHashMap<>();
        arms.put("keyword", new Design(keyword, (q, v) -> keyword.candidates(q, K)));
        arms.put("vector", new Design(vector, (q, v) -> vector.candidates(q, K)));
        arms.put("hybrid", new Design(plain, (q, v) -> plain.candidates(q, K)));
        arms.put("hybrid+rerank@5", new Design(plain, (q, v) -> plain.retrieve(q, K)));
        arms.put("hybrid+rerank@20", new Design(plain, (q, v) -> plain.rerank(q, plain.candidates(q, 20), K)));
        arms.put("variants+rerank@5 (deployed)", new Design(plain, (q, v) -> first(RrfFusion.merge(v.stream().map(x -> plain.retrieve(x, K)).toList()), K)));
        arms.put("variants, no rerank", new Design(plain, (q, v) -> first(fused(plain, v, 20), K)));
        for (int candidates : new int[]{10, 20}) {
            arms.put("variants@" + candidates + "+rerank once", new Design(plain, (q, v) -> plain.rerank(q, fused(plain, v, candidates), K)));
        }
        for (String index : List.of(CONTEXT_VECTOR, CONTEXT_TEXT)) {
            CachedReranking contextual = retriever(index, 0.5);
            String label = index.equals(CONTEXT_VECTOR) ? "context in vector" : "context in text";
            arms.put(label + ": hybrid", new Design(contextual, (q, v) -> contextual.candidates(q, K)));
            arms.put(label + ": variants, no rerank", new Design(contextual, (q, v) -> first(fused(contextual, v, 20), K)));
            if (index.equals(CONTEXT_VECTOR)) {
                arms.put(label + ": variants@20+rerank once", new Design(contextual, (q, v) -> contextual.rerank(q, fused(contextual, v, 20), K)));
            }
        }
        CachedReranking extended = retriever(EXTRA, 0.5);
        arms.put("extra documents: variants@20+rerank once", new Design(extended, (q, v) -> extended.rerank(q, fused(extended, v, 20), K)));
        alternative().ifPresent(other -> {
            CachedReranking reranker = RagEvalSupport.reranking(gateway(PLAIN, 0.5), models, "rerank-" + other.name(), other.url());
            arms.put(other.name() + ": hybrid+rerank@20", new Design(reranker, (q, v) -> reranker.rerank(q, reranker.candidates(q, 20), K)));
            arms.put(other.name() + ": variants@20+rerank once", new Design(reranker, (q, v) -> reranker.rerank(q, fused(reranker, v, 20), K)));
        });
        return arms;
    }

    private static List<DocChunk> fused(DocRetriever gateway, List<String> variants, int candidates) {
        return first(RrfFusion.merge(variants.stream().map(v -> gateway.candidates(v, candidates)).toList()), candidates);
    }

    private static List<DocChunk> first(List<DocChunk> chunks, int k) {
        return chunks.stream().limit(k).toList();
    }
}
