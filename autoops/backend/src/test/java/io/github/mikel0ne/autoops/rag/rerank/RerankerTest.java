package io.github.mikel0ne.autoops.rag.rerank;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.mikel0ne.autoops.observability.langfuse.LangfuseTracing;
import io.github.mikel0ne.autoops.rag.DocChunk;
import io.github.mikel0ne.autoops.rag.DocRetriever;
import io.opentelemetry.api.trace.Span;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RerankerTest {

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer horizon = MockRestServiceServer.bindTo(builder).build();
    private final ChatModel gemini = mock(ChatModel.class);
    private final TestClock clock = new TestClock();

    @Test
    void horizon_reads_title_section_and_text_and_its_scores_become_the_order() {
        horizon.expect(requestTo("http://reranker:8080/rerank")).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.query").value("puerto")).andExpect(jsonPath("$.documents[1]").value("T\nS\nb"))
                .andRespond(withSuccess("{\"scores\":[-2.5,1.5,0.1]}", MediaType.APPLICATION_JSON));

        assertThat(texts(horizon().rank("puerto", chunks("a", "b", "c")))).containsExactly("b", "c", "a");
    }

    @Test
    void a_partial_answer_of_horizon_is_not_an_order() {
        horizon.expect(method(HttpMethod.POST)).andRespond(withSuccess("{\"scores\":[1.5]}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> horizon().rank("puerto", chunks("a", "b"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void gemini_sees_numbered_passages_and_what_it_leaves_out_goes_last_in_search_order() {
        answers("{\"ranking\":[3,9,3,1]}");

        assertThat(texts(gemini().rank("puerto", chunks("a", "b", "c", "d")))).containsExactly("c", "a", "b", "d");
        ArgumentCaptor<ChatRequest> request = ArgumentCaptor.forClass(ChatRequest.class);
        verify(gemini).chat(request.capture());
        assertThat(request.getValue().messages()).containsExactly(SystemMessage.from("rules"), UserMessage.from("""
                Question: puerto

                <passage number="1">
                T | S
                a
                </passage>

                <passage number="2">
                T | S
                b
                </passage>

                <passage number="3">
                T | S
                c
                </passage>

                <passage number="4">
                T | S
                d
                </passage>"""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"ranking\":[]}", "{\"ranking\":[7]}", "sorry", "{}"})
    void an_answer_of_gemini_without_a_ranking_is_not_an_order(String answer) {
        answers(answer);

        assertThatThrownBy(() -> gemini().rank("puerto", chunks("a", "b"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void the_reranker_decides_the_order_and_the_backup_is_not_asked() {
        horizon.expect(method(HttpMethod.POST)).andRespond(withSuccess("{\"scores\":[1,2,4,3]}", MediaType.APPLICATION_JSON));

        assertThat(texts(retriever(horizon(), gemini()).rerank("puerto", chunks("a", "b", "c", "d"), 2))).containsExactly("c", "d");
        verifyNoInteractions(gemini);
    }

    @Test
    void gemini_decides_when_horizon_fails() {
        horizon.expect(method(HttpMethod.POST)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        answers("{\"ranking\":[2,1,3]}");

        assertThat(texts(retriever(horizon(), gemini()).rerank("puerto", chunks("a", "b", "c"), 2))).containsExactly("b", "a");
    }

    @Test
    void the_search_order_stands_when_every_reranker_fails() {
        horizon.expect(method(HttpMethod.POST)).andRespond(withException(new IOException("connection refused")));
        when(gemini.chat(any(ChatRequest.class))).thenThrow(new RateLimitException("429"));

        assertThat(texts(retriever(horizon(), gemini()).rerank("puerto", chunks("a", "b", "c"), 2))).containsExactly("a", "b");
    }

    @Test
    void after_five_failures_in_a_row_horizon_is_skipped_until_a_probe_after_the_cooldown() {
        Reranker hung = mock(Reranker.class);
        when(hung.rank(any(), any())).thenThrow(new ResourceAccessException("timeout"));
        Reranker breaker = breaker(hung);

        fails(breaker, 5, ResourceAccessException.class);
        fails(breaker, 2, RerankerSkippedException.class);
        clock.advance(Duration.ofSeconds(29));
        fails(breaker, 1, RerankerSkippedException.class);
        verify(hung, times(5)).rank(any(), any());

        clock.advance(Duration.ofSeconds(1));
        fails(breaker, 1, ResourceAccessException.class);
        fails(breaker, 1, RerankerSkippedException.class);
        verify(hung, times(6)).rank(any(), any());
    }

    @Test
    void a_probe_that_answers_closes_the_circuit() {
        ResourceAccessException down = new ResourceAccessException("refused");
        Reranker recovering = mock(Reranker.class);
        when(recovering.rank(any(), any())).thenThrow(down, down, down, down, down).thenReturn(chunks("a")).thenThrow(down);
        Reranker breaker = breaker(recovering);
        fails(breaker, 5, ResourceAccessException.class);

        clock.advance(Duration.ofSeconds(30));

        assertThat(texts(breaker.rank("puerto", chunks("a")))).containsExactly("a");
        fails(breaker, 5, ResourceAccessException.class);
        fails(breaker, 1, RerankerSkippedException.class);
    }

    @Test
    void intermittent_failures_never_open_the_circuit() {
        ResourceAccessException slow = new ResourceAccessException("timeout");
        List<DocChunk> ranked = chunks("a");
        Reranker intermittent = mock(Reranker.class);
        when(intermittent.rank(any(), any()))
                .thenThrow(slow, slow, slow, slow).thenReturn(ranked)
                .thenThrow(slow, slow, slow, slow).thenReturn(ranked);
        Reranker breaker = breaker(intermittent);

        for (int round = 0; round < 2; round++) {
            fails(breaker, 4, ResourceAccessException.class);
            assertThat(breaker.rank("puerto", chunks("a"))).isEqualTo(ranked);
        }
    }

    @Test
    void a_full_queue_neither_counts_as_a_failure_nor_clears_the_counted_ones() {
        RuntimeException busy = HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "busy", HttpHeaders.EMPTY, new byte[0], null);
        ResourceAccessException slow = new ResourceAccessException("timeout");
        Reranker loaded = mock(Reranker.class);
        when(loaded.rank(any(), any())).thenThrow(busy, busy, busy, busy, busy, busy, slow, slow, slow, slow, busy, slow);
        Reranker breaker = breaker(loaded);

        fails(breaker, 6, HttpServerErrorException.ServiceUnavailable.class);
        fails(breaker, 4, ResourceAccessException.class);
        fails(breaker, 1, HttpServerErrorException.ServiceUnavailable.class);
        fails(breaker, 1, ResourceAccessException.class);
        fails(breaker, 1, RerankerSkippedException.class);
    }

    @Test
    void the_backup_stops_at_its_daily_cap_and_starts_again_the_next_day() {
        answers("{\"ranking\":[2,1]}");
        DocRetriever retriever = retriever(new DailyCapReranker(gemini(), 2, clock));

        assertThat(texts(retriever.rerank("puerto", chunks("a", "b"), 2))).containsExactly("b", "a");
        retriever.rerank("puerto", chunks("a", "b"), 2);
        assertThat(texts(retriever.rerank("puerto", chunks("a", "b"), 2))).containsExactly("a", "b");
        verify(gemini, times(2)).chat(any(ChatRequest.class));

        clock.advance(Duration.ofDays(1));
        assertThat(texts(retriever.rerank("puerto", chunks("a", "b"), 2))).containsExactly("b", "a");
    }

    private Reranker breaker(Reranker reranker) {
        return new CircuitBreakerReranker(reranker, 5, Duration.ofSeconds(30), clock);
    }

    private static void fails(Reranker reranker, int times, Class<? extends RuntimeException> type) {
        for (int i = 0; i < times; i++) {
            assertThatThrownBy(() -> reranker.rank("puerto", chunks("a", "b"))).isInstanceOf(type);
        }
    }

    private static final class TestClock extends Clock {

        private Instant now = Instant.parse("2026-06-01T12:00:00Z");

        void advance(Duration time) {
            now = now.plus(time);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private Reranker horizon() {
        return new HorizonReranker("http://reranker:8080", builder);
    }

    private Reranker gemini() {
        return new GeminiReranker(gemini, "rules");
    }

    private void answers(String text) {
        when(gemini.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
    }

    private static DocRetriever retriever(Reranker... rerankers) {
        LangfuseTracing tracing = mock(LangfuseTracing.class);
        when(tracing.child(any(), any())).thenReturn(Span.getInvalid());
        return new RerankingRetriever(mock(DocRetriever.class), new FallbackReranker(List.of(rerankers)), tracing);
    }

    private static List<DocChunk> chunks(String... texts) {
        List<DocChunk> chunks = new ArrayList<>();
        for (String text : texts) {
            chunks.add(new DocChunk(text, "T", "s.md", "S", null, "git", 0, "d", 10, chunks.size()));
        }
        return Collections.unmodifiableList(chunks);
    }

    private static List<String> texts(List<DocChunk> chunks) {
        return chunks.stream().map(DocChunk::text).toList();
    }
}
