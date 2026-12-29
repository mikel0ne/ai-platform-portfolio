package io.github.mikel0ne.autoops.rag;

import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.RateLimitException;
import io.github.mikel0ne.autoops.config.LlmProperties;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTestTracing;
import io.github.mikel0ne.autoops.rag.crag.CragProperties;
import io.weaviate.client.v1.graphql.query.fields.Field;
import org.junit.jupiter.api.Test;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WeaviateGatewayTest {

    @Test
    void recognises_a_rate_limit_anywhere_in_the_cause_chain() {
        var wrapped = new IllegalStateException("embedding failed", new RateLimitException("429"));

        assertThat(WeaviateGateway.isRateLimited(wrapped)).isTrue();
        assertThat(WeaviateGateway.isRateLimited(new IllegalStateException("429 in a message"))).isFalse();
    }

    @Test
    void object_id_is_stable_per_document_position_so_reingestion_overwrites() {
        var first = new Chunk("v1", "doc", "T", "s.md", "S", "", "local", 3, "h1", 10);
        var edited = new Chunk("v2", "doc", "T", "s.md", "S", "", "local", 3, "h2", 10);
        var next = new Chunk("v1", "doc", "T", "s.md", "S", "", "local", 4, "h1", 10);

        assertThat(WeaviateGateway.objectId("C", first)).isEqualTo(WeaviateGateway.objectId("C", edited));
        assertThat(WeaviateGateway.objectId("C", first)).isNotEqualTo(WeaviateGateway.objectId("C", next));
        assertThat(WeaviateGateway.objectId("C", first)).isNotEqualTo(WeaviateGateway.objectId("Other", first));
    }

    @Test
    void search_fields_request_the_text_and_the_score() {
        Field[] fields = WeaviateGateway.searchFields();

        assertThat(Arrays.stream(fields).map(Field::getName))
                .contains(WeaviateGateway.TEXT, "_additional");
    }

    private static Chunk chunk(String docId, int order) {
        return new Chunk("t", docId, "T", "s.md", "S", "", "local", order, "h", 1);
    }

    @SuppressWarnings("unchecked")
    private static EmbeddingModel embedder() {
        EmbeddingModel embedder = mock(EmbeddingModel.class);
        when(embedder.embedAll(anyList())).thenAnswer(inv -> Response.from(((List<TextSegment>) inv.getArgument(0))
                .stream().map(x -> Embedding.from(new float[]{1f})).toList()));
        return embedder;
    }

    private static LlmProperties llm(String embeddingModel) {
        return new LlmProperties("gemini", "key", "chat", embeddingModel, null, null, null, null);
    }

    private static WeaviateGateway gateway() {
        return gateway(embedder());
    }

    @SuppressWarnings("unchecked")
    private static WeaviateGateway gateway(EmbeddingModel embedder) {
        ObjectProvider<EmbeddingModel> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(embedder);
        return spy(new WeaviateGateway(null, provider, provider, new WeaviateProperties(null, null, null, null),
                null, null, llm("gemini-embedding-2")));
    }

    @Test
    void counts_chunks_per_document_and_finds_vanished_documents() {
        var chunks = List.of(chunk("a", 0), chunk("a", 1), chunk("b", 0));

        assertThat(WeaviateGateway.chunkCounts(chunks)).containsExactly(Map.entry("a", 2), Map.entry("b", 1));
        assertThat(WeaviateGateway.staleDocIds(List.of("a", "gone", "b"), chunks)).containsExactly("gone");
    }

    @Test
    void ingestion_inserts_before_it_deletes_anything() {
        var gateway = gateway();
        doNothing().when(gateway).insert(anyList(), anyList());
        doNothing().when(gateway).deleteChunksFrom(anyString(), anyInt());
        doNothing().when(gateway).deleteDocument(anyString());
        doReturn(List.of("a", "gone")).when(gateway).existingDocIds("local", null);

        int n = gateway.ingest(List.of(chunk("a", 0), chunk("a", 1)), "local", null);

        assertThat(n).isEqualTo(2);
        InOrder order = inOrder(gateway);
        order.verify(gateway).insert(anyList(), anyList());
        order.verify(gateway).deleteChunksFrom("a", 2);
        order.verify(gateway).deleteDocument("gone");
        verify(gateway, never()).deleteDocument("a");
    }

    @Test
    void a_failed_insert_leaves_every_document_in_place() {
        var gateway = gateway();
        doThrow(new IllegalStateException("weaviate down")).when(gateway).insert(anyList(), anyList());

        assertThatThrownBy(() -> gateway.ingest(List.of(chunk("a", 0)), "local", null))
                .isInstanceOf(IllegalStateException.class);

        verify(gateway, never()).deleteChunksFrom(anyString(), anyInt());
        verify(gateway, never()).deleteDocument(anyString());
        verify(gateway, never()).existingDocIds(any(), any());
    }

    private static WeaviateGateway searchGateway(EmbeddingModel queryEmbedder) {
        return searchGateway(queryEmbedder, "another-model");
    }

    @SuppressWarnings("unchecked")
    private static WeaviateGateway searchGateway(EmbeddingModel queryEmbedder, String embeddingModel) {
        ObjectProvider<EmbeddingModel> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(queryEmbedder);
        return new WeaviateGateway(null, provider, provider, new WeaviateProperties(null, null, null, null),
                new CragProperties(null, null, null, null, null, null), LangfuseTestTracing.noop(), llm(embeddingModel));
    }

    @Test
    void an_exhausted_embedding_quota_is_not_retried_and_a_passing_failure_is() {
        EmbeddingModel exhausted = mock(EmbeddingModel.class);
        when(exhausted.embed(anyString())).thenThrow(new RateLimitException("429"));
        EmbeddingModel flaky = mock(EmbeddingModel.class);
        when(flaky.embed(anyString())).thenThrow(new InternalServerException("503"))
                .thenReturn(Response.from(Embedding.from(new float[]{1f})));

        assertThat(searchGateway(exhausted).hybridArgument("probes").getAlpha()).isZero();
        assertThat(searchGateway(flaky).hybridArgument("probes").getAlpha()).isPositive();

        verify(exhausted, times(1)).embed(anyString());
        verify(flaky, times(2)).embed(anyString());
    }

    @Test
    void an_ingestion_stops_at_once_when_the_daily_quota_is_exhausted() {
        EmbeddingModel exhausted = mock(EmbeddingModel.class);
        when(exhausted.embedAll(anyList())).thenThrow(new RateLimitException("quotaId: EmbedContentRequestsPerDayPerProject"));

        assertThatThrownBy(() -> searchGateway(exhausted).ingest(List.of(chunk("a", 0)), "local", null))
                .isInstanceOf(RateLimitException.class);

        verify(exhausted, times(1)).embedAll(anyList());
    }

    @Test
    void searches_with_the_query_vector_and_the_configured_weight() {
        EmbeddingModel embedder = mock(EmbeddingModel.class);
        when(embedder.embed("probes")).thenReturn(Response.from(Embedding.from(new float[]{1f})));

        var hybrid = searchGateway(embedder).hybridArgument("probes");

        assertThat(hybrid.getVector()).containsExactly(1f);
        assertThat(hybrid.getAlpha()).isEqualTo(0.5f);
    }

    @Test
    void only_the_embedded_question_carries_the_task_and_the_keyword_search_keeps_the_words_of_the_user() {
        EmbeddingModel embedder = mock(EmbeddingModel.class);
        when(embedder.embed("task: search result | query: probes")).thenReturn(Response.from(Embedding.from(new float[]{1f})));

        var hybrid = searchGateway(embedder, "gemini-embedding-2").hybridArgument("probes");

        assertThat(hybrid.getQuery()).isEqualTo("probes");
        assertThat(hybrid.getVector()).containsExactly(1f);
    }

    @Test
    @SuppressWarnings("unchecked")
    void only_the_embedded_text_of_a_chunk_carries_the_title_and_every_ingestion_embeds_it_again() {
        EmbeddingModel embedder = embedder();
        var gateway = gateway(embedder);
        doNothing().when(gateway).insert(anyList(), anyList());
        doNothing().when(gateway).deleteChunksFrom(anyString(), anyInt());
        doReturn(List.of("a")).when(gateway).existingDocIds("local", null);
        Chunk chunk = chunk("a", 0);

        gateway.ingest(List.of(chunk), "local", null);
        gateway.ingest(List.of(chunk), "local", null);

        ArgumentCaptor<List<TextSegment>> embedded = ArgumentCaptor.forClass(List.class);
        verify(embedder, times(2)).embedAll(embedded.capture());
        assertThat(embedded.getValue()).extracting(TextSegment::text).containsExactly("title: T > S | text: t");
        verify(gateway, times(2)).insert(eq(List.of(chunk)), anyList());
    }

    @Test
    void searches_by_keywords_only_when_the_embedding_quota_is_exhausted() {
        EmbeddingModel embedder = mock(EmbeddingModel.class);
        when(embedder.embed("probes")).thenThrow(new RateLimitException("daily quota"));

        var hybrid = searchGateway(embedder).hybridArgument("probes");

        assertThat(hybrid.getQuery()).isEqualTo("probes");
        assertThat(hybrid.getVector()).isNull();
        assertThat(hybrid.getAlpha()).isZero();
    }
}
